package dev.connect.platform.android.input

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * The remote pointer: a dot drawn in an accessibility overlay (no SYSTEM_ALERT_WINDOW needed), never touchable, so
 * the phone's own touches pass straight through. It hides after [IDLE_MILLIS] without motion.
 */
internal class CursorOverlay(private val context: Context) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val metrics = context.resources.displayMetrics
    private val sizePx = (CURSOR_DP * metrics.density).toInt()

    /** Pointer position in screen px; starts mid-screen. Read by the injector on its own thread. */
    @Volatile var x = metrics.widthPixels / 2f
        private set

    @Volatile var y = metrics.heightPixels / 2f
        private set

    private val view = object : View(context) {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = metrics.density * 2 }
        override fun onDraw(canvas: Canvas) {
            val r = sizePx / 2f - ring.strokeWidth
            canvas.drawCircle(sizePx / 2f, sizePx / 2f, r, fill)
            canvas.drawCircle(sizePx / 2f, sizePx / 2f, r, ring)
        }
    }
    private val params = WindowManager.LayoutParams(
        sizePx, sizePx,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.START }
    private var shown = false
    private val hide = Runnable { if (shown) { runCatching { wm.removeView(view) }; shown = false } }

    fun moveBy(dx: Float, dy: Float) {
        x = (x + dx).coerceIn(0f, metrics.widthPixels - 1f)
        y = (y + dy).coerceIn(0f, metrics.heightPixels - 1f)
        main.post {
            params.x = (x - sizePx / 2f).toInt()
            params.y = (y - sizePx / 2f).toInt()
            if (shown) runCatching { wm.updateViewLayout(view, params) } else { runCatching { wm.addView(view, params) }; shown = true }
            main.removeCallbacks(hide)
            main.postDelayed(hide, IDLE_MILLIS)
        }
    }

    fun remove() = main.post(hide)

    private companion object {
        const val CURSOR_DP = 18
        const val IDLE_MILLIS = 3_000L
    }
}
