package com.yusufcelik.carplaylab

import android.Manifest
import android.app.*
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothAdapter
import android.content.*
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.*
import android.util.Base64
import android.util.Log
import com.shilapi.xcertplay.airplay.*
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import com.shilapi.xcertplay.orchestration.*
import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import java.io.File

/** Owns the radio/media session independently from the foreground Activity's surface. */
class CarPlaySessionService : Service() {
    interface Observer { fun update(message: String, controller: CarPlayController?, sink: AndroidMediaSink?, videoActive: Boolean) }
    private val handler = Handler(Looper.getMainLooper())
    private var controller: CarPlayController? = null
    private var sink: AndroidMediaSink? = null
    private var active = false
    private var connecting = false
    private var stopped = false
    /** True for a session started by an iPhone on USB; the engine runs WIRED and there is no Bluetooth peer. */
    private var wired = false
    /** Bumped for each engine instance; callbacks from a retired one are dropped. */
    private var generation = 0
    /** Wired drops since the last rendered frame; see [CarPlayWiredPolicy.recovery]. */
    private var wiredFailures = 0
    private var wiredRecoveryPending = false
    private val wiredCheck = Runnable { checkWiredRecovery() }
    private val wiredStop = Runnable { if (!stopped) stopSelf() }
    private var retries = 0
    private var attemptStartedMs = 0L
    private var message = "CarPlay hazırlanıyor…"
    private val preferences by lazy { getSharedPreferences("carplay-lab", MODE_PRIVATE) }
    private val retry = Runnable { if (canRetry()) beginAttempt() }
    private val wakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (canRetry()) { handler.removeCallbacks(retry); beginAttempt() }
        }
    }
    private fun canRetry() = !stopped && !wired && CarPlayReconnectPolicy.shouldRetry(
        preferences.getBoolean("auto-connect", true), selected(this), preferences.getBoolean("paused", false), active, connecting)
    override fun onCreate() {
        super.onCreate(); instance = this
        runCatching { runningListener?.invoke(true) }
        val filter = IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_USER_PRESENT) }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(wakeReceiver, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(wakeReceiver, filter)
    }
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            preferences.edit().putBoolean("paused", true).apply()
            stopSelf(); return START_NOT_STICKY
        }
        if (!selected(this)) { stopSelf(); return START_NOT_STICKY }
        try { promote(intent?.getBooleanExtra("user-visible", false) == true) }
        catch (_: Exception) { publish("Arka plan bağlantısı izni alınamadı. CarPlay ekranını aç."); stopSelf(); return START_NOT_STICKY }
        if (intent?.action == CONNECT_WIRED) {
            if (controller != null && !wired) {
                CarPlayLog.w("wired: kablosuz oturum açık; kablolu başlatma reddedildi")
                return START_STICKY
            }
            wired = true
            if (!active && !connecting) beginAttempt()
            return START_NOT_STICKY
        }
        if (intent?.action == CONNECT) preferences.edit().putBoolean("paused", false).apply()
        if (intent?.action == CONNECT || canRetry()) {
            if (!active && !connecting) beginAttempt()
        }
        return START_STICKY
    }
    private fun promote(userVisible: Boolean) {
        val notifications = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) notifications.createNotificationChannel(
            NotificationChannel("carplay-session", "CarPlay bağlantısı", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, CarPlayReceiverActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, CarPlaySessionService::class.java).setAction(STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, "carplay-session") else Notification.Builder(this)
        val notification = builder.setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Fiorino • CarPlay").setContentText("Kayıtlı iPhone bağlantısı açık")
            .setContentIntent(open).setOngoing(true).addAction(android.R.drawable.ic_media_pause, "Durdur", stop).build()
        if (Build.VERSION.SDK_INT >= 29) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            // Modern Android requires a visible user action for microphone foreground permission.
            if (userVisible && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            startForeground(812, notification, types)
        } else startForeground(812, notification)
    }
    private fun beginAttempt() {
        if (active || connecting || stopped) return
        handler.removeCallbacks(retry)
        if (retiring?.isAlive == true) {
            handler.postDelayed({ if (!stopped) beginAttempt() }, 150)
            return
        }
        connecting = true
        attemptStartedMs = SystemClock.elapsedRealtime()
        try {
            if (controller != null) { controller!!.reconnectIphone(); return }
            val peer = if (wired) null else preferences.getString("iphone", null) ?: error("No selected iPhone")
            val mac = preferences.getString("host-bt-mac", null) ?: if (wired) WIRED_PLACEHOLDER_BT_MAC else error("No receiver address")
            if (wired) { CarPlayLog.i("wired: MFi yerel kimlik hazırlanıyor"); installLocalIdentity() }
            LocalMfiAuthenticationClient.load(File(noBackupFilesDir, LocalMfiAuthenticationClient.DIRECTORY))
            if (wired) CarPlayLog.i("wired: MFi yerel kimlik yüklendi")
            val identity = loadIdentity()
            val size = currentDisplayProfile()
            val media = AndroidMediaSink(surface = null, videoWidth = size.width, videoHeight = size.height,
                context = applicationContext, mainVideoFrameRate = 30, audioFocusEnabled = true, videoPacingDelayMillis = 0)
            sink = media
            val pairings = PairingStore { id, key -> preferences.edit().putString("pair.$id", Base64.encodeToString(key, Base64.NO_WRAP)).apply() }
            preferences.all.filterKeys { it.startsWith("pair.") }.forEach { (key, value) ->
                if (value is String) pairings.save(key.removePrefix("pair."), Base64.decode(value, Base64.NO_WRAP))
            }
            val id = identity.publicKey.take(6).joinToString(":") { "%02X".format(it.toInt() and 255) }
            val gen = ++generation
            fun post(block: () -> Unit) = postFor(gen, block)
            val config = CarPlayRuntimeConfig(mfiTarget = MfiTarget.LOCAL,
                identification = Iap2IdentificationConfig("Fiorino Auto", "Fiorino", "Fiorino", identity.pairingId, "1.4.1", "1", 0, language = "tr"),
                label = "Fiorino Auto", hostName = "fiorino-carplay",
                transport = if (wired) CarPlayTransport.WIRED else CarPlayTransport.WIRELESS,
                wirelessBluetoothDeviceAddress = peer, wifiP2pPreferredChannel = 6)
            controller = CarPlayController(applicationContext, config,
                AirPlayConfig("Fiorino Auto", id, mac, "220.68",
                    AirPlayDisplayConfig(size.width, size.height, widthPhysicalMm = 250, heightPhysicalMm = size.physicalHeightMm, fps = 30, mainDisplayCornerMasks = true),
                    manufacturer = "Fiorino", model = "Fiorino", oemLabel = "Fiorino Auto", microphone = true),
                identity, pairings, object : AirPlaySessionListener {
                    override val wantsTrace = false
                    override fun onDebugLog(message: String) { if (wired) CarPlayLog.i("wired engine: $message") }
                    override fun onSessionActive(session: AirPlaySession) { post { active = true; connecting = false; retries = 0; publish("CarPlay kontrol oturumu kuruldu.")
                        Log.i("FiorinoCarPlay", "controlReadyMs=${SystemClock.elapsedRealtime() - attemptStartedMs}")
                        if (observers.isEmpty() && Build.VERSION.SDK_INT < 29) runCatching {
                            startActivity(Intent(this@CarPlaySessionService, CarPlayReceiverActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        } } }
                    override fun onVideoFrameRendered(session: AirPlaySession) { post { if (wired && !videoActive) { wiredFailures = 0; CarPlayLog.i("wired: ilk video karesi çizildi") }; videoActive = true; active = true; connecting = false; retries = 0; publish("CarPlay görüntü akışı başladı."); Log.i("FiorinoCarPlay", "firstFrameMs=${SystemClock.elapsedRealtime() - attemptStartedMs}") } }
                    override fun onSessionEnded(session: AirPlaySession) { post { if (connecting) return@post; active = false; videoActive = false; connecting = false; if (wired) wiredLost("iPhone bağlantısı kesildi.") else scheduleRetry("iPhone bağlantısı kesildi.") } }
                    override fun onTransportError(message: String) { post { active = false; connecting = false; if (wired) wiredLost("CarPlay USB hatası: $message") else scheduleRetry("CarPlay bağlantısı kesildi.") } }
                }, CarPlayMediaEngine(media, microphoneEnabled = true), reportStatus = { status -> post {
                    if (wired) CarPlayWiredPolicy.describe(status)?.let {
                        if (status is CarPlayStatus.Failed) CarPlayLog.e(it) else CarPlayLog.i(it)
                    }
                    when (status) {
                        is CarPlayStatus.Failed -> { active = false; videoActive = false; connecting = false
                            if (wired) wiredLost("CarPlay bağlantısı kurulamadı: ${status.message}") else scheduleRetry("CarPlay bağlantısı kurulamadı.") }
                        // Wired only: the iAP2 control loop is gone, so the session behind it is too.
                        CarPlayStatus.ControlEnded -> if (wired) { active = false; videoActive = false; connecting = false; wiredLost("CarPlay kontrol oturumu sona erdi.") }
                        CarPlayStatus.MfiReady -> publish("Yerel imzalama hazır; iPhone yanıtı bekleniyor.")
                        CarPlayStatus.StartingHotspot -> publish("CarPlay Wi-Fi ağı hazırlanıyor…")
                        is CarPlayStatus.HotspotReady -> publish("Wi-Fi hazır: ${status.band}, kanal ${status.channel}")
                        CarPlayStatus.ConnectingBluetooth -> publish("Kayıtlı iPhone’a bağlanılıyor…")
                        else -> Unit
                    }
                } })
            controller!!.start()
            publish(if (wired) "USB’deki iPhone aranıyor…" else "Kayıtlı iPhone’a otomatik bağlanılıyor…")
        } catch (e: Exception) {
            connecting = false
            if (wired) CarPlayLog.e("wired: kurulum başarısız (${e.javaClass.simpleName}: ${e.message}); yerel kimlik veya izinleri kontrol et")
            publish("CarPlay kurulumu eksik. Alıcı adresini, izinleri ve yerel kimliği kontrol et.")
            // Provisioning errors need setup, not a permanent polling loop.
            stopSelf()
        }
    }
    /**
     * A wired link dropped. The engine instance is retired (a failed wired bring-up leaves no state worth reusing) and,
     * after a short wait, the bus decides: iPhone still there means a new engine on the same cable, gone means unplugged.
     * The engine reports one drop several ways (transport error, session end, Failed); only the first counts.
     */
    private fun wiredLost(reason: String) {
        if (stopped || wiredRecoveryPending) return
        wiredRecoveryPending = true
        active = false; videoActive = false; connecting = false
        wiredFailures++
        retireController()
        val wait = CarPlayWiredPolicy.recoveryDelayMillis(wiredFailures)
        CarPlayLog.w("wired: bağlantı koptu ($reason) kopma=$wiredFailures/${CarPlayWiredPolicy.MAX_RECOVERIES}; ${wait} ms sonra USB kontrol edilecek")
        publish("$reason USB kontrol ediliyor…")
        handler.removeCallbacks(wiredCheck)
        handler.postDelayed(wiredCheck, wait)
    }
    private fun checkWiredRecovery() {
        if (stopped || !wiredRecoveryPending) return
        wiredRecoveryPending = false
        val attached = iphoneOnUsb()
        when (CarPlayWiredPolicy.recovery(attached, wiredFailures)) {
            CarPlayWiredPolicy.Recovery.RETRY -> {
                CarPlayLog.i("wired: iPhone hâlâ takılı; CarPlay yeniden kuruluyor (deneme $wiredFailures/${CarPlayWiredPolicy.MAX_RECOVERIES})")
                publish("iPhone hâlâ takılı; CarPlay yeniden bağlanıyor…")
                beginAttempt()
            }
            CarPlayWiredPolicy.Recovery.GIVE_UP -> endWired(
                if (attached) "CarPlay $wiredFailures kez üst üste koptu; kabloyu çıkarıp yeniden tak." else "iPhone USB'den çıkarıldı.")
        }
    }
    /** An Apple phone on the head unit's bus right now, by the same test the attach handler uses. */
    private fun iphoneOnUsb(): Boolean = runCatching {
        (getSystemService(USB_SERVICE) as android.hardware.usb.UsbManager).deviceList.values.any { d ->
            CarPlayWiredPolicy.isIphone(d.vendorId, d.productId) &&
                CarPlayWiredPolicy.looksLikePhone((0 until d.interfaceCount).map { d.getInterface(it).interfaceClass })
        }
    }.getOrDefault(false)
    /** The iPhone was plugged in (again) while this wired service is still up: connect now instead of waiting or ending. */
    private fun onWiredAttach() {
        if (stopped || !wired) return
        handler.removeCallbacks(wiredStop)
        if (active || connecting) return
        handler.removeCallbacks(wiredCheck)
        wiredRecoveryPending = false
        wiredFailures = 0
        CarPlayLog.i("wired: iPhone takıldı; hemen bağlanılıyor")
        beginAttempt()
    }
    /** A wired session lives as long as the cable: when it ends the service goes, and the next attach starts a new one. */
    private fun endWired(reason: String) {
        CarPlayLog.w("wired: oturum bitti ($reason)")
        publish(reason)
        handler.removeCallbacks(wiredStop)
        handler.postDelayed(wiredStop, 1500)
    }
    /** Hands the current engine and sink to a background teardown; a later [beginAttempt] waits for it to finish. */
    private fun retireController() {
        val old = controller; val oldSink = sink; controller = null; sink = null
        generation++
        val previousRetirement = retiring
        if (old != null || oldSink != null || previousRetirement?.isAlive == true) {
            retiring = Thread {
                previousRetirement?.join()
                try { old?.close() } finally { oldSink?.close() }
            }.also { it.start() }
        }
    }
    private fun installLocalIdentity() {
        val directory = File(noBackupFilesDir, LocalMfiAuthenticationClient.DIRECTORY)
        directory.mkdirs()
        for (name in listOf("identity.pk8", "certificate.p7b")) {
            val target = File(directory, name)
            if (target.exists()) continue
            // A local build input only; absent in builds without FIORINO_CARPLAY_AUTH_ASSETS.
            assets.open("offline-mfi/$name").use { input -> target.writeBytes(input.readBytes().also { require(it.size in 1..16384) }) }
        }
    }
    private fun scheduleRetry(reason: String) {
        handler.removeCallbacks(retry)
        if (!canRetry()) { publish(reason); return }
        val wait = CarPlayReconnectPolicy.retryDelay(retries++)
        publish("$reason ${wait / 1000} saniye sonra tekrar denenecek.")
        handler.postDelayed(retry, wait)
    }
    private fun post(block: () -> Unit) { handler.post { if (!stopped) block() } }
    private fun postFor(gen: Int, block: () -> Unit) { handler.post { if (!stopped && gen == generation) block() } }
    private fun publish(text: String) { message = text; if (wired) CarPlayLog.i("wired: $text") else Log.i("FiorinoCarPlay", text); observers.toList().forEach { it.update(message, controller, sink, videoActive) } }
    private var videoActive = false
    private var displayProfile: CarPlayDisplayProfile? = null
    private fun currentDisplayProfile(): CarPlayDisplayProfile {
        return displayProfile ?: run {
            val width = preferences.getInt("display-width", 0)
            val height = preferences.getInt("display-height", 0)
            val profile = if (width > 0 && height > 0) CarPlayDisplayProfile.fromBounds(width, height) else {
                val metrics = android.util.DisplayMetrics()
                @Suppress("DEPRECATION")
                (getSystemService(WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay.getRealMetrics(metrics)
                CarPlayDisplayProfile.fromBounds(metrics.widthPixels, metrics.heightPixels)
            }
            displayProfile = profile
            profile
        }
    }
    private fun loadIdentity(): AirPlayIdentity {
        val file = File(noBackupFilesDir, "airplay-identity.bin")
        if (file.exists()) return java.io.DataInputStream(file.inputStream().buffered()).use { d ->
            AirPlayIdentity(ByteArray(32).also(d::readFully), ByteArray(32).also(d::readFully), d.readUTF()) }
        return AirPlayIdentity.generate().also { id ->
            val atomic = android.util.AtomicFile(file); val stream = atomic.startWrite()
            try { val out = java.io.DataOutputStream(stream); out.write(id.privateKey); out.write(id.publicKey); out.writeUTF(id.pairingId); out.flush(); atomic.finishWrite(stream) }
            catch (e: Exception) { atomic.failWrite(stream); throw e }
        }
    }
    override fun onDestroy() {
        stopped = true; handler.removeCallbacksAndMessages(null); unregisterReceiver(wakeReceiver)
        retireController(); active = false; videoActive = false
        publish("CarPlay alıcısı durduruldu."); if (instance === this) instance = null
        if (wired) { restoreProtocol(this); wiredListener?.invoke(false) }
        runCatching { runningListener?.invoke(false) }
        super.onDestroy()
    }
    companion object {
        const val CONNECT = "com.yusufcelik.carplay.CONNECT"
        const val STOP = "com.yusufcelik.carplay.STOP"
        const val CONNECT_WIRED = "com.yusufcelik.carplay.CONNECT_WIRED"
        /** The head unit's own Bluetooth address is irrelevant over USB, but the AirPlay info plist still carries one. */
        private const val WIRED_PLACEHOLDER_BT_MAC = "02:00:00:00:00:01"
        /** Told true when a wired session is requested and false when its service is gone. Set by the host app. */
        @Volatile var wiredListener: ((Boolean) -> Unit)? = null
        /** Told true when the CarPlay service starts and false when it is gone (wired or wireless). Set by the host app. */
        @Volatile var runningListener: ((Boolean) -> Unit)? = null
        fun isWiredRunning() = instance?.wired == true
        /** An iPhone attach the launcher did not start a session for, because a wired one is still up: let it act on it. */
        fun onWiredAttach() { instance?.let { s -> s.handler.post { s.onWiredAttach() } } }
        /**
         * Starts the engine's WIRED path for the iPhone on USB. CarPlay takes ownership of the receiver for the
         * length of the session (so Android Auto does not reclaim it); the earlier choice is put back afterwards.
         */
        fun startWired(context: Context): Boolean {
            val projection = context.getSharedPreferences("projection-phones", MODE_PRIVATE)
            val lab = context.getSharedPreferences(CarPlayWiredPolicy.PREFS, MODE_PRIVATE)
            if (!lab.contains(CarPlayWiredPolicy.KEY_PREVIOUS_PROTOCOL))
                lab.edit().putString(CarPlayWiredPolicy.KEY_PREVIOUS_PROTOCOL, projection.getString("selected-protocol", "")).apply()
            projection.edit().putString("selected-protocol", "CARPLAY").apply()
            wiredListener?.invoke(true)
            val intent = Intent(context, CarPlaySessionService::class.java).setAction(CONNECT_WIRED).putExtra("user-visible", true)
            return try {
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
                true
            } catch (e: Exception) { CarPlayLog.e("wired: hizmet başlatılamadı (${e.message})"); restoreProtocol(context); wiredListener?.invoke(false); false }
        }
        /** Puts back the projection choice a wired session replaced. Safe to call at any time. */
        fun restoreProtocol(context: Context) {
            if (isWiredRunning()) return
            val lab = context.getSharedPreferences(CarPlayWiredPolicy.PREFS, MODE_PRIVATE)
            val previous = lab.getString(CarPlayWiredPolicy.KEY_PREVIOUS_PROTOCOL, null) ?: return
            val projection = context.getSharedPreferences("projection-phones", MODE_PRIVATE)
            if (previous.isEmpty()) projection.edit().remove("selected-protocol").apply()
            else projection.edit().putString("selected-protocol", previous).apply()
            lab.edit().remove(CarPlayWiredPolicy.KEY_PREVIOUS_PROTOCOL).apply()
        }
        private var instance: CarPlaySessionService? = null
        @Volatile private var retiring: Thread? = null
        fun isReleased() = instance == null && retiring?.isAlive != true
        fun isRunning() = instance != null
        fun displayProfile(): CarPlayDisplayProfile? = instance?.displayProfile
        private val observers = linkedSetOf<Observer>()
        fun observe(observer: Observer) { observers.add(observer); instance?.let { observer.update(it.message, it.controller, it.sink, it.videoActive) } }
        fun unobserve(observer: Observer) { observers.remove(observer) }
        fun selected(context: Context) = context.packageName.endsWith(".carplaylab") ||
            context.getSharedPreferences("projection-phones", MODE_PRIVATE).getString("selected-protocol", null) == "CARPLAY"
        fun stop(context: Context) { context.stopService(Intent(context, CarPlaySessionService::class.java)) }
        fun autoStart(context: Context) {
            if (Build.VERSION.SDK_INT < 24 || !selected(context)) return
            if (Build.VERSION.SDK_INT >= 31 && context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return
            val p = context.getSharedPreferences("carplay-lab", MODE_PRIVATE)
            if (!p.getBoolean("auto-connect", false) || p.getBoolean("paused", false) || p.getString("iphone", null) == null) return
            val intent = Intent(context, CarPlaySessionService::class.java)
            try { if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent) }
            catch (_: Exception) { Log.i("FiorinoCarPlay", "Otomatik başlatma Android tarafından ertelendi; CarPlay ekranını aç.") }
        }
    }
}
