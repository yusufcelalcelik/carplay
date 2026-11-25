package com.andrerinas.openheadunit.connection.bluetooth.usbdongle.hot

import com.andrerinas.openheadunit.btstack.BtStackApi
import java.util.Properties

/** What a hot btstack archive says about itself (entry [BtStackPolicy.MANIFEST_ENTRY]). */
class HotManifest(val api: Int, val build: String)

/** Which btstack the app runs: the one inside the APK, or the hot archive in filesDir. */
sealed class BtStackSelection {
    class BuiltIn(val reason: String) : BtStackSelection()
    class Hot(val manifest: HotManifest) : BtStackSelection()
}

/**
 * Pure rules of the btstack hot reload: which classes stay in the app's class loader, how a hot archive
 * is described and when it is accepted. No Android types, so the rules are unit tested on the JVM.
 */
object BtStackPolicy {
    const val MANIFEST_ENTRY = "fiorino-hot.properties"
    const val DEX_ENTRY = "classes.dex"
    const val PACKAGE_PREFIX = "com.andrerinas.openheadunit.btstack."
    const val MAX_BYTES = 10L * 1024 * 1024

    /**
     * The API surface the app touches, always loaded by the app's class loader so that both sides agree
     * on the types. None of them may reference an implementation class (a test checks this).
     * Anything else in the btstack package comes from the hot archive when there is one.
     */
    val SHARED: List<String> = listOf(
        "BtStackApi", "BtStack", "BtStackFactory", "BtChannel",
        "BtDongleState", "BtDongleConfig", "BtDongleListener", "WakeMode", "DropHfpAt",
        "HciTransport", "LinkKeyStore", "MemoryLinkKeyStore",
        "BtLog", "NoLog", "Bytes",
        "DebugConsole", "DebugConsoleBackend", "DebugConsoleSession",
    ).map { PACKAGE_PREFIX + it }

    /** True for classes the hot class loader must delegate to the app (not btstack at all, or an API class and its nested classes). */
    fun isShared(className: String): Boolean {
        if (!className.startsWith(PACKAGE_PREFIX)) return true
        return SHARED.any { className == it || className.startsWith("$it$") }
    }

    fun parseManifest(text: String?): HotManifest? {
        if (text == null) return null
        val p = Properties()
        try { p.load(text.reader()) } catch (_: Exception) { return null }
        val api = p.getProperty("api")?.trim()?.toIntOrNull() ?: return null
        val build = p.getProperty("build")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return HotManifest(api, build.take(80))
    }

    /** Why a hot archive described by [manifestText] cannot be used, or null when it can. */
    fun reject(manifestText: String?, hasDex: Boolean, appApi: Int = BtStackApi.VERSION): String? {
        if (!hasDex) return "archive has no $DEX_ENTRY"
        val m = parseManifest(manifestText) ?: return "archive has no valid $MANIFEST_ENTRY (api, build)"
        if (m.api != appApi) return "built for btstack API ${m.api}, this app has API $appApi"
        return null
    }

    fun select(hotPresent: Boolean, manifestText: String?, hasDex: Boolean, appApi: Int = BtStackApi.VERSION): BtStackSelection {
        if (!hotPresent) return BtStackSelection.BuiltIn("no hot archive")
        reject(manifestText, hasDex, appApi)?.let { return BtStackSelection.BuiltIn(it) }
        return BtStackSelection.Hot(parseManifest(manifestText)!!)
    }
}
