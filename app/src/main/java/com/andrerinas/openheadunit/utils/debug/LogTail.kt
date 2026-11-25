package com.andrerinas.openheadunit.utils.debug

import java.io.File
import java.io.RandomAccessFile

/** Tail helpers for /logs/tail. Pure apart from reading the one file given. */
object LogTail {
    const val MAX_READ_BYTES = 256 * 1024

    /** The last [n] lines of [file], reading at most [MAX_READ_BYTES] from its end. */
    fun lastLines(file: File, n: Int): List<String> {
        if (n <= 0 || !file.isFile) return emptyList()
        return try {
            val raf = RandomAccessFile(file, "r")
            try {
                val len = raf.length()
                val start = (len - MAX_READ_BYTES).coerceAtLeast(0)
                raf.seek(start)
                val buf = ByteArray((len - start).toInt())
                raf.readFully(buf)
                var text = String(buf, Charsets.UTF_8)
                if (start > 0) text = text.substringAfter('\n', "") // the first line is cut
                text.split('\n').dropLastWhile { it.isEmpty() }.takeLast(n)
            } finally { try { raf.close() } catch (_: Exception) {} }
        } catch (_: Exception) { emptyList() }
    }

    /**
     * The newest [n] lines: the ring's, and when it holds fewer, the end of the newest log file in
     * front of them, separated by a marker so the two formats are not mistaken for one.
     */
    fun merge(ring: List<String>, fileLines: List<String>, fileName: String?, n: Int): List<String> {
        if (ring.size >= n || fileLines.isEmpty()) return ring.takeLast(n)
        val need = n - ring.size - 1
        val older = fileLines.takeLast(need.coerceAtLeast(0))
        if (older.isEmpty()) return ring.takeLast(n)
        return older + "--- ${fileName ?: "log dosyası"} sonu, buradan sonrası canlı ---" + ring
    }
}
