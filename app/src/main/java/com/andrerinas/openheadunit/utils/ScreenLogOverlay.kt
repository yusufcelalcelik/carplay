package com.andrerinas.openheadunit.utils

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView

/** The last few log lines in a semi-transparent, draggable window above everything. Updates at about 5 per second. */
internal object ScreenLogOverlay {
    private const val LINES = 8
    private const val TICK_MS = 200L

    private val handler = Handler(Looper.getMainLooper())
    private var view: TextView? = null
    private var windowManager: WindowManager? = null
    private var params: WindowManager.LayoutParams? = null
    private var seq = 0L
    private val recent = ArrayDeque<String>()

    private val tick = object : Runnable {
        override fun run() {
            val v = view ?: return
            val (newest, lines) = LogRing.since(seq)
            if (newest < seq) recent.clear()
            seq = newest
            if (lines.isNotEmpty()) {
                lines.takeLast(LINES).forEach { recent.addLast(it) }
                while (recent.size > LINES) recent.removeFirst()
                v.text = render(recent.toList())
            }
            handler.postDelayed(this, TICK_MS)
        }
    }

    fun show(context: Context) {
        handler.post { showOnMain(context.applicationContext) }
    }

    fun hide() {
        handler.post {
            handler.removeCallbacks(tick)
            val v = view ?: return@post
            try { windowManager?.removeView(v) } catch (_: Exception) {}
            view = null
        }
    }

    private fun showOnMain(app: Context) {
        if (view != null) return
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val tv = TextView(app).apply {
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTextColor(Color.WHITE)
            setBackgroundColor(0x99000000.toInt())
            setPadding(8, 4, 8, 4)
            maxLines = LINES
            setLines(LINES)
            isSingleLine = false
        }
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val p = WindowManager.LayoutParams(
            (app.resources.displayMetrics.widthPixels * 0.6f).toInt(), WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START; x = 16; y = 48 }
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        tv.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startX = p.x; startY = p.y }
                MotionEvent.ACTION_MOVE -> {
                    p.x = startX + (e.rawX - downX).toInt(); p.y = startY + (e.rawY - downY).toInt()
                    try { wm.updateViewLayout(tv, p) } catch (_: Exception) {}
                }
            }
            true
        }
        try {
            wm.addView(tv, p)
        } catch (e: Exception) {
            AppLog.w("ScreenLogOverlay: could not add the overlay window: ${e.javaClass.simpleName}")
            return
        }
        windowManager = wm; params = p; view = tv
        seq = 0L; recent.clear()
        handler.post(tick)
    }

    internal fun render(lines: List<String>): CharSequence {
        val sb = SpannableStringBuilder()
        lines.forEachIndexed { i, line ->
            if (i > 0) sb.append('\n')
            val start = sb.length
            sb.append(line)
            sb.setSpan(ForegroundColorSpan(ScreenLogActivity.levelColor(ScreenLogModel.level(line))), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sb
    }
}
