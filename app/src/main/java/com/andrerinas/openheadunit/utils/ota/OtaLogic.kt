package com.andrerinas.openheadunit.utils.ota

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/** Pure rules of the OTA path: name, size, hash, signature and installer-button checks. No Android types. */
object OtaLogic {
    const val MAX_BYTES = 120L * 1024 * 1024
    const val PENDING_TIMEOUT_MS = 3 * 60_000L

    /** A file name safe to put in filesDir/ota: letters, digits, dot, dash, underscore, always ending in .apk. */
    fun sanitizeName(raw: String?): String {
        val base = (raw ?: "").substringAfterLast('/').substringAfterLast('\\')
        val cleaned = base.map { if (it.isLetterOrDigit() && it.code < 128 || it == '.' || it == '-' || it == '_') it else '_' }
            .joinToString("").trim('.').take(64)
        val stem = cleaned.removeSuffix(".apk").trim('.')
        return if (stem.isEmpty()) "update.apk" else "$stem.apk"
    }

    class Rejection(val code: Int, val message: String)

    /** Null when an upload of [length] bytes (the Content-Length header) is acceptable. */
    fun checkLength(length: Long?, maxBytes: Long = MAX_BYTES): Rejection? = when {
        length == null -> Rejection(411, "Content-Length gerekli / Content-Length required (no chunked)")
        length <= 0 -> Rejection(400, "Empty body")
        length > maxBytes -> Rejection(413, "Too large: $length > $maxBytes")
        else -> null
    }

    class Received(val bytes: Long, val sha256: String)
    class UploadException(val code: Int, message: String) : IOException(message)

    /** Copies exactly [length] bytes from [input] to [out] and returns their SHA-256. Fails on a short body. */
    fun receive(input: InputStream, out: OutputStream, length: Long, maxBytes: Long = MAX_BYTES): Received {
        if (length > maxBytes) throw UploadException(413, "Too large")
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        var left = length
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) throw UploadException(400, "Body ended after ${length - left} of $length bytes")
            out.write(buf, 0, n); md.update(buf, 0, n); left -= n
        }
        out.flush()
        return Received(length, md.digest().joinToString("") { "%02x".format(it) })
    }

    /** True when both certificate sets are non-empty and identical (order does not matter). */
    fun signaturesMatch(running: List<ByteArray>, candidate: List<ByteArray>): Boolean {
        if (running.isEmpty() || candidate.isEmpty()) return false
        fun set(l: List<ByteArray>) = l.map { it.joinToString("") { b -> "%02x".format(b) } }.toSet()
        return set(running) == set(candidate)
    }

    fun describeBuild(versionCode: Long, git: String?, buildTimeMs: Long) = "$versionCode/${git ?: "?"}/$buildTimeMs"

    /** The log line for the first start after an update, or null when nothing changed or there is no earlier build. */
    fun updateMessage(previous: String?, current: String): String? =
        if (previous == null || previous == current) null else "OTA: updated from $previous to $current"

    /** Whether [component] (flattened, e.g. pkg/pkg.Service) is listed in Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES. */
    fun serviceListed(setting: String?, component: String): Boolean {
        if (setting.isNullOrEmpty()) return false
        fun norm(s: String): String {
            val slash = s.indexOf('/')
            if (slash < 0) return s.lowercase()
            val pkg = s.substring(0, slash); val cls = s.substring(slash + 1)
            return (pkg + "/" + (if (cls.startsWith(".")) pkg + cls else cls)).lowercase()
        }
        return setting.split(':').any { norm(it) == norm(component) }
    }
}

/** The "an install WE started is pending" flag with its timeout. */
class OtaPendingWindow(private val timeoutMs: Long = OtaLogic.PENDING_TIMEOUT_MS, private val clock: () -> Long) {
    @Volatile private var armedAt = -1L
    fun arm() { armedAt = clock() }
    fun clear() { armedAt = -1L }
    val active: Boolean get() { val a = armedAt; return a >= 0 && clock() - a <= timeoutMs }
}

/** Decides which package-installer button the accessibility service may click. Anything else is never touched. */
object InstallerButtonMatcher {
    val PACKAGES = setOf("com.android.packageinstaller", "com.google.android.packageinstaller")
    private val IDS = setOf("ok_button", "done_button", "launch_button")
    private val TEXTS = setOf("install", "yükle", "yukle", "update", "güncelle", "guncelle", "next", "ileri", "sonraki",
        "continue", "devam", "ok", "tamam", "done", "bitti", "open", "aç", "ac")
    private val BLOCKED = setOf("cancel", "iptal", "uninstall", "kaldır", "kaldir", "deny", "reddet", "hayır", "no")

    fun matches(packageName: CharSequence?, viewId: String?, text: CharSequence?): Boolean {
        if (packageName?.toString() !in PACKAGES) return false
        val t = text?.toString()?.trim()?.lowercase(java.util.Locale.ROOT)?.replace("\u0307", "").orEmpty()
        if (t in BLOCKED) return false
        val idName = viewId?.substringAfter(":id/")
        return (idName != null && idName in IDS) || t in TEXTS
    }
}
