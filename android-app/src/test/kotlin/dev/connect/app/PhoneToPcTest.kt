package dev.connect.app

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Environment
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import dev.connect.api.client.ConnectClient
import dev.connect.api.model.NodeInfo
import dev.connect.core.envelope.Platform
import dev.connect.core.eventually
import dev.connect.core.plugin.ConsoleLogger
import dev.connect.core.session.crypto.InMemorySecretStore
import dev.connect.core.sqliteIn
import dev.connect.core.tempDir
import dev.connect.daemon.Daemon
import dev.connect.daemon.DaemonOptions
import dev.connect.platform.android.service.ConnectService
import dev.connect.platform.android.service.HeldLocks
import dev.connect.plugins.files.FilesPlugin
import dev.connect.plugins.fleet.FleetPlugin
import dev.connect.plugins.fleet.FleetState
import dev.connect.plugins.fleet.StaticFleetProbe
import dev.connect.plugins.ping.PingPlugin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The phone half of "mobile connectivity", as far as it can be run without a phone: the real [ConnectService] — its
 * foreground start, the Keystore secret store, the Android SQLite driver, app-dir storage, notifications, locks and
 * NSD start-up — running the same Daemon the PC runs, and talking to a desktop daemon over real loopback sockets.
 *
 * What this does NOT cover (needs hardware): multicast over Wi-Fi (NsdManager is inert here, so the PC dials the
 * phone by address, as "Add device → address" does), Doze/OEM killers, hardware-backed keys, real radios.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PhoneToPcTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pc: Daemon? = null
    private var service: ServiceController<ConnectService>? = null
    private val clients = mutableListOf<ConnectClient>()

    @Before fun setUp() {
        ShadowLog.stream = System.out // the service logs through android.util.Log
        FakeAndroidKeyStore.install()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After fun tearDown() {
        clients.forEach { runCatching { it.close() } }
        runCatching { service?.destroy() }
        pc?.let { d -> runCatching { run { d.stop() } } }
        io.cancel()
    }

    @Test
    fun `phone service pairs with a PC, moves files both ways, rings, and reconnects after pause`() {
        val pcRecv = tempDir("pc-recv")
        val pc = startPc(pcRecv)
        val pcApi = client(pc.options.home)

        // --- The phone: the real service, started the way the app starts it -----------------------------------
        val svc = startService()
        val phoneApi = client(ConnectService.home(app).toPath())
        val phone: NodeInfo = run { phoneApi.node() }
        assertEquals("ANDROID", phone.platform)
        assertFalse(phone.admin, "a phone is a member, never the admin")
        assertTrue(phone.keyStore.startsWith("Android Keystore"), phone.keyStore)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, svc.foregroundServiceType, "connectedDevice only while idle")
        val keyFiles = File(ConnectService.home(app), "keys").listFiles().orEmpty()
        assertTrue(keyFiles.isNotEmpty(), "identity key persisted")
        val identity = run { phoneApi.state() }.node.id
        assertTrue(keyFiles.none { f -> f.readBytes().let { String(it, Charsets.ISO_8859_1).contains(identity) } }, "secrets are ciphertext at rest")

        // --- Pair: the PC dials the phone by address; both sides compare the same six digits -------------------
        val outgoing = run { pcApi.pair("127.0.0.1:${phone.listenPort}") }
        run { eventually(what = "pairing reaches the phone") { phoneApi.pairings().isNotEmpty() } }
        val incoming = run { phoneApi.pairings().single() }
        assertEquals(outgoing.sas, incoming.sas, "same SAS on both screens")
        run {
            listOf(io.async { pcApi.confirm(phone.id, sas = outgoing.sas) }, io.async { phoneApi.confirm("pc", sas = incoming.sas) }).awaitAll()
                .forEach { assertTrue(it.ok) }
        }
        run(20_000) {
            eventually(15_000, "connected both ways") {
                pcApi.devices().any { it.id == phone.id && it.connected } && phoneApi.devices().any { it.name == "pc" && it.connected }
            }
        }
        // With a peer connected the service holds the low-latency Wi-Fi lock and says so in its notification.
        pump(what = "Wi-Fi lock with a peer") { ConnectService.locks.value.wifiLowLatency }
        pump(what = "status notification names the PC") { statusText().contains("1 device connected · pc") }

        // --- PC → phone: lands in the app's Downloads/CONNECT (no SAF folder picked yet) -----------------------
        val photo = tempDir("src").resolve("photo.bin").also { Files.write(it, Random(7).nextBytes(3 * 1024 * 1024 + 17)) }
        val toPhone = run { pcApi.send(photo.toString(), phone.id) }
        run(90_000) { eventually(80_000, "PC→phone complete") { pcApi.transfers().first { it.transferId == toPhone.transferId }.state == "COMPLETE" } }
        val landed = File(File(app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "CONNECT"), "photo.bin")
        pump(what = "file finalized on the phone") { landed.exists() }
        assertEquals(sha256(photo.toFile()), sha256(landed))

        // --- Phone → PC: exactly the share-sheet path — a content:// URI handed to the service in an Intent ------
        val shared = File(app.cacheDir, "report.pdf").apply { writeBytes(Random(11).nextBytes(1024 * 1024 + 5)) }
        TestDocs.file = shared
        Robolectric.setupContentProvider(TestDocs::class.java, TestDocs.AUTHORITY)
        ConnectService.send(app, listOf(Uri.parse("content://${TestDocs.AUTHORITY}/report.pdf")), "pc")
        val sendIntent = shadowOf(app).nextStartedService
        assertEquals(ConnectService.ACTION_SEND, sendIntent.action)
        assertTrue(sendIntent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0, "read grant travels with the Intent")
        service!!.withIntent(sendIntent).startCommand(0, 5)
        run(90_000) {
            eventually(80_000, "phone→PC complete") { phoneApi.transfers().any { it.name == "report.pdf" && it.direction == "OUT" && it.state == "COMPLETE" } }
        }
        val atPc = pcRecv.resolve("report.pdf").toFile()
        pump(what = "file finalized on the PC") { atPc.exists() }
        assertEquals(sha256(shared), sha256(atPc))
        pump(what = "transfer locks released") {
            !ConnectService.locks.value.wakeLock && svc.foregroundServiceType == ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        }

        // --- Ring: PC → phone; the service offers "Stop ringing" until stopped ---------------------------------
        run { pcApi.ring(phone.id) }
        pump(what = "Stop ringing action") { statusActions().contains("Stop ringing") }
        service!!.withIntent(ConnectService.intent(app, ConnectService.ACTION_STOP_RING)).startCommand(0, 2)
        pump(what = "ringing stopped") { !statusActions().contains("Stop ringing") }

        // --- Pause → nothing listening, locks dropped; Resume → the phone dials the PC back on its own ---------
        service!!.withIntent(ConnectService.intent(app, ConnectService.ACTION_PAUSE)).startCommand(0, 3)
        pump(what = "paused") { ConnectService.state.value == ConnectService.State.PAUSED }
        run(20_000) { eventually(15_000, "PC sees the phone go away") { pcApi.devices().none { it.id == phone.id && it.connected } } }
        pump(what = "no locks while paused") { ConnectService.locks.value == HeldLocks() }
        assertTrue(statusText().startsWith("Paused"))

        service!!.withIntent(ConnectService.intent(app, ConnectService.ACTION_RESUME)).startCommand(0, 4)
        pump(what = "running again") { ConnectService.state.value == ConnectService.State.RUNNING }
        val phoneApi2 = client(ConnectService.home(app).toPath())
        assertEquals(phone.id, run { phoneApi2.node() }.id, "same identity after restart (Keystore-wrapped key reloaded)")
        run(30_000) {
            eventually(25_000, "reconnected after resume") {
                pcApi.devices().any { it.id == phone.id && it.connected } && phoneApi2.devices().any { it.name == "pc" && it.connected }
            }
        }
    }

    // --- Helpers ------------------------------------------------------------------------------------------------

    private fun startPc(recv: Path): Daemon {
        val home = tempDir("pc-home")
        Files.write(home.resolve("config.toml"), """
            [node]
            display_name = "pc"
            role = "admin"
            [discovery]
            mdns = false
            [plugins.files]
            destination = "${recv.toString().replace("\\", "/")}"
        """.trimIndent().toByteArray())
        val d = Daemon(DaemonOptions(
            home = home, platform = Platform.WINDOWS, secretStore = InMemorySecretStore(), dbFactory = sqliteIn(home),
            appVersion = "test", log = ConsoleLogger.named("pc"), displayNameDefault = "pc",
            plugins = { listOf(FilesPlugin(), PingPlugin(), FleetPlugin(StaticFleetProbe(FleetState(batteryPct = 50, appVersion = "test")))) },
            apiPort = 0, listenPort = 0,
        ))
        run { d.start() }
        pc = d
        return d
    }

    private fun startService(): ConnectService {
        val c = Robolectric.buildService(ConnectService::class.java, ConnectService.intent(app, ConnectService.ACTION_START)).create().startCommand(0, 1)
        service = c
        pump(30_000, "service RUNNING") { ConnectService.state.value.let { it == ConnectService.State.RUNNING || it == ConnectService.State.FAILED } }
        assertEquals(ConnectService.State.RUNNING, ConnectService.state.value, "daemon start failed: ${statusText()}")
        return c.get()
    }

    private fun client(home: Path) = ConnectClient.fromHome(home).also { clients += it }

    private fun statusNotification() =
        shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications.firstOrNull { it.channelId == "connect.status" }
    private fun statusText() = statusNotification()?.extras?.getCharSequence("android.text")?.toString().orEmpty()
    private fun statusActions() = statusNotification()?.actions.orEmpty().map { it.title.toString() }

    /**
     * Robolectric's main looper only turns when the test thread lets it; the service posts to it (lifecycle, Main
     * dispatcher). So every wait keeps it turning while the network and the daemons run on real threads.
     */
    private fun pump(timeoutMs: Long = 20_000, what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (cond()) return
            check(System.currentTimeMillis() < deadline) { "timed out: $what" }
            Thread.sleep(20)
        }
    }

    /** Runs a suspending API call on IO while pumping the main looper. */
    private fun <T> run(timeoutMs: Long = 20_000, block: suspend CoroutineScope.() -> T): T {
        val job = io.async { block() }
        pump(timeoutMs, "API call") { job.isCompleted }
        return runBlocking { job.await() }
    }

    private fun sha256(f: File) = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
}

/** A one-file DocumentsProvider stand-in: what a share-sheet or picker URI looks like to CONNECT. */
class TestDocs : ContentProvider() {
    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor =
        MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply { addRow(arrayOf<Any>(file!!.name, file!!.length())) }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = ParcelFileDescriptor.open(file!!, ParcelFileDescriptor.MODE_READ_ONLY)
    override fun getType(uri: Uri) = "application/pdf"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0

    companion object {
        const val AUTHORITY = "test.docs"
        @Volatile var file: File? = null
    }
}
