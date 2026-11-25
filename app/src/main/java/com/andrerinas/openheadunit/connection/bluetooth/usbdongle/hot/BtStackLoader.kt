package com.andrerinas.openheadunit.connection.bluetooth.usbdongle.hot

import android.content.Context
import com.andrerinas.openheadunit.btstack.*
import com.andrerinas.openheadunit.btstack.impl.DefaultBtStackFactory
import com.andrerinas.openheadunit.utils.AppLog
import dalvik.system.DexClassLoader
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

/** Class loader whose parent is the app: API classes and everything outside btstack come from the app, the rest from the hot dex first. */
class ChildFirstDexClassLoader(dexPath: String, optimizedDir: String, parent: ClassLoader) :
    DexClassLoader(dexPath, optimizedDir, null, parent) {
    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        if (BtStackPolicy.isShared(name)) return super.loadClass(name, resolve)
        synchronized(this) {
            findLoadedClass(name)?.let { return it }
            val c = try { findClass(name) } catch (_: ClassNotFoundException) { return super.loadClass(name, resolve) }
            if (resolve) resolveClass(c)
            return c
        }
    }
}

/**
 * Picks the btstack implementation each time the dongle stack (re)starts: the hot archive in
 * filesDir/hot/btstack.jar when it is valid for this app's API version, else the one built into the APK.
 * Every hot load copies the archive to a fresh file and uses a fresh optimized-dex directory and class
 * loader, because Android caches classes per loader and per dex path.
 */
object BtStackLoader {
    class Info(val source: String, val build: String, val sha256: String?, val bytes: Long, val loadedAtMs: Long)

    private const val BUILT_IN_BUILD = "built-in"
    @Volatile private var active = Info("built-in", BUILT_IN_BUILD, null, 0, 0)
    @Volatile private var lastNote: String? = null

    fun hotDir(context: Context) = File(context.filesDir, "hot")
    fun hotFile(context: Context) = File(hotDir(context), "btstack.jar")

    /** Validates an archive on disk; null when it can be used, else the reason. */
    fun check(file: File): String? = try {
        ZipFile(file).use { z ->
            val manifest = z.getEntry(BtStackPolicy.MANIFEST_ENTRY)?.let { z.getInputStream(it).use { s -> s.readBytes().toString(Charsets.UTF_8) } }
            BtStackPolicy.reject(manifest, z.getEntry(BtStackPolicy.DEX_ENTRY) != null)
        }
    } catch (e: Exception) { "not a readable archive: ${e.message}" }

    private fun manifestOf(file: File): HotManifest? = try {
        ZipFile(file).use { z -> BtStackPolicy.parseManifest(z.getEntry(BtStackPolicy.MANIFEST_ENTRY)?.let { z.getInputStream(it).use { s -> s.readBytes().toString(Charsets.UTF_8) } }) }
    } catch (_: Exception) { null }

    fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { i -> val b = ByteArray(64 * 1024); while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** Creates the stack from the hot archive when usable, otherwise (or when it fails to load) from the built-in code. */
    fun create(context: Context, transport: HciTransport, store: LinkKeyStore, config: BtDongleConfig, log: BtLog, listener: BtDongleListener): BtStack {
        val hot = hotFile(context)
        if (hot.isFile) {
            val reason = check(hot)
            if (reason == null) {
                try {
                    val (factory, info) = loadHot(context, hot)
                    val stack = factory.create(transport, store, config, log, listener)
                    active = info; lastNote = null
                    AppLog.i("UsbBT: btstack = HOT build ${info.build} (${info.bytes} B, sha256 ${info.sha256?.take(12)})")
                    return stack
                } catch (t: Throwable) {
                    lastNote = "hot load failed: ${t.javaClass.simpleName}: ${t.message}"
                    AppLog.e("UsbBT: $lastNote; falling back to the built-in btstack")
                }
            } else {
                lastNote = "hot archive ignored: $reason"
                AppLog.w("UsbBT: $lastNote")
            }
        }
        active = Info("built-in", BUILT_IN_BUILD, null, 0, System.currentTimeMillis())
        AppLog.i("UsbBT: btstack = built-in (API ${BtStackApi.VERSION})")
        return DefaultBtStackFactory().create(transport, store, config, log, listener)
    }

    private fun loadHot(context: Context, hot: File): Pair<BtStackFactory, Info> {
        val manifest = manifestOf(hot)!!
        val stamp = System.currentTimeMillis()
        val runDir = File(hotDir(context), "run").apply { mkdirs() }
        val optRoot = File(context.codeCacheDir, "hot-opt")
        runDir.listFiles()?.forEach { it.delete() }
        optRoot.listFiles()?.forEach { it.deleteRecursively() }
        val copy = File(runDir, "btstack-$stamp.jar")
        hot.copyTo(copy, overwrite = true)
        copy.setReadOnly() // Android 14+ refuses writable dex files
        val opt = File(optRoot, "$stamp").apply { mkdirs() }
        val loader = ChildFirstDexClassLoader(copy.path, opt.path, BtStackLoader::class.java.classLoader!!)
        val factory = Class.forName(BtStackApi.FACTORY_CLASS, true, loader).getDeclaredConstructor().newInstance() as BtStackFactory
        if (factory.javaClass.classLoader !== loader) throw IllegalStateException("factory came from ${factory.javaClass.classLoader}, not the hot loader")
        return factory to Info("hot", manifest.build, sha256(hot), hot.length(), stamp)
    }

    /** Installs [tmp] (already received) as the hot archive, atomically. Returns null on success, else the reason. */
    fun install(context: Context, tmp: File): String? {
        check(tmp)?.let { return it }
        hotDir(context).mkdirs()
        if (!tmp.renameTo(hotFile(context))) return "rename failed"
        return null
    }

    fun clear(context: Context): Boolean {
        val had = hotFile(context).exists()
        hotFile(context).delete()
        File(hotDir(context), "run").deleteRecursively()
        lastNote = null
        return had
    }

    fun status(context: Context): Map<String, Any?> {
        val f = hotFile(context)
        val a = active
        return linkedMapOf(
            "apiVersion" to BtStackApi.VERSION,
            "active" to a.source, "activeBuild" to a.build, "activeSha256" to a.sha256, "activeSinceMs" to a.loadedAtMs,
            "hotPresent" to f.isFile, "hotBytes" to if (f.isFile) f.length() else 0L,
            "hotBuild" to if (f.isFile) manifestOf(f)?.build else null,
            "hotRejected" to if (f.isFile) check(f) else null,
            "note" to lastNote,
        )
    }
}
