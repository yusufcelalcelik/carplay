package com.andrerinas.openheadunit.btstack.harness

import com.andrerinas.openheadunit.btstack.*
import java.io.File
import java.io.PrintWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Properties
import java.util.concurrent.CountDownLatch

/** Link keys in a properties file: `ADDR=hexkey:type`. */
class FileLinkKeyStore(private val file: File) : LinkKeyStore {
    private val props = Properties().also { if (file.exists()) file.inputStream().use { s -> it.load(s) } }
    private var last: String? = props.getProperty("_last")
    @Synchronized override fun get(addr: String): ByteArray? = props.getProperty(addr)?.substringBefore(':')?.let { Bytes.fromHex(it) }
    @Synchronized override fun put(addr: String, key: ByteArray, keyType: Int) {
        props.setProperty(addr, Bytes.hex(key) + ":" + keyType)
        file.outputStream().use { props.store(it, "btstack link keys") }
    }
    @Synchronized override fun setLastPeer(addr: String) {
        props.setProperty("_last", addr); last = addr
        file.outputStream().use { props.store(it, "btstack link keys") }
    }
    @Synchronized override fun lastPeer(): String? = last
}

/** The harness's own log lines plus a fake generator, so the console can be exercised without an app. */
class HarnessBackend(private val stack: () -> BtDongleStack?) : DebugConsoleBackend {
    private val ring = java.util.ArrayDeque<String>()
    private val subs = java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()
    private val started = System.currentTimeMillis()
    fun add(line: String) {
        synchronized(ring) { ring.addLast(line); while (ring.size > 2000) ring.removeFirst() }
        subs.forEach { it(line) }
    }
    init {
        Thread({
            var n = 0
            while (true) { Thread.sleep(3000); add("%tT [fake] heartbeat #%d".format(Date(), ++n)) }
        }, "fake-log").also { it.isDaemon = true }.start()
    }
    override fun status() = listOf(
        "harness up ${(System.currentTimeMillis() - started) / 1000}s",
        "bluetooth: ${stack()?.state} address ${stack()?.localAddress} phone ${stack()?.phoneAddress ?: "none"}",
    )
    override fun tail(n: Int) = synchronized(ring) { ring.toList().takeLast(n) }
    override fun logcat(n: Int) = listOf("(no logcat on the Mac harness)")
    override fun actions() = listOf("wake")
    override fun action(name: String): String { stack()?.wakePhone(); return "wake requested" }
    override fun subscribe(sink: (String) -> Unit): () -> Unit { subs.add(sink); return { subs.remove(sink) } }
}

private fun usage() {
    println("""
        Fiorino Bluetooth dongle harness. Requires tools/btdongle/hci_bridge.py running.
          --host H            bridge host (default 127.0.0.1)
          --port P            bridge port (default 8777)
          --name N            Bluetooth name to advertise (default "Fiorino Auto")
          --ssid S --key K    Wi-Fi credentials handed to the phone (dummy is fine)
          --bssid B           default 02:00:00:00:00:01
          --ip A --wifi-port P  where the phone should open the projection session (default 192.168.49.1 5288)
          --keys FILE         link key file (default btdongle-keys.properties)
          --log FILE          log file (default btdongle-harness.log)
          --dial ADDR         dial this phone (hands-free) instead of waiting
          --no-hfp            never dial the phone (same as --wake none)
          --no-hfp-record     do not publish the Hands-Free SDP record / RFCOMM channel 7, and drop the Telephony
                              bit from the class of device (0x240420 instead of 0x640420)
          --wake MODE         hfp (dial + hands-free link, default) | hfp-until-aa (as hfp, but close the
                              hands-free channel once Android Auto is under way; re-offered when AA ends) |
                              acl (dial, authenticate, encrypt, open no profile; the phone ignores this) | none
          --drop-hfp-at W     for hfp-until-aa: aa (when the AA channel opens, default) | wifistart (on WifiStartResponse)
          --frame-log         log every RFCOMM frame as hex (rate limited to 20 lines/s; off by default)
          --cod HEX           override the class of device, e.g. 240420
          --scan SECONDS      run an inquiry for neighbours after init (proves the radio works)
          --duration SECONDS  exit after this long (default: run until Ctrl-C)
    """.trimIndent())
}

fun main(args: Array<String>) {
    val a = HashMap<String, String>()
    var i = 0
    while (i < args.size) {
        val k = args[i]
        if (k == "--help" || k == "-h") { usage(); return }
        if (k == "--no-hfp") { a["no-hfp"] = "1"; i++; continue }
        if (k == "--frame-log") { BtDebug.frameLog = true; i++; continue }
        if (k == "--no-hfp-record") { a["no-hfp-record"] = "1"; i++; continue }
        a[k.removePrefix("--")] = args.getOrNull(i + 1) ?: ""
        i += 2
    }
    val logFile = File(a["log"] ?: "btdongle-harness.log")
    val fileOut = PrintWriter(logFile.outputStream().bufferedWriter(), true)
    val fmt = SimpleDateFormat("HH:mm:ss.SSS")
    var backendRef: HarnessBackend? = null
    val log = object : BtLog {
        @Synchronized override fun log(message: String) {
            val line = "${fmt.format(Date())} $message"
            println(line); fileOut.println(line)
            backendRef?.add(line)
        }
    }
    val wifi = AaWifiInfo(
        a["ip"] ?: "192.168.49.1", (a["wifi-port"] ?: "5288").toInt(),
        a["ssid"] ?: "DIRECT-xx-FiorinoTest", a["key"] ?: "testpass1234", a["bssid"] ?: "02:00:00:00:00:01"
    )
    log.log("HARNESS: options hfpRecord=${a["no-hfp-record"] == null} wake=${a["wake"] ?: "hfp"} cod=${a["cod"] ?: "default"}; the ACL is never dropped by the harness on idle")
    log.log("HARNESS: log file ${logFile.absolutePath}; dummy Wi-Fi ssid=${wifi.ssid} ip=${wifi.ip}:${wifi.port}")
    val transport = TcpHciTransport(a["host"] ?: "127.0.0.1", (a["port"] ?: "8777").toInt())
    val store = FileLinkKeyStore(File(a["keys"] ?: "btdongle-keys.properties"))
    val ready = CountDownLatch(1)
    lateinit var stack: BtDongleStack
    val stackRef = java.util.concurrent.atomic.AtomicReference<BtDongleStack?>()
    val backend = HarnessBackend { stackRef.get() }
    backendRef = backend
    stack = BtDongleStack(
        transport, store, BtDongleConfig(
            localName = a["name"] ?: "Fiorino Auto",
            connectHfp = a["no-hfp"] == null,
            advertiseHfp = a["no-hfp-record"] == null,
            wakeMode = when (a["wake"]?.lowercase()) { null, "hfp" -> WakeMode.HFP; "acl" -> WakeMode.ACL_ONLY; "hfp-until-aa" -> WakeMode.HFP_UNTIL_AA; "none" -> WakeMode.NONE; else -> { println("unknown --wake ${a["wake"]}"); return } },
            dropHfpAt = when (a["drop-hfp-at"]?.lowercase()) { null, "aa" -> DropHfpAt.AA_CHANNEL; "wifistart" -> DropHfpAt.WIFI_START; else -> { println("unknown --drop-hfp-at ${a["drop-hfp-at"]}"); return } },
            classOfDeviceOverride = a["cod"]?.toInt(16),
        ), log,
        object : BtDongleListener {
            override fun onState(state: BtDongleState, detail: String) {
                if (state == BtDongleState.READY) ready.countDown()
                if (state == BtDongleState.FAILED) { log.log("HARNESS: FAILED, exiting"); Runtime.getRuntime().halt(2) }
            }
            override fun onSerialChannel(ch: BtChannel, peer: String) {
                log.log("HARNESS: $peer opened the serial debug console")
                DebugConsole.attach(ch, backend)
            }
            override fun onAaChannel(ch: BtChannel, peer: String) {
                log.log("HARNESS: AA channel from $peer, answering with the dummy Wi-Fi details")
                AaHandshakeServer(ch, wifi, log) {
                    if (a["wake"]?.lowercase() == "hfp-until-aa" && a["drop-hfp-at"]?.lowercase() == "wifistart") stackRef.get()?.releaseHfp("WifiStartResponse received")
                }.start()
            }
        }
    )
    stackRef.set(stack)
    stack.start()
    if (!ready.await(20, java.util.concurrent.TimeUnit.SECONDS)) { log.log("HARNESS: controller did not become ready in 20 s"); Runtime.getRuntime().halt(3) }
    log.log("HARNESS: SELFTEST OK - controller initialised and is discoverable and connectable as '${a["name"] ?: "Fiorino Auto"}' (${stack.localAddress})")
    a["scan"]?.toIntOrNull()?.let { secs ->
        log.log("HARNESS: inquiry for $secs s (other Bluetooth devices in range)")
        stack.inquirySink = { addr, cod, name -> log.log("SCAN: $addr class 0x%06x ${name ?: ""}".format(cod)) }
        stack.inquiry(secs)
        Thread.sleep(secs * 1000L + 2000)
    }
    a["dial"]?.let { log.log("HARNESS: dialling $it"); stack.wakePhone(it) }
    val dur = a["duration"]?.toLongOrNull()
    Runtime.getRuntime().addShutdownHook(Thread { log.log("HARNESS: shutting down"); fileOut.flush() })
    if (dur != null) { Thread.sleep(dur * 1000); stack.stop(); Thread.sleep(800); return }
    log.log("HARNESS: running. Pair from the phone now (Settings > Bluetooth > '${a["name"] ?: "Fiorino Auto"}'). Ctrl-C to stop.")
    Thread.currentThread().join()
}
