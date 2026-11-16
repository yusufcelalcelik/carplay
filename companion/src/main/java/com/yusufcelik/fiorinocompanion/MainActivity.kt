package com.yusufcelik.fiorinocompanion

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private companion object {
        const val GH = "com.google.android.projection.gearhead"
        const val REQ_PERM = 1
    }

    private class Dev(val name: String, val mac: String, val connected: String)

    private val df = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var infoView: TextView
    private lateinit var devList: LinearLayout
    private lateinit var ipField: EditText
    private lateinit var portField: EditText
    private var devices = listOf<Dev>()
    private var selectedMac: String? = null
    private var firstStart = true
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var aclReceiver: BroadcastReceiver? = null
    private val logText = StringBuilder()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun btn(text: String, color: Int, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        textSize = 17f
        isAllCaps = false
        setTextColor(Color.WHITE)
        setBackgroundColor(color)
        setPadding(dp(12), dp(18), dp(12), dp(18))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
        setOnClickListener { onClick() }
    }

    private fun title(t: String) = TextView(this).apply {
        text = t; textSize = 20f; setTextColor(Color.BLACK)
        setPadding(0, dp(18), 0, dp(6)); setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(24), dp(16), dp(24)) }
        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)

        root.addView(TextView(this).apply {
            text = "Arabada, CAR-KIT bağlıyken önce A'ya bas. Ekranda bir şey olmazsa 30 saniye bekle, sonra B ve C'yi dene. Bitince 'Logu paylaş' ile gönder."
            textSize = 17f; setTextColor(Color.rgb(0x33, 0x33, 0x33))
            setBackgroundColor(Color.rgb(0xFF, 0xF3, 0xCD)); setPadding(dp(12), dp(12), dp(12), dp(12))
        })

        root.addView(title("Bilgi"))
        infoView = TextView(this).apply { textSize = 15f; setTextColor(Color.BLACK) }
        root.addView(infoView)

        root.addView(title("Araç Bluetooth'u"))
        devList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(devList)
        root.addView(btn("Yenile", Color.GRAY) { refreshAll(true) })

        root.addView(title("Teyp adresi"))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        ipField = EditText(this).apply { setText("192.168.49.1"); hint = "IP"; inputType = InputType.TYPE_CLASS_PHONE }
        portField = EditText(this).apply { setText("5288"); hint = "Port"; inputType = InputType.TYPE_CLASS_NUMBER }
        row.addView(ipField, LinearLayout.LayoutParams(0, -2, 2f))
        row.addView(portField, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(row)

        root.addView(btn("A — Kablosuz başlat (Android Auto 17.4+)", Color.rgb(0x1B, 0x7F, 0x3B)) { testA() })
        root.addView(btn("B — Eski yöntem: başlatma ekranı (≤17.3)", Color.rgb(0x1F, 0x5F, 0xBF)) { testB() })
        root.addView(btn("C — Eski yöntem: yayın (≤17.3)", Color.rgb(0x7B, 0x3F, 0xA8)) { testC() })

        root.addView(title("Log"))
        logScroll = ScrollView(this).apply { setBackgroundColor(Color.rgb(0x20, 0x20, 0x20)) }
        logView = TextView(this).apply {
            textSize = 12f; setTextColor(Color.rgb(0xDD, 0xFF, 0xDD)); typeface = android.graphics.Typeface.MONOSPACE
            setPadding(dp(8), dp(8), dp(8), dp(8)); setTextIsSelectable(true)
        }
        logScroll.addView(logView)
        root.addView(logScroll, LinearLayout.LayoutParams(-1, dp(300)))
        // Nested scroll: let the log scroll on its own when touched.
        logScroll.setOnTouchListener { v, _ -> v.parent.requestDisallowInterceptTouchEvent(true); false }
        root.addView(btn("Logu paylaş", Color.rgb(0xC6, 0x28, 0x28)) { shareLog() })
        root.addView(btn("Temizle", Color.GRAY) { logText.setLength(0); logView.text = "" })

        needPermissions()
    }

    private fun needPermissions() {
        val want = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
            want += Manifest.permission.BLUETOOTH_CONNECT
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
            want += Manifest.permission.ACCESS_FINE_LOCATION
        if (want.isNotEmpty()) requestPermissions(want.toTypedArray(), REQ_PERM) else refreshAll(firstStart)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        perms.forEachIndexed { i, p -> log("İzin $p: " + if (res.getOrNull(i) == PackageManager.PERMISSION_GRANTED) "verildi" else "REDDEDİLDİ") }
        refreshAll(true)
    }

    override fun onStart() {
        super.onStart()
        registerListeners()
    }

    override fun onStop() {
        super.onStop()
        unregisterListeners()
    }

    // ---- logging ----

    private fun log(msg: String) {
        val line = df.format(Date()) + " " + msg
        runOnUiThread {
            logText.append(line).append('\n')
            logView.text = logText
            logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }
        try {
            File(getExternalFilesDir(null), "fiorino_test.log").appendText(line + "\n")
        } catch (_: Throwable) {
        }
    }

    private fun shareLog() {
        val i = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Fiorino Test logu")
            putExtra(Intent.EXTRA_TEXT, logText.toString())
        }
        try { startActivity(Intent.createChooser(i, "Logu paylaş")) } catch (e: Exception) { log("Paylaşma hatası: $e") }
    }

    // ---- info / devices ----

    private fun refreshAll(logIt: Boolean) {
        firstStart = false
        val info = buildInfo()
        infoView.text = info
        loadDevices()
        renderDevices()
        if (logIt) {
            log("== Bilgi ==")
            info.lines().forEach { log(it) }
            log("== Bluetooth cihazları ==")
            if (devices.isEmpty()) log("(eşleşmiş cihaz yok / izin yok)")
            devices.forEach { log("${it.name} ${it.mac} ${it.connected}") }
            log("Seçili: $selectedMac")
        }
    }

    private fun buildInfo(): String {
        val sb = StringBuilder()
        try {
            @Suppress("DEPRECATION")
            val pi = packageManager.getPackageInfo(GH, 0)
            @Suppress("DEPRECATION")
            val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
            sb.append("Android Auto: ${pi.versionName} (kod $code)\n")
        } catch (e: PackageManager.NameNotFoundException) {
            sb.append("Android Auto yüklü değil\n")
        } catch (e: Exception) {
            sb.append("Android Auto: okunamadı ($e)\n")
        }
        sb.append("Telefon: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n")
        var ssid = "bilinmiyor"
        var ip = "bilinmiyor"
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val net = cm.activeNetwork
            val caps = net?.let { cm.getNetworkCapabilities(it) }
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                val wi = caps.transportInfo as? WifiInfo
                val s = wi?.ssid
                if (s != null && s != WifiManager.UNKNOWN_SSID) ssid = s.trim('"')
            }
            val lp: LinkProperties? = net?.let { cm.getLinkProperties(it) }
            val a = lp?.linkAddresses?.firstOrNull { it.address is java.net.Inet4Address }?.address?.hostAddress
            if (a != null) ip = a
        } catch (e: Throwable) {
            log("Wi-Fi bilgisi okunamadı: $e")
        }
        sb.append("Wi-Fi SSID: $ssid\nIP: $ip")
        return sb.toString()
    }

    private fun isConnected(d: BluetoothDevice): String = try {
        if (d.javaClass.getMethod("isConnected").invoke(d) as Boolean) "BAĞLI" else "bağlı değil"
    } catch (e: Throwable) { "?" }

    private fun loadDevices() {
        try {
            val ad = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter as BluetoothAdapter?
            if (ad == null) { log("Bluetooth adaptörü yok"); devices = emptyList(); return }
            devices = ad.bondedDevices.map { Dev(it.name ?: "(isimsiz)", it.address, isConnected(it)) }
        } catch (e: SecurityException) {
            log("Bluetooth izni yok: $e"); devices = emptyList()
        } catch (e: Throwable) {
            log("Bluetooth listesi hatası: $e"); devices = emptyList()
        }
        val current = selectedMac
        if (current == null || devices.none { it.mac == current }) {
            selectedMac = (devices.firstOrNull { it.name.contains("CAR-KIT", true) }
                ?: devices.firstOrNull { it.connected == "BAĞLI" })?.mac
        }
    }

    private fun renderDevices() {
        devList.removeAllViews()
        if (devices.isEmpty()) {
            devList.addView(TextView(this).apply { text = "Eşleşmiş cihaz bulunamadı"; textSize = 15f })
            return
        }
        for (d in devices) {
            val sel = d.mac == selectedMac
            devList.addView(TextView(this).apply {
                text = (if (sel) "● " else "○ ") + "${d.name}\n    ${d.mac}  ${d.connected}"
                textSize = 16f
                setTextColor(Color.BLACK)
                setBackgroundColor(if (sel) Color.rgb(0xC8, 0xE6, 0xC9) else Color.rgb(0xEE, 0xEE, 0xEE))
                setPadding(dp(12), dp(12), dp(12), dp(12))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) }
                setOnClickListener { selectedMac = d.mac; log("Seçildi: ${d.name} ${d.mac}"); renderDevices() }
            })
        }
    }

    // ---- listeners ----

    private fun registerListeners() {
        if (aclReceiver == null) {
            aclReceiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    val d: BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33)
                        i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    else @Suppress("DEPRECATION") i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    val name = try { d?.name } catch (_: SecurityException) { null }
                    log("BT olayı: ${i.action?.substringAfterLast('.')} ${name ?: "?"} ${d?.address ?: "?"}")
                }
            }
            val f = IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED); addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            }
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(aclReceiver, f, Context.RECEIVER_EXPORTED)
            else registerReceiver(aclReceiver, f)
        }
        if (netCallback == null) {
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(n: Network) { log("Ağ: açıldı $n") }
                override fun onLost(n: Network) { log("Ağ: kayboldu $n") }
                override fun onCapabilitiesChanged(n: Network, c: NetworkCapabilities) {
                    val t = listOf(NetworkCapabilities.TRANSPORT_WIFI to "WIFI", NetworkCapabilities.TRANSPORT_BLUETOOTH to "BT",
                        NetworkCapabilities.TRANSPORT_CELLULAR to "CELL", NetworkCapabilities.TRANSPORT_VPN to "VPN")
                        .filter { c.hasTransport(it.first) }.joinToString("+") { it.second }
                    log("Ağ: özellik değişti $n [$t]")
                }
                override fun onLinkPropertiesChanged(n: Network, lp: LinkProperties) {
                    log("Ağ: bağlantı değişti $n ${lp.interfaceName} ${lp.linkAddresses}")
                }
            }
            try {
                (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).registerDefaultNetworkCallback(cb)
                netCallback = cb
            } catch (e: Throwable) { log("Ağ dinleyici hatası: $e") }
        }
    }

    private fun unregisterListeners() {
        aclReceiver?.let { try { unregisterReceiver(it) } catch (_: Throwable) {} }
        aclReceiver = null
        netCallback?.let { try { (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(it) } catch (_: Throwable) {} }
        netCallback = null
    }

    // ---- tests ----

    private fun portInt() = portField.text.toString().trim().toIntOrNull() ?: 5288
    private fun ipStr() = ipField.text.toString().trim()

    private fun reportComponent(kind: String, cn: ComponentName) {
        val pm = packageManager
        try {
            @Suppress("DEPRECATION")
            val ci = when (kind) {
                "receiver" -> pm.getReceiverInfo(cn, 0)
                else -> pm.getActivityInfo(cn, 0)
            }
            log("Bileşen var: ${cn.shortClassName} ($kind) etkin=${ci.isEnabled} dışa açık=${ci.exported} izin=${ci.permission}")
            val state = pm.getComponentEnabledSetting(cn)
            log("  etkinleştirme durumu=$state (0=varsayılan,1=açık,2=kapalı)")
        } catch (e: PackageManager.NameNotFoundException) {
            log("Bileşen YOK: ${cn.flattenToShortString()} ($kind) — $e")
        } catch (e: Throwable) {
            log("Bileşen sorgu hatası: $e")
        }
    }

    private fun dump(i: Intent) {
        log("  intent: $i")
        i.extras?.keySet()?.forEach { k -> log("  extra $k = ${i.extras?.get(k)} (${i.extras?.get(k)?.javaClass?.simpleName})") }
    }

    private fun testA() {
        log("===== TEST A =====")
        val mac = selectedMac
        if (mac == null) { log("Cihaz seçilmedi, A iptal"); return }
        val cn = ComponentName(GH, "com.google.android.apps.auto.wireless.bluetooth.WifiBluetoothReceiver")
        reportComponent("receiver", cn)
        try {
            val i = Intent("com.google.android.projection.gearhead.START_WIRELESS_PROJECTION")
            i.component = cn
            i.putExtra("DEVICE_ADDRESS", mac)
            i.addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            dump(i)
            sendBroadcast(i)
            log("A: sendBroadcast çağrıldı (hata yok)")
        } catch (e: Throwable) { log("A: HATA $e") }
    }

    private fun testB() {
        log("===== TEST B =====")
        val cn = ComponentName(GH, "com.google.android.apps.auto.wireless.setup.service.impl.WirelessStartupActivity")
        reportComponent("activity", cn)
        try {
            val ip = ipStr(); val port = portInt()
            val i = Intent().apply {
                component = cn
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra("PARAM_HOST_ADDRESS", ip)
                putExtra("PARAM_SERVICE_PORT", port)
                putExtra("ip_address", ip)
                putExtra("projection_port", port)
            }
            dump(i)
            startActivity(i)
            log("B: startActivity çağrıldı (hata yok)")
        } catch (e: SecurityException) { log("B: bu sürümde kapalı (SecurityException) $e")
        } catch (e: android.content.ActivityNotFoundException) { log("B: bu sürümde kapalı (ActivityNotFoundException) $e")
        } catch (e: Throwable) { log("B: HATA $e") }
    }

    private fun testC() {
        log("===== TEST C =====")
        val cn = ComponentName(GH, "com.google.android.apps.auto.wireless.setup.receiver.WirelessStartupReceiver")
        reportComponent("receiver", cn)
        try {
            val i = Intent("com.google.android.apps.auto.wireless.setup.receiver.wirelessstartup.START")
            i.component = cn
            i.putExtra("ip_address", ipStr())
            i.putExtra("projection_port", portInt())
            dump(i)
            sendBroadcast(i)
            log("C: sendBroadcast çağrıldı (hata yok)")
        } catch (e: Throwable) { log("C: HATA $e") }
    }
}
