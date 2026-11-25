package com.andrerinas.openheadunit.utils

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/** Full-screen live view of the app log ring: auto-scroll, pause, text filter, colour by level. */
class ScreenLogActivity : Activity() {
    private val model = ScreenLogModel()
    private val handler = Handler(Looper.getMainLooper())
    private var shown: List<String> = emptyList()
    private var seq = 0L
    private var paused = false
    private var autoScroll = true
    private var dirty = false
    private lateinit var list: ListView
    private lateinit var adapter: LineAdapter

    private val tick = object : Runnable {
        override fun run() {
            if (!paused) {
                val (newest, lines) = LogRing.since(seq)
                if (newest < seq) model.clear()
                seq = newest
                if (lines.isNotEmpty()) { model.append(lines); dirty = true }
            }
            if (dirty) {
                dirty = false
                shown = model.visible()
                adapter.notifyDataSetChanged()
                if (autoScroll && shown.isNotEmpty()) list.setSelection(shown.size - 1)
            }
            handler.postDelayed(this, TICK_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = resources.displayMetrics.density
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK) }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding((6 * dp).toInt(), (4 * dp).toInt(), (6 * dp).toInt(), (4 * dp).toInt()) }
        val pause = Button(this).apply { text = "Duraklat" }
        val scroll = Button(this).apply { text = "Otomatik kaydır: açık" }
        val clear = Button(this).apply { text = "Temizle" }
        val close = Button(this).apply { text = "Kapat"; setOnClickListener { finish() } }
        val filter = EditText(this).apply {
            hint = "Filtre"; setSingleLine(); setTextColor(Color.WHITE); setHintTextColor(0xFF888888.toInt())
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { model.filter = s?.toString() ?: ""; dirty = true }
            })
        }
        pause.setOnClickListener { paused = !paused; pause.text = if (paused) "Devam" else "Duraklat" }
        scroll.setOnClickListener { autoScroll = !autoScroll; scroll.text = "Otomatik kaydır: ${if (autoScroll) "açık" else "kapalı"}" }
        clear.setOnClickListener { model.clear(); dirty = true }
        listOf<View>(pause, scroll, clear, filter, close).forEach(bar::addView)
        adapter = LineAdapter()
        list = ListView(this).apply {
            this.adapter = this@ScreenLogActivity.adapter
            divider = null
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            // Touching the list means the user wants to read: stop following the newest line.
            setOnTouchListener { _, _ -> if (autoScroll) { autoScroll = false; scroll.text = "Otomatik kaydır: kapalı" }; false }
        }
        root.addView(bar); root.addView(list)
        setContentView(root)
    }

    override fun onStart() {
        super.onStart()
        LogRing.acquire()
        seq = 0L
        handler.post(tick)
    }

    override fun onStop() {
        handler.removeCallbacks(tick)
        LogRing.release()
        super.onStop()
    }

    private inner class LineAdapter : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(position: Int): Any = shown[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val tv = (convertView as? TextView) ?: TextView(this@ScreenLogActivity).apply {
                typeface = Typeface.MONOSPACE
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                setPadding(8, 0, 8, 0)
            }
            val line = shown[position]
            tv.text = line
            tv.setTextColor(levelColor(ScreenLogModel.level(line)))
            return tv
        }
    }

    companion object {
        private const val TICK_MS = 200L

        fun levelColor(level: Char): Int = when (level) {
            'E' -> 0xFFFF5252.toInt()
            'W' -> 0xFFFFC107.toInt()
            'I' -> 0xFFE0E0E0.toInt()
            'D' -> 0xFF9EC1FF.toInt()
            'V' -> 0xFF888888.toInt()
            else -> 0xFFCCCCCC.toInt()
        }
    }
}
