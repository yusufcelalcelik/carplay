package com.andrerinas.openheadunit.connection.bluetooth.usbdongle

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.IntentCompat
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.btstack.*
import com.andrerinas.openheadunit.connection.bluetooth.usbdongle.hot.BtStackLoader
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Owns the USB Bluetooth dongle: finds it, asks for permission, runs the [BtDongleStack] on it and
 * tells the Native AA handshake manager when the phone opens the Android Auto channel.
 *
 * Only ever touches devices [UsbBtDongleIdentity] accepts, so the phone's own wired Android Auto
 * connection never goes through here.
 */
object UsbBtDongleManager {

    private const val ACTION_PERMISSION = "com.yusufcelik.fiorinoheadunit.USB_BT_DONGLE_PERMISSION"

    enum class Status { ABSENT, DISABLED, PERMISSION, STARTING, READY, PAIRING, PHONE, AA, FAILED }

    private val lock = Any()
    private var app: Context? = null
    private var stack: BtStack? = null
    private var activeDevice: UsbDevice? = null
    private var receiverRegistered = false
    @Volatile var status: Status = Status.ABSENT
        private set
    @Volatile private var detail: String = ""
    private var phoneName: String? = null
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    @Volatile private var aaSink: ((BtChannel, String, String?) -> Unit)? = null
    @Volatile private var stackStartedAt = 0L

    private val log = object : BtLog {
        override fun log(message: String) { AppLog.i("UsbBT: $message") }
    }

    fun addStatusListener(l: () -> Unit) { listeners.add(l) }
    fun removeStatusListener(l: () -> Unit) { listeners.remove(l) }

    private fun setStatus(s: Status, d: String = "") {
        if (status == s && detail == d) return
        status = s; detail = d
        listeners.forEach { try { it() } catch (_: Exception) {} }
    }

    /** One-line Turkish status for the settings page. */
    fun statusLine(context: Context): String = when (status) {
        Status.ABSENT -> context.getString(R.string.usb_bt_status_absent)
        Status.DISABLED -> context.getString(R.string.usb_bt_status_disabled)
        Status.PERMISSION -> context.getString(R.string.usb_bt_status_permission)
        Status.STARTING -> context.getString(R.string.usb_bt_status_starting)
        Status.READY -> context.getString(R.string.usb_bt_status_ready)
        Status.PAIRING -> context.getString(R.string.usb_bt_status_pairing)
        Status.PHONE -> phoneName?.let { context.getString(R.string.usb_bt_status_phone_named, it) } ?: context.getString(R.string.usb_bt_status_phone)
        Status.AA -> context.getString(R.string.usb_bt_status_aa)
        Status.FAILED -> context.getString(R.string.usb_bt_status_failed, detail)
    }

    private fun usb(context: Context) = context.getSystemService(Context.USB_SERVICE) as? UsbManager

    fun findDongle(context: Context): UsbDevice? {
        val m = usb(context) ?: return null
        return m.deviceList.values.firstOrNull { isDongle(it) }
    }

    fun isDongle(d: UsbDevice): Boolean {
        val ifs = (0 until d.interfaceCount).map { d.getInterface(it) }
            .map { UsbBtDongleIdentity.Interface(it.interfaceClass, it.interfaceSubclass, it.interfaceProtocol) }
        return UsbBtDongleIdentity.isBluetoothController(d.vendorId, d.productId, d.deviceClass, ifs)
    }

    /** Whether the handshake should run over the dongle: the setting is on and a dongle is plugged in. */
    /** True once a dongle has ever been used on this unit: its own Bluetooth is then not worth trying. */
    fun everSeen(context: Context): Boolean =
        context.getSharedPreferences("usb_bt_dongle", Context.MODE_PRIVATE).getBoolean("ever_seen", false)

    private fun markSeen(context: Context) {
        val p = context.getSharedPreferences("usb_bt_dongle", Context.MODE_PRIVATE)
        if (!p.getBoolean("ever_seen", false)) p.edit().putBoolean("ever_seen", true).apply()
    }

    fun carries(context: Context): Boolean {
        val settings = Settings(context)
        if (!settings.usbBluetoothDongleEnabled) {
            if (stack != null) stop("dongle setting turned off")
            if (status != Status.DISABLED && findDongle(context) != null) setStatus(Status.DISABLED)
            return false
        }
        val dongle = findDongle(context)
        if (dongle == null) { if (stack == null) setStatus(Status.ABSENT); return false }
        markSeen(context)
        ensureStarted(context)
        return true
    }

    fun present(context: Context): Boolean = findDongle(context) != null

    /** Register where AA channels go. Passing null unregisters. */
    fun setAaSink(sink: ((BtChannel, String, String?) -> Unit)?) {
        aaSink = sink
        if (sink != null) {
            val p = synchronized(parkLock) { parked.also { parked = null } }
            if (p != null && !p.channel.closed && System.currentTimeMillis() - p.at < PARK_MS) {
                AppLog.i("UsbBT: handing the parked Android Auto channel from ${p.peer} to the handshake")
                sink(p.channel, p.peer, p.name)
            } else p?.channel?.close()
        }
    }

    /** Removes [sink] only if it is still the registered one: a closing carrier must not unarm its successor. */
    fun clearAaSink(sink: (BtChannel, String, String?) -> Unit) {
        synchronized(parkLock) { if (aaSink === sink) aaSink = null }
    }

    /** When the phone last opened the Android Auto channel (SystemClock.elapsedRealtime), or null. */
    @Volatile var aaChannelOpenedAt: Long? = null
        private set

    private class Parked(val channel: BtChannel, val peer: String, val name: String?, val at: Long)
    private val parkLock = Any()
    private var parked: Parked? = null
    private const val PARK_MS = 30_000L
    /** Asked to bring the wireless Android Auto path up when the phone opens the channel and nothing is armed. */
    @Volatile var aaDemand: ((String) -> Unit)? = null
    @Volatile private var lastPermissionRequestAt = 0L
    @Volatile private var wakeWaitingForStack = false

    /**
     * Dials the phone. The stack spaces automatic wakes out (10 s doubling to 5 min while the phone is away);
     * [force] (the user's WiFi button) names the phone, which dials at once and restarts that schedule.
     */
    fun wake(force: Boolean = false) {
        val s = stack
        if (s == null) {
            wakeWaitingForStack = true
            AppLog.i("UsbBT: wake deferred, the dongle stack is not running yet (status $status)")
            return
        }
        s.wakePhone(if (force) s.phoneAddress else null)
    }

    /** Called when the UI resumes or the dongle is re-attached: re-asks for USB permission, rate-limited. */
    fun onAppResumed(context: Context) {
        if (stack != null || !Settings(context).usbBluetoothDongleEnabled) return
        if (findDongle(context) == null) return
        ensureStarted(context)
    }

    private var watchdogStarted = false
    private var restartFailures = 0

    /** Every 4 s: start the dongle when it is present but not running (replug, failure); drop it when gone. */
    private fun startWatchdog(a: Context) {
        if (watchdogStarted) return
        watchdogStarted = true
        val h = android.os.Handler(android.os.Looper.getMainLooper())
        h.post(object : Runnable {
            override fun run() {
                try {
                    if (Settings(a).usbBluetoothDongleEnabled) {
                        val present = findDongle(a)
                        val running = synchronized(lock) { stack }
                        val active = synchronized(lock) { activeDevice }
                        if (running != null && active != null && present?.deviceName != active.deviceName) {
                            stop("dongle no longer on the bus")
                        } else if (running == null && present != null && status != Status.PERMISSION) {
                            if (restartFailures < 20) {
                                AppLog.i("UsbBT: watchdog: dongle present but not running (status=$status), starting it")
                                if (status == Status.FAILED) restartFailures++
                                ensureStarted(a)
                            }
                        }
                        if (status == Status.READY || status == Status.PHONE || status == Status.AA) restartFailures = 0
                    }
                } catch (e: Exception) { AppLog.w("UsbBT: watchdog error ${e.message}") }
                h.postDelayed(this, 4000)
            }
        })
    }

    fun ensureStarted(context: Context) {
        synchronized(lock) {
            val a = context.applicationContext
            app = a
            registerReceiver(a)
            startWatchdog(a)
            if (yielded) { AppLog.i("UsbBT: not starting, yielded to ${yieldReason}"); return }
            if (stack != null) return
            val device = findDongle(a) ?: run { setStatus(Status.ABSENT); return }
            val m = usb(a) ?: return
            if (!m.hasPermission(device)) {
                setStatus(Status.PERMISSION)
                val now = System.currentTimeMillis()
                if (now - lastPermissionRequestAt < 20_000L) { AppLog.i("UsbBT: no USB permission yet; a request was made ${(now - lastPermissionRequestAt) / 1000}s ago, not asking again"); return }
                lastPermissionRequestAt = now
                AppLog.i("UsbBT: asking for permission to use ${device.deviceName} (%04x:%04x)".format(device.vendorId, device.productId))
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_UPDATE_CURRENT
                m.requestPermission(device, PendingIntent.getBroadcast(a, 7, Intent(ACTION_PERMISSION).setPackage(a.packageName), flags))
                return
            }
            open(a, m, device)
        }
    }

    private fun open(a: Context, m: UsbManager, device: UsbDevice) {
        setStatus(Status.STARTING)
        val conn = m.openDevice(device) ?: run { setStatus(Status.FAILED, a.getString(R.string.usb_bt_open_failed)); AppLog.e("UsbBT: openDevice failed"); return }
        val transport = UsbHciTransport(device, conn, a)
        val err = transport.open()
        if (err != null) {
            AppLog.e("UsbBT: $err")
            conn.close()
            setStatus(Status.FAILED, err)
            return
        }
        activeDevice = device
        val store = PrefsLinkKeyStore(a)
        lateinit var s: BtStack
        s = BtStackLoader.create(a, transport, store, BtDongleConfig(
            localName = bluetoothName(a),
            // Calls on the unit's own CAR-KIT module: Gearhead needs a hands-free link to start wireless AA, so it is
            // offered only until the AA channel opens, then closed again (never any call audio here).
            wakeMode = if (Settings(a).usbDongleCallsOnCarKit) WakeMode.HFP_UNTIL_AA else WakeMode.HFP,
            dropHfpAt = DropHfpAt.AA_CHANNEL,
        ), log, object : BtDongleListener {
            override fun onState(state: BtDongleState, detail: String) {
                phoneName = store.lastPeer()?.let { s.peerName(it) }
                when (state) {
                    BtDongleState.STARTING -> setStatus(Status.STARTING)
                    BtDongleState.READY -> { setStatus(Status.READY); if (wakeWaitingForStack) { wakeWaitingForStack = false } }
                    BtDongleState.PAIRING -> setStatus(Status.PAIRING)
                    BtDongleState.PHONE_CONNECTED -> setStatus(Status.PHONE)
                    BtDongleState.AA_CONNECTED -> setStatus(Status.AA)
                    BtDongleState.FAILED -> {
                        setStatus(Status.FAILED, detail)
                        synchronized(lock) { if (stack === s) { stack = null; activeDevice = null } }
                        // Close the dead stack's USB handle so the next start does not fight it for the endpoints.
                        try { s.stop() } catch (_: Exception) {}
                        AppLog.w("UsbBT: stack failed ($detail); closed it, the watchdog restarts the dongle")
                    }
                    BtDongleState.STOPPED -> {}
                }
            }
            override fun onSerialChannel(ch: BtChannel, peer: String) {
                // Only a paired device can open this channel; Bluetooth pairing is the access control.
                AppLog.i("UsbBT: $peer (${s.peerName(peer) ?: "unnamed"}) opened the serial debug console")
                val backend = AppDebugConsoleBackend(a)
                val session = DebugConsole.attach(ch, backend)
                val prev = ch.onClose
                ch.onClose = { prev?.invoke(); session.close(); backend.release(); AppLog.i("UsbBT: serial debug console closed") }
            }
            override fun onAaChannel(ch: BtChannel, peer: String) {
                aaChannelOpenedAt = android.os.SystemClock.elapsedRealtime()
                val sink = aaSink
                if (sink == null) {
                    // Nothing armed (Cancel pressed, mode stopped, restart): keep the channel and bring the path up.
                    val old = synchronized(parkLock) { val o = parked; parked = Parked(ch, peer, s.peerName(peer), System.currentTimeMillis()); o }
                    old?.channel?.close()
                    AppLog.w("UsbBT: phone opened the Android Auto channel while nothing was armed; parking it and bringing the wireless path up")
                    val demand = aaDemand
                    if (demand == null) AppLog.w("UsbBT: no bring-up hook registered (service not running?)") else demand("phone opened the Android Auto channel")
                    Thread { Thread.sleep(PARK_MS); val p = synchronized(parkLock) { if (parked?.channel === ch) parked.also { parked = null } else null }; if (p != null) { AppLog.w("UsbBT: parked Android Auto channel expired unserved; closing"); ch.close() } }.start()
                    return
                }
                sink(ch, peer, s.peerName(peer))
            }
        })
        stack = s
        stackStartedAt = System.currentTimeMillis()
        s.start()
    }

    /**
     * Stops the running stack and starts it again (new code from [BtStackLoader] is picked up on the way).
     * The pause lets the old stack close its USB handle before the new one opens the dongle.
     * @return whether a stack was running.
     */
    fun restartAsync(context: Context, reason: String): Boolean {
        val a = context.applicationContext
        val running = synchronized(lock) { stack != null }
        if (running) stop(reason)
        Thread({
            try {
                Thread.sleep(900)
                if (Settings(a).usbBluetoothDongleEnabled) ensureStarted(a)
            } catch (e: Exception) { AppLog.w("UsbBT: restart after $reason failed: ${e.message}") }
        }, "UsbBT-restart").apply { isDaemon = true }.start()
        return running
    }

    private fun bluetoothName(a: Context): String = "Fiorino Auto"

    @Volatile private var yielded = false
    @Volatile private var yieldReason = ""

    /** Stops the dongle stack and keeps the watchdog from reopening it until [resumeAfterYield] (wired CarPlay owns the receiver). */
    fun yieldTo(reason: String) {
        yielded = true
        yieldReason = reason
        AppLog.i("UsbBT: yielding to $reason")
        stop("yield to $reason")
    }

    fun resumeAfterYield(context: Context) {
        if (!yielded) return
        yielded = false
        AppLog.i("UsbBT: yield to $yieldReason ended")
        if (Settings(context).usbBluetoothDongleEnabled) ensureStarted(context)
    }

    fun stop(reason: String) {
        synchronized(lock) {
            val s = stack ?: run { activeDevice = null; return }
            AppLog.i("UsbBT: stopping ($reason)")
            stack = null
            activeDevice = null
            s.stop()
            setStatus(Status.ABSENT)
        }
    }

    private fun registerReceiver(a: Context) {
        if (receiverRegistered) return
        receiverRegistered = true
        val f = IntentFilter().apply {
            addAction(ACTION_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        }
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val dev = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                when (intent.action) {
                    ACTION_PERMISSION -> {
                        val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                        AppLog.i("UsbBT: permission ${if (granted) "granted" else "denied"}")
                        if (granted) ensureStarted(context) else { AppLog.w("UsbBT: USB permission denied; will ask again when the app resumes or the dongle is re-attached"); setStatus(Status.FAILED, context.getString(R.string.usb_bt_permission_denied)) }
                    }
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                        if (dev != null && dev.deviceName == activeDevice?.deviceName) stop("dongle unplugged")
                    }
                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                        if (dev != null && isDongle(dev)) {
                            AppLog.i("UsbBT: dongle attached (%04x:%04x)".format(dev.vendorId, dev.productId))
                            lastPermissionRequestAt = 0L
                            if (Settings(context).usbBluetoothDongleEnabled) ensureStarted(context)
                        }
                    }
                }
            }
        }
        if (Build.VERSION.SDK_INT >= 33) a.registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED) else a.registerReceiver(r, f)
    }
}

/** Link keys in a private preference file: `ADDR` -> `hexkey:type`. */
class PrefsLinkKeyStore(context: Context) : LinkKeyStore {
    private val prefs = context.getSharedPreferences("usb_bt_dongle", Context.MODE_PRIVATE)
    override fun get(addr: String): ByteArray? = prefs.getString("key.$addr", null)?.substringBefore(':')?.let { Bytes.fromHex(it) }
    override fun put(addr: String, key: ByteArray, keyType: Int) {
        prefs.edit().putString("key.$addr", Bytes.hex(key) + ":" + keyType).apply()
    }
    override fun setLastPeer(addr: String) { prefs.edit().putString("aa_peer", addr).apply() }
    // New key: the old "last" could hold a non-phone (a Mac) that older builds remembered.
    override fun lastPeer(): String? = prefs.getString("aa_peer", null)
}
