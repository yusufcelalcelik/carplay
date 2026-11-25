package com.andrerinas.openheadunit.btstack

/** Where the stack writes its log lines. The app routes this to AppLog, the harness to stdout and a file. */
interface BtLog {
    fun log(message: String)
}

object NoLog : BtLog {
    override fun log(message: String) {}
}

/** Byte helpers. Everything on the Bluetooth wire is little endian except SDP, RFCOMM lengths and the AA framing. */
object Bytes {
    val EMPTY = ByteArray(0)

    fun u8(b: ByteArray, o: Int): Int = b[o].toInt() and 0xFF
    fun le16(b: ByteArray, o: Int): Int = u8(b, o) or (u8(b, o + 1) shl 8)
    fun be16(b: ByteArray, o: Int): Int = (u8(b, o) shl 8) or u8(b, o + 1)
    fun be32(b: ByteArray, o: Int): Long =
        (u8(b, o).toLong() shl 24) or (u8(b, o + 1).toLong() shl 16) or (u8(b, o + 2).toLong() shl 8) or u8(b, o + 3).toLong()

    fun putLe16(v: Int): ByteArray = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())
    fun putBe16(v: Int): ByteArray = byteArrayOf(((v shr 8) and 0xFF).toByte(), (v and 0xFF).toByte())
    fun putBe32(v: Long): ByteArray = byteArrayOf(
        ((v shr 24) and 0xFF).toByte(), ((v shr 16) and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(), (v and 0xFF).toByte()
    )

    fun hex(b: ByteArray, off: Int = 0, len: Int = b.size - off): String {
        val sb = StringBuilder(len * 2)
        for (i in off until off + len) {
            sb.append(HEX[(b[i].toInt() shr 4) and 0xF]).append(HEX[b[i].toInt() and 0xF])
        }
        return sb.toString()
    }

    fun fromHex(s: String): ByteArray {
        val clean = s.replace(" ", "").replace(":", "")
        require(clean.length % 2 == 0) { "odd hex length" }
        return ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    private val HEX = "0123456789abcdef".toCharArray()

    fun concat(vararg parts: ByteArray): ByteArray {
        var n = 0
        for (p in parts) n += p.size
        val out = ByteArray(n)
        var o = 0
        for (p in parts) { System.arraycopy(p, 0, out, o, p.size); o += p.size }
        return out
    }
}

/** Bluetooth device addresses are canonical upper-case `AA:BB:CC:DD:EE:FF` strings; on the wire they are 6 bytes, LSB first. */
object BdAddr {
    fun fromWire(b: ByteArray, off: Int): String {
        val sb = StringBuilder(17)
        for (i in 5 downTo 0) {
            if (sb.isNotEmpty()) sb.append(':')
            sb.append("%02X".format(b[off + i].toInt() and 0xFF))
        }
        return sb.toString()
    }

    fun toWire(addr: String): ByteArray {
        val parts = addr.split(':')
        require(parts.size == 6) { "bad address $addr" }
        val out = ByteArray(6)
        for (i in 0 until 6) out[5 - i] = parts[i].toInt(16).toByte()
        return out
    }
}

/** [StackExecutor] on one daemon thread. */
class ThreadStackExecutor(name: String = "btstack") : StackExecutor {
    private val pool = java.util.concurrent.ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, name).also { it.isDaemon = true; thread = it }
    }
    @Volatile private var thread: Thread? = null

    override fun post(r: () -> Unit) {
        if (pool.isShutdown) return
        pool.execute { guard(r) }
    }

    override fun postDelayed(delayMs: Long, r: () -> Unit): Cancelable {
        if (pool.isShutdown) return object : Cancelable { override fun cancel() {} }
        val f = pool.schedule({ guard(r) }, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        return object : Cancelable { override fun cancel() { f.cancel(false) } }
    }

    private fun guard(r: () -> Unit) {
        try { r() } catch (t: Throwable) { System.err.println("btstack: uncaught ${t}"); t.printStackTrace() }
    }

    override fun isStackThread(): Boolean = Thread.currentThread() === thread
    fun shutdown() { pool.shutdownNow() }
}

/** Developer switches of the stack. Everything here defaults to quiet. */
object BtDebug {
    /** Per-frame RFCOMM hex logging (TX, RX, L2CAP in). Off unless a developer turns it on (harness `--frame-log`). */
    @Volatile var frameLog = false
}

/** Lets at most [perSecond] lines through per second and says how many were suppressed. */
class LogLimiter(private val perSecond: Int = 20, private val now: () -> Long = System::currentTimeMillis) {
    private var windowStart = 0L
    private var count = 0
    private var dropped = 0
    /** Runs [emit] with the line unless the budget is spent; the first line of a new window reports the drops. */
    @Synchronized fun log(log: BtLog, line: () -> String) {
        val t = now()
        if (t - windowStart >= 1000) {
            windowStart = t; count = 0
            if (dropped > 0) { log.log("(frame log: $dropped lines suppressed by the rate limit)"); dropped = 0 }
        }
        if (count < perSecond) { count++; log.log(line()) } else dropped++
    }
}

/** Delay between dialling attempts toward an absent phone: doubles from [minMs] up to [maxMs]; [reset] on contact. */
class WakeBackoff(private val minMs: Long = 10_000, private val maxMs: Long = 300_000) {
    var attempts = 0
        private set
    /** The delay to use before the next automatic attempt, advancing the schedule. */
    fun next(): Long {
        val d = minOf(maxMs, minMs shl minOf(attempts, 20))
        attempts++
        return d
    }
    /** The delay [next] would return, without advancing. */
    fun current(): Long = minOf(maxMs, minMs shl minOf(attempts, 20))
    fun reset() { attempts = 0 }
}
