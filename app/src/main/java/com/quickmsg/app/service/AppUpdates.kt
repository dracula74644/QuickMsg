package com.quickmsg.app.service

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.quickmsg.app.MainActivity
import com.quickmsg.app.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Where updates come from. Every URL the updater opens, redirects included, must start with one of
 * [origins]; the APK link in update.json must also start with [apkPrefix].
 */
internal data class UpdateSource(val manifest: URI, val apkPrefix: String, val origins: Set<String>) {
    fun allows(uri: URI): Boolean = uri.rawUserInfo == null && uri.scheme != null && uri.rawAuthority != null &&
        "${uri.scheme}://${uri.rawAuthority}" in origins

    fun isReleaseApk(uri: URI): Boolean = allows(uri) && uri.rawQuery == null && uri.rawFragment == null &&
        uri.normalize() == uri && !uri.rawPath.contains("..") && uri.toString().startsWith(apkPrefix) && uri.rawPath.endsWith(".apk")

    companion object {
        const val REPO = "dracula74644/QuickMsg"
        /** Public releases. GitHub answers with redirects to its download host, so that host is allowed too. */
        val GITHUB = UpdateSource(
            URI("https://github.com/$REPO/releases/latest/download/update.json"),
            "https://github.com/$REPO/releases/download/",
            setOf("https://github.com", "https://release-assets.githubusercontent.com", "https://objects.githubusercontent.com"),
        )
    }
}

/** One published release, as described by update.json. */
internal data class UpdateRelease(
    val versionCode: Long, val versionName: String, val apk: URI, val sha256: String,
    val sizeBytes: Long, val packageName: String, val notes: String,
) {
    companion object {
        const val MAX_MANIFEST = 16 * 1024
        const val MAX_APK = 64L * 1024 * 1024

        fun parse(json: String, source: UpdateSource): UpdateRelease {
            require(json.toByteArray().size <= MAX_MANIFEST) { "Update information is too large." }
            val o = JSONObject(json)
            val apk = URI(o.getString("apkUrl"))
            require(source.isReleaseApk(apk)) { "The update link is not a QuickMsg release." }
            val r = UpdateRelease(o.getLong("versionCode"), o.getString("versionName"), apk, o.getString("sha256"),
                o.getLong("sizeBytes"), o.getString("packageName"), o.optString("notes").take(1200))
            require(r.versionCode > 0 && r.versionName.isNotBlank() && r.versionName.length <= 40 && r.sizeBytes in 1..MAX_APK &&
                r.sha256.matches(Regex("[0-9a-f]{64}")) && r.packageName.isNotBlank()) { "Invalid update information." }
            return r
        }
    }
}

/** Checks that decide whether a downloaded file may be offered to the installer. */
internal object UpdateTrust {
    fun digest(file: File): String = file.inputStream().use { input ->
        val hash = MessageDigest.getInstance("SHA-256"); val buffer = ByteArray(32768)
        while (true) { val n = input.read(buffer); if (n < 0) break; hash.update(buffer, 0, n) }
        hash.digest().joinToString("") { "%02x".format(it) }
    }

    /** Same app, the advertised and a higher version, and exactly the installed app's signing key. */
    fun accepts(installedPackage: String, installedVersion: Long, installedSigners: Set<String>,
                archivePackage: String, archiveVersion: Long, archiveSigners: Set<String>, release: UpdateRelease): Boolean =
        installedPackage == release.packageName && archivePackage == installedPackage && archiveVersion == release.versionCode &&
            archiveVersion > installedVersion && installedSigners.isNotEmpty() && installedSigners == archiveSigners

    fun readCapped(input: InputStream, max: Int = UpdateRelease.MAX_MANIFEST): ByteArray {
        val buffer = ByteArray(max + 1)
        var count = 0
        while (count < buffer.size) {
            val read = input.read(buffer, count, buffer.size - count)
            if (read < 0) break
            count += read
        }
        if (count > max) throw IOException("Update information is too large.")
        return buffer.copyOf(count)
    }
}

internal enum class UpdatePhase { IDLE, CHECKING, CURRENT, AVAILABLE, DOWNLOADING, READY, ERROR }
internal data class UpdateStatus(val phase: UpdatePhase = UpdatePhase.IDLE, val message: String = "", val percent: Int = 0, val release: UpdateRelease? = null)

/**
 * Downloads a newer signed release inside the app and hands it to Android's installer, after three
 * checks: size and SHA-256 must match update.json, and the APK's package name, version and signing
 * key must match this app. Android still confirms the install, and its own signature check refuses
 * anything signed with another key.
 *
 * Automatic mode checks when QuickMsg opens and every 2 minutes while it is on screen
 * ([checkOnScreen]) and downloads straight away on any network. An hourly background job
 * ([UpdateJob]) checks even when the app is closed. With automatic off, nothing downloads until the
 * user taps. All checks run on one background thread.
 */
object AppUpdates {
    private const val PREFS = "app_updates"
    private const val KEY_AUTOMATIC = "automatic"
    private const val KEY_MANIFEST = "manifest"
    private const val KEY_LAST_CHECK = "last_check"
    private const val KEY_NOTIFIED = "notified_mark"
    private const val ALERT_CHANNEL = "update_alerts"
    private const val NOTIFICATION_ID = 1002
    private const val AUTO_INTERVAL_MS = 60 * 60 * 1000L
    private const val SCREEN_INTERVAL_MS = 2 * 60 * 1000L

    internal val source: UpdateSource = UpdateSource.GITHUB

    private val statusFlow = MutableStateFlow(UpdateStatus())
    internal val status = statusFlow.asStateFlow()

    private val busy = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "quickmsg-updater").apply { isDaemon = true } }
    @Volatile private var restored = false
    @Volatile private var screenCheckAt = 0L

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun directory(context: Context) = File(context.filesDir, "updates").apply { mkdirs() }
    private fun readyFile(context: Context) = File(directory(context), "ready.apk")

    fun isAutomatic(context: Context) = prefs(context).getBoolean(KEY_AUTOMATIC, true)
    fun setAutomatic(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTOMATIC, on).apply()
        if (on) check(context, manual = false, fetch = true)
    }

    /** Schedules the hourly background job and restores any already-verified download. */
    fun schedule(context: Context) {
        UpdateJob.schedule(context)
        maybeCheck(context)
    }

    /** App-open / background entry: restore a verified download, then a network check at most hourly if automatic. */
    fun maybeCheck(context: Context) {
        val due = System.currentTimeMillis() - prefs(context).getLong(KEY_LAST_CHECK, 0) !in 0 until AUTO_INTERVAL_MS
        when {
            isAutomatic(context) && due -> check(context, manual = false, fetch = true)
            !restored -> check(context, manual = false, fetch = false)
        }
    }

    /** Home screen open and while visible: with automatic on, check at most every 2 minutes and download a newer release. */
    fun checkOnScreen(context: Context) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!isAutomatic(context)) { if (!restored) check(context, manual = false, fetch = false); return }
        if (screenCheckAt != 0L && now - screenCheckAt < SCREEN_INTERVAL_MS) return
        screenCheckAt = now
        check(context, manual = false, fetch = true)
    }

    /** "Check now" / "Download": always fetch and download, on any network. */
    fun checkNow(context: Context) = check(context, manual = true, fetch = true)

    /** The hourly background job: check, download if automatic, alert; [done] runs when finished. */
    fun backgroundCheck(context: Context, done: () -> Unit) = check(context, manual = false, fetch = true, done = done)

    private fun check(context: Context, manual: Boolean, fetch: Boolean, done: () -> Unit = {}) {
        val app = context.applicationContext
        if (!busy.compareAndSet(false, true)) { done(); return }
        restored = true
        if (manual) statusFlow.value = UpdateStatus(UpdatePhase.CHECKING, "Checking for updates…")
        executor.execute {
            val temporary = File(directory(app), "download.part")
            try { run(app, manual, fetch, temporary) }
            catch (e: Exception) {
                if (statusFlow.value.phase != UpdatePhase.READY) statusFlow.value = UpdateStatus(UpdatePhase.ERROR,
                    if (e is IOException) "Couldn't reach GitHub. Check your internet connection and try again." else e.message ?: "The update could not be verified. Nothing was installed.")
            } finally { temporary.delete(); busy.set(false); done() }
        }
    }

    private fun run(app: Context, manual: Boolean, fetch: Boolean, temporary: File) {
        val prefs = prefs(app)
        val text = if (fetch) {
            String(get(source.manifest).let { c -> try { c.inputStream.use { UpdateTrust.readCapped(it) } } finally { c.disconnect() } }, Charsets.UTF_8)
                .also { prefs.edit().putString(KEY_MANIFEST, it).putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply() }
        } else prefs.getString(KEY_MANIFEST, null) ?: return
        val release = UpdateRelease.parse(text, source)
        require(release.packageName == app.packageName) { "This update belongs to another app." }
        val installed = installed(app)
        val ready = readyFile(app)
        if (release.versionCode <= version(installed)) {
            ready.delete()
            statusFlow.value = UpdateStatus(UpdatePhase.CURRENT, "You have the latest version (${installed.versionName}).")
            return
        }
        if (ready.isFile && ready.length() == release.sizeBytes && UpdateTrust.digest(ready) == release.sha256) {
            verifyArchive(app, ready, installed, release)
            markReady(app, release); return
        }
        if (!manual && (!fetch || !isAutomatic(app))) {
            statusFlow.value = UpdateStatus(UpdatePhase.AVAILABLE, "QuickMsg ${release.versionName} is available (${megabytes(release.sizeBytes)}).", release = release)
            if (fetch) notify(app, release, ready = false)
            return
        }
        statusFlow.value = UpdateStatus(UpdatePhase.DOWNLOADING, "Downloading QuickMsg ${release.versionName}…", release = release)
        val download = get(release.apk)
        try {
            download.inputStream.use { input -> temporary.outputStream().use { output ->
                val buffer = ByteArray(32768); var total = 0L; var shown = -1
                while (true) {
                    val n = input.read(buffer); if (n < 0) break
                    total += n
                    require(total <= release.sizeBytes) { "The download is larger than the release. Nothing was installed." }
                    output.write(buffer, 0, n)
                    val percent = (total * 100 / release.sizeBytes).toInt()
                    if (percent >= shown + 2) { shown = percent; statusFlow.value = UpdateStatus(UpdatePhase.DOWNLOADING, "Downloading QuickMsg ${release.versionName} · $percent%", percent, release) }
                }
                if (total != release.sizeBytes) throw IOException("Download interrupted")
            } }
        } finally { download.disconnect() }
        require(UpdateTrust.digest(temporary) == release.sha256) { "The download didn't match the release checksum. Nothing was installed." }
        verifyArchive(app, temporary, installed, release)
        Files.move(temporary.toPath(), ready.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        markReady(app, release)
    }

    private fun markReady(app: Context, release: UpdateRelease) {
        statusFlow.value = UpdateStatus(UpdatePhase.READY, "QuickMsg ${release.versionName} is ready to install.", 100, release)
        notify(app, release, ready = true)
    }

    /** Opens Android's installer for the verified file, or the "Install unknown apps" setting first. Returns a message to show, if any. */
    fun install(activity: Activity): String? {
        val ready = readyFile(activity)
        if (statusFlow.value.phase != UpdatePhase.READY || !ready.isFile) return "Check for updates first."
        return try {
            if (!activity.packageManager.canRequestPackageInstalls()) {
                activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")))
                "Allow QuickMsg to install updates, then come back and tap Install."
            } else {
                runCatching { installWithSession(activity, ready) }.onFailure { installWithViewer(activity) }
                null
            }
        } catch (_: Exception) { "Android couldn't open the installer. Check QuickMsg's install permission and try again." }
    }

    private fun installWithSession(context: Context, apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= 33) setPackageSource(PackageInstaller.PACKAGE_SOURCE_OTHER)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("quickmsg.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val result = Intent(context, InstallResultReceiver::class.java).setPackage(context.packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            session.commit(PendingIntent.getBroadcast(context, id, result, flags).intentSender)
        }
    }

    /** The old way: Android's installer screen opens the verified file. */
    fun installWithViewer(context: Context) {
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW)
                .setDataAndType(UpdateFileProvider.uri(context), "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    /** After an update over the app: clear the "ready" notice and the installed file. App storage survives the install. */
    fun notifyUpdated(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        readyFile(context).delete()
        statusFlow.value = UpdateStatus()
    }

    /** One notification per version and state, only if the user allows notifications. */
    private fun notify(context: Context, release: UpdateRelease, ready: Boolean) {
        val prefs = prefs(context)
        val mark = release.versionCode * 2 + if (ready) 1 else 0 // "ready" may follow "available" for the same version
        if (prefs.getLong(KEY_NOTIFIED, 0) >= mark || !canNotify(context)) return
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(ALERT_CHANNEL) == null) {
            manager.createNotificationChannel(NotificationChannel(ALERT_CHANNEL, "Update alerts", NotificationManager.IMPORTANCE_HIGH)
                .apply { description = "A new version of QuickMsg is ready." })
        }
        val open = PendingIntent.getActivity(context, NOTIFICATION_ID,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        try {
            manager.notify(NOTIFICATION_ID, NotificationCompat.Builder(context, ALERT_CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(if (ready) "QuickMsg ${release.versionName} is ready to install" else "QuickMsg ${release.versionName} is available")
                .setContentText(if (ready) "Downloaded and checked. Tap to install — your data stays." else "Tap to download (${megabytes(release.sizeBytes)}).")
                .setContentIntent(open).setAutoCancel(true).setOnlyAlertOnce(true)
                .addAction(0, if (ready) "Install" else "Download", open)
                .build())
            prefs.edit().putLong(KEY_NOTIFIED, mark).apply()
        } catch (_: SecurityException) { /* Permission changed while posting. */ }
    }

    private fun canNotify(context: Context) =
        Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /** Follows redirects by hand so every hop stays on [source]'s origins. */
    private fun get(start: URI): HttpURLConnection {
        var uri = start
        repeat(6) {
            require(source.allows(uri)) { "The update link left ${source.manifest.host}. Nothing was downloaded." }
            val c = (uri.toURL().openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000; readTimeout = 15_000; instanceFollowRedirects = false; useCaches = false
                setRequestProperty("Accept-Encoding", "identity")
            }
            val code = c.responseCode
            if (code in 300..399) {
                val location = c.getHeaderField("Location"); c.disconnect()
                uri = uri.resolve(URI(location ?: throw IOException("Redirect without a location")))
                return@repeat
            }
            if (code != 200) { c.disconnect(); throw IOException("HTTP $code") }
            return c
        }
        throw IOException("Too many redirects")
    }

    private fun verifyArchive(app: Context, file: File, installed: PackageInfo, release: UpdateRelease) {
        val archive = app.packageManager.getPackageArchiveInfo(file.absolutePath, signatureFlags())
            ?: error("The download is not a valid Android app. Nothing was installed.")
        require(UpdateTrust.accepts(app.packageName, version(installed), signers(installed), archive.packageName, version(archive), signers(archive), release)) {
            "This update has the wrong version or signing key. Nothing was installed."
        }
    }

    private fun megabytes(bytes: Long) = "%.1f MB".format(bytes / 1_000_000.0)

    @Suppress("DEPRECATION")
    private fun signatureFlags() = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    private fun installed(context: Context): PackageInfo = context.packageManager.getPackageInfo(context.packageName, signatureFlags())
    @Suppress("DEPRECATION")
    private fun version(p: PackageInfo) = if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else p.versionCode.toLong()
    @Suppress("DEPRECATION")
    private fun signers(p: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= 28) p.signingInfo?.apkContentsSigners else p.signatures
        return signatures.orEmpty().map { s -> MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) } }.toSet()
    }
}
