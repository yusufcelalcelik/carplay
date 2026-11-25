package com.andrerinas.openheadunit.utils

/**
 * The lines the on-screen log shows: a bounded copy of the [LogRing] stream plus a text filter. Pure.
 * Ring lines look like `HH:MM:SS.mmm L message`, L being the level letter.
 */
class ScreenLogModel(private val capacity: Int = LogRing.CAPACITY) {
    private val all = ArrayDeque<String>()
    var filter: String = ""

    fun append(lines: List<String>) {
        for (l in lines) all.addLast(l)
        while (all.size > capacity) all.removeFirst()
    }

    fun clear() = all.clear()

    val size: Int get() = all.size

    /** The lines that contain the filter text, ignoring case; every line while the filter is blank. */
    fun visible(): List<String> {
        val f = filter.trim()
        return if (f.isEmpty()) all.toList() else all.filter { it.contains(f, ignoreCase = true) }
    }

    companion object {
        /** The level letter of a ring line, or '?' for anything else. */
        fun level(line: String): Char =
            if (line.length > 14 && line[12] == ' ' && line[14] == ' ' && line[13] in "VDIWE") line[13] else '?'

        /** The last [n] lines of a ring snapshot, for the overlay. */
        fun lastLines(lines: List<String>, n: Int): List<String> = lines.takeLast(n)
    }
}
