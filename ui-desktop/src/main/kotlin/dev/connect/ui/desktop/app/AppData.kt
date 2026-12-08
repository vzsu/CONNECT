package dev.connect.ui.desktop.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import dev.connect.api.client.ConnectClient
import dev.connect.api.model.SettingsView
import dev.connect.api.model.StateSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** What the window shows: the daemon's snapshot and the owner settings, or why there is nothing to show. */
internal data class AppData(val state: StateSnapshot? = null, val settings: SettingsView? = null, val down: String? = null)

private const val POLL_MILLIS = 1_500L

/** Polls the local API while the window is open; a stopped daemon becomes [AppData.down], never a crash. */
@Composable
internal fun rememberAppData(): State<AppData> {
    val data = remember { mutableStateOf(AppData()) }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            var client: ConnectClient? = null
            while (true) {
                runCatching {
                    val c = client ?: ConnectClient.fromHome(ConnectClient.defaultHome()).also { client = it }
                    AppData(c.state(), c.settings())
                }.onSuccess { data.value = it }.onFailure {
                    client?.close()
                    client = null
                    data.value = data.value.copy(down = it.message ?: it::class.simpleName)
                }
                delay(POLL_MILLIS)
            }
        }
    }
    return data
}
