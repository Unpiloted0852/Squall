package dev.squall

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Self-update from GitHub Releases: compares the latest release tag (vX.Y.Z) with this build and,
 * if newer, offers to download the attached APK and install it through Android's installer screen.
 */
object Updater {
    private const val TAG = "Updater"
    private const val CHECK_EVERY_MS = 12 * 3600_000L
    private val main = Handler(Looper.getMainLooper())

    data class Release(val version: String, val notes: String, val apkUrl: String, val apkSize: Long)

    /** What an update in progress is doing, for the progress card on the radar screen. */
    sealed interface Progress {
        val version: String
        /** [total] is 0 when the size isn't known; [attempt] counts retries after a dropped connection. */
        data class Downloading(override val version: String, val done: Long, val total: Long, val attempt: Int = 1) : Progress
        data class Opening(override val version: String) : Progress
    }

    /** The update in progress, or null. Only changed on the main thread. */
    var progress by mutableStateOf<Progress?>(null)
        private set

    private fun setProgress(p: Progress?) = main.post { progress = p }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("squall", Context.MODE_PRIVATE)

    fun autoCheckEnabled(ctx: Context) = prefs(ctx).getBoolean("update_auto", true)
    fun setAutoCheck(ctx: Context, on: Boolean) = prefs(ctx).edit { putBoolean("update_auto", on) }

    /** Called when the app opens; quiet unless an update exists. */
    fun checkInBackground(a: Activity) {
        if (!BuildConfig.UPDATES_ENABLED || !autoCheckEnabled(a)) return
        val p = prefs(a)
        if (System.currentTimeMillis() - p.getLong("update_last_check", 0) < CHECK_EVERY_MS) return
        p.edit { putLong("update_last_check", System.currentTimeMillis()) }
        Thread {
            val r = fetchLatest() ?: return@Thread
            if (!isNewer(r.version, BuildConfig.VERSION_NAME)) return@Thread
            if (p.getString("update_skipped", null) == r.version) return@Thread
            main.post { if (!a.isFinishing) offer(a, r, allowSkip = true) }
        }.start()
    }

    /** "Check for updates" button: always reports the result. */
    fun checkNow(a: Activity) {
        if (!BuildConfig.UPDATES_ENABLED) {
            Toast.makeText(a, "Debug build: updates are off", Toast.LENGTH_LONG).show(); return
        }
        Toast.makeText(a, "Checking for updates…", Toast.LENGTH_SHORT).show()
        Thread {
            val r = fetchLatest()
            main.post {
                when {
                    a.isFinishing -> {}
                    r == null -> Toast.makeText(a, "Couldn't reach GitHub", Toast.LENGTH_LONG).show()
                    !isNewer(r.version, BuildConfig.VERSION_NAME) ->
                        Toast.makeText(a, "You're up to date (v${BuildConfig.VERSION_NAME})", Toast.LENGTH_LONG).show()
                    else -> offer(a, r, allowSkip = false)
                }
            }
        }.start()
    }

    private fun offer(a: Activity, r: Release, allowSkip: Boolean) {
        val b = AlertDialog.Builder(a)
            .setTitle("Update available: v${r.version}")
            .setMessage("You have v${BuildConfig.VERSION_NAME}.\n\n${r.notes.take(1500)}")
            .setPositiveButton("Update") { _, _ -> startInstall(a, r) }
            .setNegativeButton("Later", null)
        if (allowSkip) b.setNeutralButton("Skip this version") { _, _ ->
            prefs(a).edit { putString("update_skipped", r.version) }
        }
        b.show()
    }

    private fun startInstall(a: Activity, r: Release) {
        if (progress != null) return
        val viaAdb = CarAccess.SUPPORTED && CarAccess.paired(a)
        if (!viaAdb && !a.packageManager.canRequestPackageInstalls()) {
            Toast.makeText(a, "Allow Squall to install updates, then tap Update again", Toast.LENGTH_LONG).show()
            a.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${a.packageName}")))
            prefs(a).edit { putLong("update_last_check", 0) }
            return
        }
        progress = Progress.Downloading(r.version, 0, r.apkSize)
        val ctx = a.applicationContext
        Thread {
            val apk = try { download(ctx, r) } catch (e: Exception) {
                main.post {
                    progress = null
                    Toast.makeText(ctx, "Update failed: ${e.message ?: "unknown error"}", Toast.LENGTH_LONG).show()
                }
                return@Thread
            }
            setProgress(Progress.Opening(r.version))
            if (!viaAdb) { installWithSession(ctx, apk); setProgress(null); return@Thread }
            // Through wireless debugging, so Android Auto keeps listing Squall on the car screen.
            try {
                CarAccess.install(ctx, apk)
                setProgress(null)
            } catch (e: Exception) {
                Log.w(TAG, "install through wireless debugging failed", e)
                main.post {
                    progress = null
                    if (!a.isFinishing) askInstallAnyway(a, apk, pairingLost = e is CarAccess.PairingLost)
                }
            }
        }.start()
    }

    /** Wireless debugging couldn't be reached (no Wi-Fi, usually): the user picks what to do. */
    private fun askInstallAnyway(a: Activity, apk: File, pairingLost: Boolean) {
        AlertDialog.Builder(a)
            .setTitle("Install without car access?")
            .setMessage(
                if (pairingLost) "Android has forgotten Squall's wireless debugging pairing, so this update can't keep Squall " +
                    "on your car screen. Pair again in Layers → Android Auto and tap Update again, or install now and fix it later."
                else "To keep Squall on your car screen, updates install through wireless debugging, which needs Wi-Fi. " +
                    "Connect to Wi-Fi and tap Update again, or install now and tap \"Fix car access\" in Layers → Android Auto later."
            )
            .setPositiveButton("Install now") { _, _ ->
                if (a.packageManager.canRequestPackageInstalls()) Thread { installWithSession(a.applicationContext, apk) }.start()
                else a.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${a.packageName}")))
            }
            .setNegativeButton("Later", null)
            .show()
    }

    /** Downloads the release APK into the cache, retrying a few times on a weak connection. */
    private fun download(ctx: Context, r: Release): File {
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val file = File(dir, "squall-${r.version}.apk")
        var lastError: Exception? = null
        for (attempt in 1..3) {
            try {
                val conn = URL(r.apkUrl).openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 15_000; conn.readTimeout = 30_000
                val got = try {
                    if (conn.responseCode != 200) throw IOException("server answered ${conn.responseCode}")
                    val total = conn.contentLengthLong.takeIf { it > 0 } ?: r.apkSize
                    var done = 0L; var shown = 0L
                    setProgress(Progress.Downloading(r.version, 0, total, attempt))
                    conn.inputStream.use { input ->
                        file.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n); done += n
                                val now = System.currentTimeMillis()
                                if (now - shown > 100) { shown = now; setProgress(Progress.Downloading(r.version, done, total, attempt)) }
                            }
                        }
                    }
                    setProgress(Progress.Downloading(r.version, done, total, attempt))
                    done
                } finally { conn.disconnect() }
                if (r.apkSize > 0 && got < r.apkSize) throw IOException("download incomplete ($got of ${r.apkSize} bytes)")
                return file
            } catch (e: Exception) {
                lastError = e
                Log.e(TAG, "download attempt $attempt failed", e)
                if (attempt < 3) try { Thread.sleep(2000L * attempt) } catch (_: InterruptedException) { break }
            }
        }
        file.delete()
        throw lastError ?: IOException("download failed")
    }

    /** Installs through a PackageInstaller session (Android Auto won't list Squall on real cars after this). */
    private fun installWithSession(ctx: Context, apk: File) {
        val pi = ctx.packageManager.packageInstaller
        var id = -1
        try {
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setAppPackageName(ctx.packageName)
            if (Build.VERSION.SDK_INT >= 31) {
                params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
            id = pi.createSession(params)
            pi.openSession(id).use { session ->
                apk.inputStream().use { input ->
                    session.openWrite("squall.apk", 0, apk.length()).use { out ->
                        input.copyTo(out, 64 * 1024)
                        session.fsync(out)
                    }
                }
                val status = PendingIntent.getBroadcast(
                    ctx, id, Intent(ctx, InstallReceiver::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                session.commit(status.intentSender)
            }
        } catch (e: Exception) {
            Log.e(TAG, "session install failed", e)
            if (id >= 0) runCatching { pi.abandonSession(id) }
            main.post { Toast.makeText(ctx, "Update failed: ${e.message ?: "unknown error"}", Toast.LENGTH_LONG).show() }
        }
    }

    /** Receives the installer's result; shows Android's confirmation screen when it asks for one. */
    class InstallReceiver : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                    ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                PackageInstaller.STATUS_SUCCESS -> {}
                else -> {
                    val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "unknown error"
                    Log.e(TAG, "install failed: $msg")
                    Toast.makeText(ctx, "Update not installed: $msg", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun fetchLatest(): Release? = try {
        val conn = URL("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/latest")
            .openConnection() as HttpURLConnection
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("User-Agent", "Squall-Android")
        conn.connectTimeout = 10_000; conn.readTimeout = 15_000
        if (conn.responseCode != 200) null else {
            val o = JSONObject(conn.inputStream.bufferedReader().readText())
            val assets = o.getJSONArray("assets")
            var url: String? = null; var size = 0L
            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                if (asset.getString("name").endsWith(".apk")) {
                    url = asset.getString("browser_download_url"); size = asset.optLong("size"); break
                }
            }
            url?.let { Release(o.getString("tag_name").removePrefix("v"), o.optString("body", ""), it, size) }
        }
    } catch (e: Exception) {
        Log.w(TAG, "update check failed: ${e.message}"); null
    }

    /** Numeric compare of dotted versions: 1.10.0 > 1.9.3. */
    fun isNewer(candidate: String, current: String): Boolean {
        val a = candidate.split('.', '-').map { it.toIntOrNull() ?: 0 }
        val b = current.split('.', '-').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }
}
