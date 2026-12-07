package dev.connect.app

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.IntentCompat
import dev.connect.platform.android.service.ConnectService
import dev.connect.ui.android.ShareScreen
import dev.connect.ui.android.SharedItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** "Send with CONNECT" from any app's share sheet: pick a connected device, hand the files to the service. */
class ShareActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val uris = SharedUris.from(intent, packageName)
        val actions = AndroidPlatformActions(this)
        ConnectService.start(this, "share")
        val home = ConnectService.home(applicationContext).toPath()
        setContent {
            var items by remember { mutableStateOf(uris.map { SharedItem(it.lastPathSegment?.substringAfterLast('/') ?: "file", null) }) }
            LaunchedEffect(uris) { items = withContext(Dispatchers.IO) { uris.map { describe(contentResolver, it) } } }
            ShareScreen(
                home = { home },
                items = items,
                platform = actions,
                onSend = { deviceId ->
                    // The read grants this activity received travel on to the service with the Intent.
                    ConnectService.send(this, uris, deviceId)
                    finish()
                },
                onCancel = ::finish,
            )
        }
    }

    private fun describe(cr: ContentResolver, uri: Uri): SharedItem {
        var name: String? = null
        var size: Long? = null
        runCatching {
            cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 && !c.isNull(it) }?.let { name = c.getString(it) }
                    c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { size = c.getLong(it) }
                }
            }
        }
        return SharedItem(name ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file", size)
    }
}

/**
 * The streams in an ACTION_SEND / ACTION_SEND_MULTIPLE intent, filtered for safety. Only `content://` URIs from other
 * apps are accepted: a `file://` URI, or a content URI of our own, would let any app on the phone make CONNECT read
 * its private files — the identity key included — and send them to a paired device.
 */
object SharedUris {
    fun from(intent: Intent?, ownPackage: String): List<Uri> {
        intent ?: return emptyList()
        val found = buildList {
            when (intent.action) {
                Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let(::add)
                Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let(::addAll)
            }
            intent.clipData?.let { c -> for (i in 0 until c.itemCount) c.getItemAt(i).uri?.let(::add) }
        }
        return found.filter { accept(it.scheme, it.authority, ownPackage) }.distinct()
    }

    fun accept(scheme: String?, authority: String?, ownPackage: String): Boolean =
        scheme == ContentResolver.SCHEME_CONTENT && authority != null && !authority.startsWith(ownPackage)
}
