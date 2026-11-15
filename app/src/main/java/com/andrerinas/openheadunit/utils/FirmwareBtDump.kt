package com.andrerinas.openheadunit.utils

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.io.SyncFailedException
import java.lang.reflect.Modifier
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CancellationException

/**
 * One-shot firmware Bluetooth dump for units with no adb: writes what the Bluetooth stack of this
 * head unit looks like (class shapes, vendor packages, binder services, properties, directory
 * listings) and copies the world-readable firmware files that implement it, onto a USB drive.
 *
 * Runs on the caller's (background) thread. Every step is individually guarded, so one failing
 * probe never costs the rest. The `DONE` marker is the very last thing written.
 */
object FirmwareBtDump {
    const val LOG_DIR = "FiorinoLogs"
    const val DUMP_PREFIX = "btdump_"
    const val DONE_NAME = "DONE"
    const val REPORT_NAME = "report.txt"

    const val PER_FILE_CAP = 60L * 1024 * 1024
    const val TOTAL_CAP = 250L * 1024 * 1024

    val PACKAGE_KEYWORDS = listOf("microntek", "hct", "goc", "bt", "bluetooth", "mtc", "carkit", "sync")
    val LIB_DIR_TOKENS = listOf("bt", "blue", "goc", "mtc")
    val COPY_NAME_TOKENS = listOf("goc", "bluetooth", "bt_", "mtc")
    private val FRAMEWORK_EXTENSIONS = listOf(".oat", ".odex", ".vdex", ".art")

    val CLASSES_TO_DUMP = listOf(
        "android.bluetooth.BluetoothSocket",
        "android.bluetooth.BluetoothServerSocket",
        "android.bluetooth.BluetoothAdapter",
        "android.bluetooth.BluetoothDevice",
        "android.bluetooth.IBluetooth",
        "android.bluetooth.IBluetooth\$Stub",
        "android.bluetooth.IBluetoothManager",
        "android.bluetooth.IBluetoothSocketManager",
        "android.microntek.mtcser.BTServiceInf",
        "android.microntek.mtcser.BTServiceInf\$Stub",
        "android.microntek.mtcser.BlueToothService"
    )
    private const val VENDOR_PACKAGE = "android.microntek.mtcser"

    /** Bluetooth related property keys seen elsewhere in this app, plus the ones the task names. */
    val PROPERTY_KEYS = listOf(
        "ro.build.fingerprint", "ro.product.customer", "ro.fota.platform", "ro.rk.bt_enable",
        "bt.goc.type", "persist.service.bdroid.bdaddr", "ro.bt.bdaddr_path", "bluetooth.status",
        "ro.hardware",
        // Referenced in this repo (BluetoothHelper, ExternalBtPolicy, HctServiceObserver, NativeAA).
        "vendor.blueware.soc.type", "rw.support.wireless.androidauto", "persist.blinkbt.addr",
        "persist.zj.BTmac", "sys.fyt.bluetooth_type", "persist.zlink.carplay.mac",
        "persist.sys.bt.mac", "persist.sys.btmac", "persist.vendor.bt.mac", "sys.bt.mac",
        "persist.sys.bluetooth.mac", "ro.boot.btmacaddr", "vendor.bt.bdaddr", "sys.bt.bdaddr"
    )

    // ---------------------------------------------------------------- pure logic (unit tested)

    /** Case-insensitive: does the package name contain any of [PACKAGE_KEYWORDS]? */
    fun matchesPackage(name: String): Boolean =
        PACKAGE_KEYWORDS.any { name.contains(it, ignoreCase = true) }

    /** Case-insensitive substring match against any token. */
    fun nameContainsAny(name: String, tokens: List<String>): Boolean =
        tokens.any { name.contains(it, ignoreCase = true) }

    /** /dev entries worth listing: tty*, goc*, bt*. */
    fun matchesDevName(name: String): Boolean =
        listOf("tty", "goc", "bt").any { name.startsWith(it, ignoreCase = true) }

    /** A compiled framework artifact: .oat/.odex/.vdex/.art whose name has "framework" or "services". */
    fun isFrameworkArtifact(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return FRAMEWORK_EXTENSIONS.any { lower.endsWith(it) } &&
            (lower.contains("framework") || lower.contains("services"))
    }

    /**
     * Where the copy of [absolutePath] goes under [filesRoot], mirroring the absolute path.
     * Null when the path is not absolute, is empty, has a NUL, or has a `..` segment (it would
     * escape [filesRoot]).
     */
    fun mirrorDestination(filesRoot: File, absolutePath: String): File? {
        if (!absolutePath.startsWith("/") || absolutePath.indexOf('\u0000') >= 0) return null
        val segments = absolutePath.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.isEmpty() || segments.any { it == ".." }) return null
        var dest = filesRoot
        for (s in segments) dest = File(dest, s)
        return dest
    }

    /** Size accounting for the copies: a per-file cap and a running total cap. */
    class SizeBudget(val perFileCap: Long = PER_FILE_CAP, val totalCap: Long = TOTAL_CAP) {
        var used: Long = 0L
            private set

        /** Null when a file of [size] bytes may be copied, otherwise the reason it may not. */
        fun check(size: Long): String? = when {
            size < 0 -> "unknown size"
            size > perFileCap -> "larger than the per-file cap ($size > $perFileCap bytes)"
            used + size > totalCap -> "total cap reached ($used + $size > $totalCap bytes)"
            else -> null
        }

        fun commit(bytes: Long) {
            used += bytes.coerceAtLeast(0L)
        }
    }

    /**
     * Class shape for the report: modifiers, generic header, superclass, interfaces and every
     * declared constructor, field and method (non-public included) via toGenericString().
     * A member whose types cannot be resolved is reported, not dropped.
     */
    fun formatClassDump(cls: Class<*>): String {
        val sb = StringBuilder()
        sb.append("CLASS ").append(safe { cls.toGenericString() } ?: cls.name).append('\n')
        sb.append("  modifiers: ").append(Modifier.toString(cls.modifiers).ifEmpty { "(none)" }).append('\n')
        sb.append("  superclass: ").append(safe { cls.genericSuperclass?.let(::typeText) } ?: "(none)").append('\n')
        val interfaces = safe { cls.genericInterfaces.map(::typeText) } ?: emptyList()
        sb.append("  interfaces: ").append(if (interfaces.isEmpty()) "(none)" else interfaces.joinToString(", ")).append('\n')
        appendMembers(sb, "CONSTRUCTORS") { cls.declaredConstructors.map { memberText { it.toGenericString() } } }
        appendMembers(sb, "FIELDS") { cls.declaredFields.map { memberText { it.toGenericString() } } }
        appendMembers(sb, "METHODS") { cls.declaredMethods.map { memberText { it.toGenericString() } } }
        return sb.toString()
    }

    /** Type.toString() prefixes plain classes with "class "; Type.getTypeName() needs API 26. */
    private fun typeText(t: java.lang.reflect.Type): String = if (t is Class<*>) t.name else t.toString()

    private fun appendMembers(sb: StringBuilder, title: String, members: () -> List<String>) {
        val list = try {
            members().sorted()
        } catch (t: Throwable) {
            sb.append("  ").append(title).append(": NOT READABLE: ").append(describe(t)).append('\n')
            return
        }
        sb.append("  ").append(title).append(" (").append(list.size).append(")\n")
        for (m in list) sb.append("    ").append(m).append('\n')
    }

    private fun memberText(block: () -> String): String =
        try { block() } catch (t: Throwable) { "<unprintable member: ${describe(t)}>" }

    private inline fun <T> safe(block: () -> T): T? = try { block() } catch (_: Throwable) { null }

    fun describe(t: Throwable): String = "${t.javaClass.name}: ${t.message}"

    // ------------------------------------------------------------------------------- the dump

    private class DumpInterrupted : Exception("dump interrupted")

    private class Report(file: File) : Closeable {
        private val out = FileOutputStream(file)
        private val writer = OutputStreamWriter(out, Charsets.UTF_8)

        fun line(text: String = "") {
            writer.write(text)
            writer.write("\n")
        }

        /** Flush, then fsync best effort: some FUSE volumes refuse fsync, which is not a failure. */
        fun flushSync() {
            writer.flush()
            try { out.fd.sync() } catch (_: SyncFailedException) {}
        }

        override fun close() {
            try { flushSync() } finally { writer.close() }
        }
    }

    private class CopyItem(val src: File)

    /**
     * Runs the whole dump into `<root>/FiorinoLogs/btdump_<timestamp>/`. Blocking; call from a
     * background thread. Returns the dump folder, or a failure when the folder or the report
     * cannot be written or the thread was interrupted. A [CancellationException] is rethrown.
     */
    fun run(context: Context, root: File, onProgress: (String) -> Unit): Result<File> {
        val app = context.applicationContext ?: context
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val dumpDir = File(File(root, LOG_DIR), DUMP_PREFIX + stamp)
        try {
            if (!dumpDir.isDirectory && !dumpDir.mkdirs()) {
                return Result.failure(java.io.IOException("Klasör oluşturulamadı: ${dumpDir.path}"))
            }
            Report(File(dumpDir, REPORT_NAME)).use { report ->
                Session(app, dumpDir, report, onProgress).execute()
            }
            // Last step, only reached when every section ran to the end.
            FileOutputStream(File(dumpDir, DONE_NAME)).use {
                it.write("done ${System.currentTimeMillis()}\n".toByteArray())
                it.flush()
                try { it.fd.sync() } catch (_: SyncFailedException) {}
            }
            return Result.success(dumpDir)
        } catch (e: CancellationException) {
            throw e
        } catch (e: DumpInterrupted) {
            Thread.currentThread().interrupt()
            return Result.failure(InterruptedException("Teşhis yazımı kesildi"))
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return Result.failure(e)
        } catch (t: Throwable) {
            return Result.failure(t)
        }
    }

    private class Session(
        val context: Context,
        val dumpDir: File,
        val report: Report,
        val onProgress: (String) -> Unit
    ) {
        private val budget = SizeBudget()
        private var failedSteps = 0
        private var matchedPackages: List<PackageInfo> = emptyList()

        fun checkInterrupted() {
            if (Thread.currentThread().isInterrupted) throw DumpInterrupted()
        }

        private fun section(title: String, body: () -> Unit) {
            checkInterrupted()
            onProgress(title)
            report.line()
            report.line("===== $title =====")
            try {
                body()
            } catch (e: CancellationException) {
                throw e
            } catch (e: DumpInterrupted) {
                throw e
            } catch (e: InterruptedException) {
                throw DumpInterrupted()
            } catch (t: Throwable) {
                failedSteps++
                report.line("STEP FAILED: $title: ${describe(t)}")
            }
            report.flushSync()
        }

        /** A sub-step: its failure is written and the section carries on. */
        private fun sub(what: String, body: () -> Unit) {
            checkInterrupted()
            try {
                body()
            } catch (e: CancellationException) {
                throw e
            } catch (e: DumpInterrupted) {
                throw e
            } catch (e: InterruptedException) {
                throw DumpInterrupted()
            } catch (t: Throwable) {
                failedSteps++
                report.line("STEP FAILED: $what: ${describe(t)}")
            }
        }

        fun execute() {
            section("Build") { buildBasics() }
            section("Sınıf yapıları (reflection)") { classDumps() }
            section("Paketler") { packages() }
            section("Binder servisleri") { binderServices() }
            section("Sistem özellikleri") { properties() }
            section("Dizin listeleri") { directoryListings() }
            section("Dosya kopyaları") { copies() }
            report.line()
            report.line("COMPLETE failedSteps=$failedSteps copiedBytes=${budget.used}")
            report.flushSync()
        }

        // ---------------------------------------------------------------------- build basics

        private fun buildBasics() {
            report.line("time=${Date()} app=${context.packageName}")
            report.line("MODEL=${Build.MODEL}")
            report.line("DEVICE=${Build.DEVICE}")
            report.line("BOARD=${Build.BOARD}")
            report.line("DISPLAY=${Build.DISPLAY}")
            report.line("FINGERPRINT=${Build.FINGERPRINT}")
            report.line("MANUFACTURER=${Build.MANUFACTURER}")
            report.line("SDK_INT=${Build.VERSION.SDK_INT}")
            report.line("RELEASE=${Build.VERSION.RELEASE}")
        }

        // ---------------------------------------------------------------------- reflection

        private fun vendorClassLoader(): ClassLoader? = try {
            context.createPackageContext(
                VENDOR_PACKAGE,
                Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY
            ).classLoader
        } catch (_: Throwable) { null }

        private fun classDumps() {
            var vendorLoader: ClassLoader? = null
            var vendorTried = false
            for (name in CLASSES_TO_DUMP) {
                sub("class $name") {
                    report.line()
                    var failure: Throwable? = null
                    var cls: Class<*>? = try {
                        Class.forName(name, false, FirmwareBtDump::class.java.classLoader)
                    } catch (t: Throwable) { failure = t; null }
                    if (cls == null) {
                        if (!vendorTried) { vendorTried = true; vendorLoader = vendorClassLoader() }
                        val loader = vendorLoader
                        if (loader != null) {
                            cls = try { Class.forName(name, false, loader) } catch (t: Throwable) { failure = t; null }
                        }
                    }
                    if (cls == null) {
                        report.line("NOT LOADABLE: $name: ${failure?.let { describe(it) } ?: "no class loader"}")
                    } else {
                        report.line(formatClassDump(cls))
                    }
                    report.flushSync()
                }
            }
        }

        // ---------------------------------------------------------------------- packages

        @Suppress("DEPRECATION")
        private fun packages() {
            val pm = context.packageManager
            val all = pm.getInstalledPackages(0)
            matchedPackages = all.filter { matchesPackage(it.packageName) }.sortedBy { it.packageName }
            report.line("installed=${all.size} matched=${matchedPackages.size}")
            for (pkg in matchedPackages) {
                sub("package ${pkg.packageName}") {
                    report.line()
                    val ai = pkg.applicationInfo
                    val code = if (Build.VERSION.SDK_INT >= 28) pkg.longVersionCode else pkg.versionCode.toLong()
                    report.line("PACKAGE ${pkg.packageName} versionName=${pkg.versionName} versionCode=$code " +
                        "sourceDir=${ai?.sourceDir} flags=0x${Integer.toHexString(ai?.flags ?: 0)} enabled=${ai?.enabled}")
                    componentList(pm, pkg.packageName, "services", PackageManager.GET_SERVICES) { it.services?.map { s ->
                        "${s.name} exported=${s.exported} permission=${s.permission}" } }
                    componentList(pm, pkg.packageName, "receivers", PackageManager.GET_RECEIVERS) { it.receivers?.map { r ->
                        "${r.name} exported=${r.exported} permission=${r.permission}" } }
                    componentList(pm, pkg.packageName, "providers", PackageManager.GET_PROVIDERS) { it.providers?.map { p ->
                        "${p.name} exported=${p.exported} authority=${p.authority} read=${p.readPermission} write=${p.writePermission}" } }
                    componentList(pm, pkg.packageName, "activities", PackageManager.GET_ACTIVITIES) { it.activities?.map { a ->
                        "${a.name} exported=${a.exported} permission=${a.permission}" } }
                    sub("manifest actions ${pkg.packageName}") { manifestActions(pkg.packageName) }
                    report.flushSync()
                }
            }
        }

        private fun componentList(
            pm: PackageManager, pkg: String, label: String, flag: Int,
            extract: (PackageInfo) -> List<String>?
        ) {
            sub("$label of $pkg") {
                @Suppress("DEPRECATION")
                val info = pm.getPackageInfo(pkg, flag)
                val list = extract(info).orEmpty()
                report.line("  $label (${list.size})")
                for (l in list) report.line("    $l")
            }
        }

        /** Intent-filter actions per component, read from the package's own AndroidManifest.xml. */
        private fun manifestActions(pkg: String) {
            val pctx = context.createPackageContext(pkg, 0)
            val parser = pctx.assets.openXmlResourceParser("AndroidManifest.xml")
            try {
                val ns = "http://schemas.android.com/apk/res/android"
                var component: String? = null
                var kind = ""
                val found = LinkedHashMap<String, MutableList<String>>()
                var event = parser.eventType
                while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                    checkInterrupted()
                    if (event == org.xmlpull.v1.XmlPullParser.START_TAG) {
                        when (parser.name) {
                            "activity", "activity-alias", "service", "receiver", "provider" -> {
                                kind = parser.name
                                component = parser.getAttributeValue(ns, "name") ?: "?"
                            }
                            "action" -> {
                                val action = parser.getAttributeValue(ns, "name")
                                if (action != null && component != null) {
                                    found.getOrPut("$kind $component") { ArrayList() }.add(action)
                                }
                            }
                        }
                    } else if (event == org.xmlpull.v1.XmlPullParser.END_TAG) {
                        if (parser.name == kind) component = null
                    }
                    event = parser.next()
                }
                report.line("  intent-filter actions (${found.size} components)")
                for ((c, actions) in found) report.line("    $c: ${actions.joinToString(", ")}")
            } finally {
                parser.close()
            }
        }

        // ---------------------------------------------------------------------- binder services

        private fun binderServices() {
            val sm = Class.forName("android.os.ServiceManager")
            val names = sm.getMethod("listServices").invoke(null) as? Array<*>
            if (names == null) { report.line("listServices returned null"); return }
            report.line("count=${names.size}")
            for (n in names.map { it.toString() }.sorted()) report.line("  $n")
        }

        // ---------------------------------------------------------------------- properties

        private fun properties() {
            val get = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            for (key in PROPERTY_KEYS) {
                sub("property $key") {
                    val value = get.invoke(null, key) as? String
                    report.line("$key=[${value.orEmpty()}]")
                }
            }
            report.line()
            report.line("--- getprop (3 s limit) ---")
            report.flushSync()
            sub("getprop") { getprop() }
        }

        private fun getprop() {
            val process = Runtime.getRuntime().exec("getprop")
            val text = StringBuffer()
            val reader = Thread({
                try {
                    process.inputStream.bufferedReader().use { r ->
                        val buf = CharArray(4096)
                        while (true) {
                            val n = r.read(buf)
                            if (n < 0) break
                            text.append(buf, 0, n)
                        }
                    }
                } catch (_: Exception) {}
            }, "FirmwareBtDump-getprop")
            reader.isDaemon = true
            reader.start()
            var partial = false
            try {
                reader.join(3000)
                if (reader.isAlive) {
                    partial = true
                    process.destroy()
                    reader.join(500)
                }
            } catch (e: InterruptedException) {
                process.destroy()
                throw DumpInterrupted()
            }
            report.line(text.toString().trimEnd())
            if (partial) report.line("(PARTIAL: getprop did not finish within 3 s and was destroyed)")
        }

        // ---------------------------------------------------------------------- directories

        private fun directoryListings() {
            listing("/system/framework", null)
            listing("/system/app", null)
            listing("/system/priv-app", null)
            listing("/system/lib", LIB_DIR_TOKENS)
            listing("/system/lib/hw", LIB_DIR_TOKENS)
            listing("/system/bin", LIB_DIR_TOKENS)
            listing("/system/etc/bluetooth", null)
            listing("/dev", null) { matchesDevName(it) }
        }

        private fun listing(path: String, tokens: List<String>?, nameFilter: ((String) -> Boolean)? = null) {
            sub("listing $path") {
                report.line()
                report.line("DIR $path" + if (tokens != null) " (names containing ${tokens.joinToString("/")})" else "")
                val children = File(path).listFiles()
                if (children == null) { report.line("  (not listable)"); return@sub }
                val shown = children.filter { f ->
                    (tokens == null || nameContainsAny(f.name, tokens)) && (nameFilter == null || nameFilter(f.name))
                }.sortedBy { it.name }
                for (f in shown) {
                    report.line("  ${f.name}${if (f.isDirectory) "/" else ""} ${if (f.isFile) f.length() else "-"}")
                }
                report.line("  (${shown.size} of ${children.size} entries)")
            }
        }

        // ---------------------------------------------------------------------- copies

        private fun walk(dir: File, maxDepth: Int, depth: Int = 1, out: MutableList<File> = ArrayList()): List<File> {
            val children = try { dir.listFiles() } catch (_: SecurityException) { null } ?: return out
            for (c in children.sortedBy { it.name }) {
                if (c.isDirectory) {
                    if (depth < maxDepth) walk(c, maxDepth, depth + 1, out)
                } else if (c.isFile) out.add(c)
            }
            return out
        }

        private fun buildCopyPlan(): List<CopyItem> {
            val plan = LinkedHashMap<String, CopyItem>()
            fun add(f: File) { plan.getOrPut(f.path) { CopyItem(f) } }
            sub("plan framework") {
                add(File("/system/framework/framework.jar"))
                add(File("/system/framework/services.jar"))
                add(File("/system/framework/arm/boot.oat"))
                walk(File("/system/framework"), 3).filter { isFrameworkArtifact(it.name) }.forEach(::add)
            }
            sub("plan packages") {
                for (pkg in matchedPackages) {
                    val source = pkg.applicationInfo?.sourceDir ?: continue
                    val apk = File(source)
                    add(apk)
                    apk.parentFile?.let { dir -> walk(File(dir, "oat"), 2).forEach(::add) }
                }
            }
            sub("plan bluetooth etc and libs") {
                walk(File("/system/etc/bluetooth"), 2).forEach(::add)
                for (d in listOf("/system/lib", "/system/lib/hw", "/system/bin")) {
                    File(d).listFiles()?.filter { it.isFile && nameContainsAny(it.name, COPY_NAME_TOKENS) }
                        ?.sortedBy { it.name }?.forEach(::add)
                }
            }
            return plan.values.toList()
        }

        private fun copies() {
            val plan = buildCopyPlan()
            report.line("planned=${plan.size}")
            val filesRoot = File(dumpDir, "files")
            var index = 0
            for (item in plan) {
                checkInterrupted()
                index++
                val src = item.src
                onProgress("Kopyalanıyor $index/${plan.size}: ${src.name}")
                try {
                    copyOne(src, filesRoot)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: DumpInterrupted) {
                    throw e
                } catch (e: InterruptedException) {
                    throw DumpInterrupted()
                } catch (t: Throwable) {
                    report.line("SKIP ${src.path}: ${describe(t)}")
                }
                if (index % 8 == 0) report.flushSync()
            }
            report.line("copied total=${budget.used} bytes")
        }

        private fun copyOne(src: File, filesRoot: File) {
            if (!src.isFile) { report.line("SKIP ${src.path}: not a regular file or missing"); return }
            if (!src.canRead()) { report.line("SKIP ${src.path}: not readable"); return }
            val size = src.length()
            budget.check(size)?.let { report.line("SKIP ${src.path}: $it"); return }
            val dest = mirrorDestination(filesRoot, src.path)
            if (dest == null) { report.line("SKIP ${src.path}: unsafe destination path"); return }
            if (dest.exists()) { report.line("SKIP ${src.path}: already copied"); return }
            val parent = dest.parentFile
            if (parent == null || (!parent.isDirectory && !parent.mkdirs())) {
                report.line("SKIP ${src.path}: cannot create ${parent?.path}"); return
            }
            val free = try { dumpDir.usableSpace } catch (_: Throwable) { Long.MAX_VALUE }
            if (free in 0 until size + 4L * 1024 * 1024) { report.line("SKIP ${src.path}: not enough free space on the drive"); return }
            var copied = 0L
            var ok = false
            try {
                FileInputStream(src).use { input ->
                    FileOutputStream(dest).use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            checkInterrupted()
                            val n = input.read(buf)
                            if (n < 0) break
                            copied += n
                            if (copied > budget.perFileCap) throw java.io.IOException("grew beyond the per-file cap while copying")
                            output.write(buf, 0, n)
                        }
                        output.flush()
                    }
                }
                ok = true
            } finally {
                if (!ok) dest.delete()
            }
            budget.commit(copied)
            report.line("COPY ${src.path} -> files${src.path} ($copied bytes)")
        }
    }
}
