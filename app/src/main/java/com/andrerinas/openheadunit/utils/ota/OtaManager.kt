package com.andrerinas.openheadunit.utils.ota

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings as AndroidSettings
import androidx.core.content.FileProvider
import com.andrerinas.openheadunit.BuildConfig
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.debug.DebugHttp
import com.andrerinas.openheadunit.utils.debug.DebugResponse
import java.io.File
import java.io.InputStream

/** Receives an APK from the Mac, checks it is this app signed with the same key, and installs it. */
class OtaManager(context: Context) {
    private val app = context.applicationContext
    private val dir = File(app.filesDir, "ota")

    companion object {
        const val ACTION_RESULT = "com.andrerinas.openheadunit.OTA_INSTALL_RESULT"
        private const val PREFS = "fiorino_ota"

        fun enabled(context: Context) = com.andrerinas.openheadunit.utils.Settings(context).fiorinoOta

        @Suppress("DEPRECATION")
        fun versionCode(info: PackageInfo): Long =
            if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

        fun currentBuild(context: Context): String {
            val info = try { context.packageManager.getPackageInfo(context.packageName, 0) } catch (_: Exception) { null }
            return OtaLogic.describeBuild(info?.let { versionCode(it) } ?: -1, BuildConfig.GIT_SHA, BuildConfig.BUILD_TIME_MS)
        }

        /** Call once per process start: logs "OTA: updated from X to Y" when the build changed since last start. */
        fun logUpdateIfAny(context: Context) {
            try {
                val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val now = currentBuild(context)
                OtaLogic.updateMessage(prefs.getString("build", null), now)?.let { AppLog.i(it) }
                prefs.edit().putString("build", now).apply()
            } catch (e: Exception) { AppLog.w("OTA: could not record build: ${e.message}") }
        }

        fun accessibilityEnabled(context: Context): Boolean = OtaLogic.serviceListed(
            AndroidSettings.Secure.getString(context.contentResolver, AndroidSettings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
            "${context.packageName}/${FiorinoAccessibilityService::class.java.name}")

        fun status(context: Context): Map<String, Any?> = mapOf(
            "enabled" to enabled(context), "accessibilityEnabled" to accessibilityEnabled(context),
            "accessibilityConnected" to OtaState.serviceConnected, "pending" to OtaState.pending.active,
            "lastInstallStatus" to OtaState.lastInstallStatus)
    }

    private fun json(code: Int, vararg pairs: Pair<String, Any?>) =
        DebugResponse(code, DebugHttp.Json.render(linkedMapOf(*pairs)))

    private fun certs(info: PackageInfo): List<ByteArray> =
        if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners?.map { it.toByteArray() } ?: emptyList()
        else @Suppress("DEPRECATION") (info.signatures?.map { it.toByteArray() } ?: emptyList())

    private val certFlags: Int
        @Suppress("DEPRECATION")
        get() = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES

    fun upload(rawName: String?, contentLength: Long?, input: InputStream): DebugResponse {
        if (!enabled(app)) return json(403, "error" to "OTA kapalı (ayarlar > Teşhis > OTA güncelleme)")
        OtaLogic.checkLength(contentLength)?.let { return json(it.code, "error" to it.message) }
        val length = contentLength!!
        val name = OtaLogic.sanitizeName(rawName)
        dir.mkdirs()
        if (dir.usableSpace < length + 20L * 1024 * 1024) return json(507, "error" to "Yetersiz alan: ${dir.usableSpace} bayt boş")
        dir.listFiles()?.forEach { it.delete() }
        val tmp = File(dir, "$name.part")
        val received = try {
            tmp.outputStream().use { OtaLogic.receive(input, it, length) }
        } catch (e: OtaLogic.UploadException) {
            tmp.delete(); return json(e.code, "error" to (e.message ?: "upload failed"))
        } catch (e: java.io.IOException) {
            tmp.delete(); return json(400, "error" to "upload interrupted: ${e.message}")
        }
        val pm = app.packageManager
        val archive = try { pm.getPackageArchiveInfo(tmp.path, certFlags) } catch (_: Exception) { null }
        if (archive == null) { tmp.delete(); return json(422, "error" to "Not a readable APK") }
        if (archive.packageName != app.packageName) {
            tmp.delete(); return json(422, "error" to "Package mismatch: ${archive.packageName} != ${app.packageName}")
        }
        val running = try { pm.getPackageInfo(app.packageName, certFlags) } catch (e: Exception) { tmp.delete(); return json(500, "error" to "own package info: ${e.message}") }
        if (!OtaLogic.signaturesMatch(certs(running), certs(archive))) {
            tmp.delete(); return json(422, "error" to "Signing certificate mismatch (install would need an uninstall)")
        }
        val newCode = versionCode(archive)
        val curCode = versionCode(running)
        if (newCode < curCode) { tmp.delete(); return json(409, "error" to "Downgrade refused: $newCode < $curCode") }
        val dest = File(dir, name)
        dest.delete()
        if (!tmp.renameTo(dest)) { tmp.delete(); return json(500, "error" to "rename failed") }
        AppLog.i("OTA: stored $name ${received.bytes} B sha256=${received.sha256} versionCode $curCode -> $newCode")
        return json(200, "name" to name, "bytes" to received.bytes, "sha256" to received.sha256,
            "package" to archive.packageName, "versionName" to archive.versionName, "versionCode" to newCode,
            "currentVersionCode" to curCode, "signatureMatches" to true)
    }

    private fun stored(name: String?): File? {
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".apk") } ?: return null
        return if (name.isNullOrEmpty()) files.maxByOrNull { it.lastModified() } else files.firstOrNull { it.name == OtaLogic.sanitizeName(name) }
    }

    fun install(name: String?, method: String?): DebugResponse {
        if (!enabled(app)) return json(403, "error" to "OTA kapalı")
        val apk = stored(name) ?: return json(404, "error" to "Yüklenmiş APK yok; önce /ota/upload")
        val a11y = accessibilityEnabled(app)
        OtaState.pending.arm()
        OtaState.lastInstallStatus = "başlatıldı"
        return try {
            if (method == "intent") installWithIntent(apk) else installWithSession(apk)
            AppLog.i("OTA: install started (${method ?: "session"}) ${apk.name}, accessibility=$a11y")
            json(200, "started" to true, "method" to (method ?: "session"), "apk" to apk.name, "autoConfirm" to a11y,
                "note" to if (a11y) "Sistem onayı otomatik tıklanacak" else "Teypte sistem onay penceresine dokunun (erişilebilirlik hizmeti kapalı)")
        } catch (e: Exception) {
            OtaState.pending.clear()
            OtaState.lastInstallStatus = "hata: ${e.message}"
            AppLog.w("OTA: install failed: ${e.javaClass.simpleName}: ${e.message}")
            json(500, "error" to "install failed: ${e.message}")
        }
    }

    private fun installWithSession(apk: File) {
        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(app.packageName)
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("base.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out, 64 * 1024) }
                session.fsync(out)
            }
            val intent = Intent(app, OtaInstallReceiver::class.java).setAction(ACTION_RESULT)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            session.commit(PendingIntent.getBroadcast(app, id, intent, flags).intentSender)
        }
    }

    @Suppress("DEPRECATION")
    private fun installWithIntent(apk: File) {
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_INSTALL_PACKAGE).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
        app.startActivity(intent)
    }
}
