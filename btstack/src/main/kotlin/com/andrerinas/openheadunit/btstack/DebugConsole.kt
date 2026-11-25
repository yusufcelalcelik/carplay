package com.andrerinas.openheadunit.btstack

/**
 * What the Bluetooth debug console can ask of its host. Deliberately narrow: read-only views plus a
 * fixed list of named actions. There is no way to run an arbitrary command through it.
 */
interface DebugConsoleBackend {
    fun status(): List<String>
    fun tail(n: Int): List<String>
    fun logcat(n: Int): List<String>
    /** The names [action] accepts. */
    fun actions(): List<String>
    /** Runs one of [actions]; returns a one-line result. */
    fun action(name: String): String
    /** Live log lines go to [sink] until the returned function is called. */
    fun subscribe(sink: (String) -> Unit): () -> Unit
}

/**
 * One console session: bytes in (typed characters), text out. Pure; the RFCOMM glue is [attach].
 * Pairing is the only access control: only a paired Bluetooth device can reach the serial channel.
 */
class DebugConsoleSession(private val backend: DebugConsoleBackend, private val out: (String) -> Unit) {
    companion object {
        const val PROMPT = "fiorino> "
        const val MAX_N = 2000
        const val MAX_LINE = 400
        const val MAX_INPUT = 512
        val HELP = listOf(
            "commands:",
            "  help              this text",
            "  ping              answers pong",
            "  status            connection and Bluetooth state",
            "  tail N            last N app log lines (default 50)",
            "  follow            stream new log lines; 'stop' ends it",
            "  logcat N          last N lines of the app's logcat",
            "  action <name>     run a named action (see 'action')",
        )
    }

    private val line = StringBuilder()
    private var unsubscribe: (() -> Unit)? = null
    private var lastWasCr = false
    @Volatile var closed = false
        private set

    fun greet() { send("Fiorino debug console. Type 'help'."); prompt() }

    /** Typed bytes from the terminal; lines end at CR, LF or CRLF; backspace edits. */
    fun onBytes(data: ByteArray) {
        for (b in data) {
            val c = b.toInt() and 0xFF
            when {
                c == 13 -> { lastWasCr = true; endLine() }
                c == 10 -> { if (!lastWasCr) endLine(); lastWasCr = false }
                c == 8 || c == 127 -> { lastWasCr = false; if (line.isNotEmpty()) line.setLength(line.length - 1) }
                c in 32..126 -> { lastWasCr = false; if (line.length < MAX_INPUT) line.append(c.toChar()) }
                else -> lastWasCr = false
            }
        }
    }

    private fun endLine() {
        val text = line.toString().trim()
        line.setLength(0)
        if (text.isEmpty()) { if (unsubscribe == null) prompt(); return }
        run(text)
    }

    private fun send(s: String) = out(s.replace("\r\n", "\n").replace("\n", "\r\n") + "\r\n")
    private fun prompt() = out(PROMPT)

    fun run(command: String) {
        val parts = command.trim().split(Regex("\\s+"))
        val cmd = parts[0].lowercase()
        val arg = parts.drop(1)
        if (unsubscribe != null && cmd != "stop") { send("following; type 'stop' first"); return }
        try {
            when (cmd) {
                "help", "?" -> HELP.forEach { send(it) }
                "ping" -> send("pong")
                "status" -> backend.status().forEach { send(clip(it)) }
                "tail" -> lines(backend.tail(count(arg, 50)))
                "logcat" -> lines(backend.logcat(count(arg, 50)))
                "follow" -> {
                    send("following, 'stop' ends it")
                    unsubscribe = backend.subscribe { l -> if (!closed) send(clip(l)) }
                    return
                }
                "stop" -> { if (unsubscribe != null) { unsubscribe?.invoke(); unsubscribe = null; send("stopped") } else send("not following") }
                "action" -> {
                    if (arg.isEmpty()) send("actions: " + backend.actions().joinToString(", "))
                    else if (arg[0] !in backend.actions()) send("unknown action '${arg[0]}'; actions: " + backend.actions().joinToString(", "))
                    else send(backend.action(arg[0]))
                }
                else -> send("unknown command '$cmd', try 'help'")
            }
        } catch (e: Exception) {
            send("error: ${e.javaClass.simpleName}: ${e.message}")
        }
        prompt()
    }

    private fun count(arg: List<String>, default: Int): Int = (arg.firstOrNull()?.toIntOrNull() ?: default).coerceIn(1, MAX_N)
    private fun lines(l: List<String>) { l.forEach { send(clip(it)) }; send("-- ${l.size} lines") }
    private fun clip(s: String) = if (s.length > MAX_LINE) s.substring(0, MAX_LINE) + "…" else s.replace("\r", " ").replace("\n", " ")

    fun close() { closed = true; unsubscribe?.invoke(); unsubscribe = null }
}

object DebugConsole {
    /** Connects a session to an RFCOMM channel. */
    fun attach(ch: RfcommChannel, backend: DebugConsoleBackend): DebugConsoleSession {
        val s = DebugConsoleSession(backend) { ch.write(it.toByteArray(Charsets.UTF_8)) }
        ch.onData = { s.onBytes(it) }
        ch.onClose = { s.close() }
        s.greet()
        return s
    }
}
