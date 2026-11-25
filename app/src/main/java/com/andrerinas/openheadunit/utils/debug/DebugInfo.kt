package com.andrerinas.openheadunit.utils.debug

/**
 * Facts other parts of the app publish for the debug page, so the page does not reach into them.
 * The Wi-Fi Direct group's name and passphrase are what a Mac needs to join it as a legacy client.
 */
object DebugInfo {
    @Volatile var p2pSsid: String? = null
    @Volatile var p2pPassphrase: String? = null
    @Volatile var p2pInterface: String? = null
    @Volatile var p2pUpdatedAtMs: Long = 0L

    fun p2pGroup(ssid: String?, passphrase: String?, iface: String?) {
        p2pSsid = ssid; p2pPassphrase = passphrase; p2pInterface = iface
        p2pUpdatedAtMs = System.currentTimeMillis()
    }

    fun p2pGone() { p2pSsid = null; p2pPassphrase = null; p2pInterface = null; p2pUpdatedAtMs = System.currentTimeMillis() }
}
