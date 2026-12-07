package dev.connect.platform.android

import android.util.Log
import dev.connect.core.plugin.Logger

/** Core's logger on logcat. Tag "CONNECT" so `adb logcat -s CONNECT` shows the daemon, locks and discovery. */
class AndroidLogger(private val tag: String = TAG, private val debug: Boolean = false) : Logger {
    override fun debug(msg: String) { if (debug) Log.d(tag, msg) }
    override fun info(msg: String) { Log.i(tag, msg) }
    override fun warn(msg: String, t: Throwable?) { Log.w(tag, msg, t) }
    override fun error(msg: String, t: Throwable?) { Log.e(tag, msg, t) }

    companion object { const val TAG = "CONNECT" }
}
