package com.andrerinas.openheadunit.utils.debug

import java.security.SecureRandom
import java.util.Random

/** A parsed request line plus headers. Header names are lower case. */
class DebugRequest(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>) {
    fun int(name: String, default: Int, range: IntRange): Int =
        (query[name]?.toIntOrNull() ?: default).coerceIn(range.first, range.last)
}

/** Request parsing, response heads, SSE framing, JSON and PIN rules of the debug server. All pure. */
object DebugHttp {
    const val MAX_HEAD_BYTES = 8192

    /** @param lines the request line followed by header lines, without the empty terminator. */
    fun parse(lines: List<String>): DebugRequest? {
        val first = lines.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val parts = first.split(' ').filter { it.isNotEmpty() }
        if (parts.size < 2 || !parts[1].startsWith("/")) return null
        if (parts.size >= 3 && !parts[2].startsWith("HTTP/")) return null
        val target = parts[1]
        val rawPath = target.substringBefore('?')
        val rawQuery = target.substringAfter('?', "")
        val headers = HashMap<String, String>()
        for (line in lines.drop(1)) {
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
        }
        return DebugRequest(parts[0].uppercase(), urlDecode(rawPath), parseQuery(rawQuery), headers)
    }

    fun parseQuery(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (pair in raw.split('&')) {
            if (pair.isEmpty()) continue
            val key = urlDecode(pair.substringBefore('='))
            if (key !in map) map[key] = urlDecode(pair.substringAfter('=', ""))
        }
        return map
    }

    /** %XX and + decoding; a malformed escape is kept as written. */
    fun urlDecode(s: String): String {
        if (s.indexOf('%') < 0 && s.indexOf('+') < 0) return s
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length && hex(s[i + 1]) >= 0 && hex(s[i + 2]) >= 0) {
                out.write(hex(s[i + 1]) * 16 + hex(s[i + 2])); i += 3
            } else if (c == '+') { out.write(' '.code); i++ }
            else { out.write(c.toString().toByteArray(Charsets.UTF_8)); i++ }
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun hex(c: Char) = Character.digit(c, 16)

    fun reason(code: Int) = when (code) {
        200 -> "OK"; 400 -> "Bad Request"; 403 -> "Forbidden"; 404 -> "Not Found"
        405 -> "Method Not Allowed"; 429 -> "Too Many Requests"; 431 -> "Request Header Fields Too Large"
        409 -> "Conflict"; 411 -> "Length Required"; 413 -> "Payload Too Large"; 422 -> "Unprocessable Entity"; 507 -> "Insufficient Storage"
        500 -> "Internal Server Error"; 503 -> "Service Unavailable"; else -> "Status"
    }

    /** The response head. A null [length] means the body ends when the connection closes. */
    fun head(code: Int, type: String, length: Long?, extra: String = ""): String =
        "HTTP/1.1 $code ${reason(code)}\r\nContent-Type: $type\r\n" +
            (if (length != null) "Content-Length: $length\r\n" else "") +
            "Cache-Control: no-store\r\nConnection: close\r\n$extra\r\n"

    // --- PIN ---

    const val PIN_DIGITS = 4

    fun newPin(random: Random = SecureRandom()): String =
        String.format(java.util.Locale.ROOT, "%0${PIN_DIGITS}d", random.nextInt(10_000))

    fun isValidPin(pin: String?): Boolean = pin != null && pin.length == PIN_DIGITS && pin.all { it in '0'..'9' }

    /** The PIN the client sent: the X-Pin header wins over ?pin=. */
    fun pinAttempt(request: DebugRequest): String? = request.headers["x-pin"]?.takeIf { it.isNotEmpty() } ?: request.query["pin"]

    // --- Server-Sent Events ---

    object Sse {
        /** One event. Newlines in [data] become further `data:` fields, as the format requires. */
        fun event(data: String, id: Long? = null): String {
            val sb = StringBuilder()
            if (id != null) sb.append("id: ").append(id).append('\n')
            for (line in data.replace("\r\n", "\n").replace('\r', '\n').split('\n')) sb.append("data: ").append(line).append('\n')
            return sb.append('\n').toString()
        }

        /** A comment line, used as a keep-alive; clients ignore it. */
        fun comment(text: String): String = ": ${text.replace('\n', ' ')}\n\n"

        const val CONTENT_TYPE = "text/event-stream; charset=utf-8"
    }

    // --- JSON ---

    object Json {
        fun escape(s: String): String {
            val sb = StringBuilder(s.length + 8)
            for (c in s) when {
                c == '"' -> sb.append("\\\""); c == '\\' -> sb.append("\\\\")
                c == '\n' -> sb.append("\\n"); c == '\r' -> sb.append("\\r"); c == '\t' -> sb.append("\\t")
                c < ' ' -> sb.append(String.format("\\u%04x", c.code))
                else -> sb.append(c)
            }
            return sb.toString()
        }

        /** Maps, lists, strings, numbers, booleans and null. Anything else is written as a string. */
        fun render(value: Any?): String = when (value) {
            null -> "null"
            is Boolean -> value.toString()
            is Float -> if (value.isFinite()) value.toString() else "null"
            is Double -> if (value.isFinite()) value.toString() else "null"
            is Number -> value.toString()
            is Map<*, *> -> value.entries.joinToString(",", "{", "}") { "\"${escape(it.key.toString())}\":${render(it.value)}" }
            is Iterable<*> -> value.joinToString(",", "[", "]") { render(it) }
            else -> "\"${escape(value.toString())}\""
        }
    }
}
