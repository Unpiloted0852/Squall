package dev.squall

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import androidx.core.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import androidx.core.content.edit
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbPairingRequiredException
import io.github.muntashirakon.adb.android.AdbMdns
import org.bouncycastle.asn1.x500.X500Name
import org.conscrypt.Conscrypt
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.net.InetAddress
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Security
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Keeps Squall on the car screen.
 *
 * Android Auto only lists Car App Library apps on a real car when the install record names Google
 * Play as the installer, and Android only lets a privileged caller set that. Wireless debugging is
 * such a caller: Squall pairs with the phone's own wireless debugging once (a 6-digit code), and from
 * then on hands each update to Android's installer screen through it, with Play named as installer.
 * Nothing leaves the phone: the connection is to the phone itself.
 */
object CarAccess {
    private const val TAG = "CarAccess"
    const val SUPPORTED = true

    private const val PLAY = "com.android.vending"
    private const val CH_SETUP = "car_setup"
    private const val NOTIFY_ID = 7301
    private const val KEY_CODE = "code"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("squall", Context.MODE_PRIVATE)

    /** True when Android Auto will list Squall on a real car (judged from the install record). */
    fun carReady(ctx: Context): Boolean = try {
        val s = ctx.packageManager.getInstallSourceInfo(ctx.packageName)
        val initiator = s.initiatingPackageName
        when {
            initiator == PLAY -> true
            s.installingPackageName != PLAY -> false
            initiator == null -> true // hidden from us; the installer is Play, which is what counts most
            else -> initiator.endsWith(".packageinstaller")
        }
    } catch (e: Exception) { false }

    fun paired(ctx: Context) = prefs(ctx).getBoolean("adb_paired", false)

    fun developerOptionsOn(ctx: Context) =
        Settings.Global.getInt(ctx.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1

    fun onWifi(ctx: Context): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        return cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }

    /** Opens Developer options with the Wireless debugging row highlighted (where the phone supports it). */
    fun openWirelessDebugging(ctx: Context) {
        val args = android.os.Bundle().apply { putString(":settings:fragment_args_key", "toggle_adb_wireless") }
        val i = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            .putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
            .putExtra(":settings:show_fragment_args", args)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { ctx.startActivity(i) }.onFailure { runCatching { ctx.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
    }

    fun openAboutPhone(ctx: Context) {
        runCatching { ctx.startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    // ------------------------------------------------------------------ pairing

    /**
     * Posts a notification with a reply box for the pairing code, then opens Wireless debugging.
     * The pairing code screen closes if you leave Settings, so the code is typed into the notification.
     */
    fun startPairing(ctx: Context) {
        val app = ctx.applicationContext
        notify(app, "Type the pairing code here",
            "In Wireless debugging, tap \"Pair device with pairing code\", then reply here with the 6-digit code.",
            withReply = true)
        Discovery.start(app, AdbMdns.SERVICE_TYPE_TLS_PAIRING)
        openWirelessDebugging(app)
    }

    /** Receives the pairing code typed into the notification. */
    class PairReceiver : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_CODE)?.toString()
                ?.filter { it.isDigit() }.orEmpty()
            val app = ctx.applicationContext
            if (code.length != 6) {
                notify(app, "That code wasn't 6 digits", "Reply again with the 6-digit pairing code.", withReply = true)
                return
            }
            notify(app, "Pairing…", "Connecting to wireless debugging on this phone.", withReply = false)
            val pending = goAsync()
            Thread {
                try {
                    val result = pairAndFix(app, code)
                    notify(app, result.first, result.second, withReply = !paired(app))
                } finally { pending.finish() }
            }.start()
        }
    }

    /** Pairs, then reinstalls Squall with Play named as installer. Returns a title and message for the user. */
    private fun pairAndFix(ctx: Context, code: String): Pair<String, String> {
        val port = Discovery.await(ctx, AdbMdns.SERVICE_TYPE_TLS_PAIRING, 10_000)
            ?: return "Pairing screen not found" to
                "Keep the \"Pair device with pairing code\" window open, then reply with the code it shows."
        try {
            Adb.get(ctx).pair("127.0.0.1", port, code)
        } catch (e: Throwable) {
            Log.w(TAG, "pairing failed", e)
            return "Pairing didn't work" to "The code may have changed. Reply with the code that's showing now."
        }
        prefs(ctx).edit { putBoolean("adb_paired", true) }
        Discovery.stop()
        return try {
            fixNow(ctx)
            "Squall is paired" to "Tap Install (or Update) on the screen that opened. Squall will then show in Android Auto."
        } catch (e: Exception) {
            Log.w(TAG, "fix after pairing failed", e)
            "Squall is paired" to "Go back to Squall and tap \"Fix car access\"."
        }
    }

    // ------------------------------------------------------------------ installing

    /** Reinstalls the APK that's installed now, so the install record names Play. Blocking. */
    fun fixNow(ctx: Context) {
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        val apk = File(dir, "squall-current.apk")
        File(ctx.applicationInfo.sourceDir).copyTo(apk, overwrite = true)
        install(ctx, apk)
    }

    /**
     * Opens Android's installer screen for [apk] through wireless debugging, with Play named as the
     * installer. Turns wireless debugging on for the moment if Squall is allowed to, and off again after.
     * Blocking; throws if wireless debugging can't be reached.
     */
    fun install(ctx: Context, apk: File) {
        val cr = ctx.contentResolver
        val canToggle = canWriteSettings(ctx)
        val wasOn = Settings.Global.getInt(cr, "adb_wifi_enabled", 0) == 1
        if (!wasOn && canToggle) runCatching { Settings.Global.putInt(cr, "adb_wifi_enabled", 1) }
        var adb: Adb? = null
        try {
            adb = Adb.get(ctx)
            if (!adb.isConnected) {
                val port = Discovery.await(ctx, AdbMdns.SERVICE_TYPE_TLS_CONNECT, 15_000)
                    ?: throw IllegalStateException("wireless debugging isn't on")
                val ok = try { adb.connect("127.0.0.1", port) } catch (e: AdbPairingRequiredException) { false }
                    catch (e: javax.net.ssl.SSLException) { false }
                if (!ok) {
                    // Android forgot the pairing (it does after 7 days unless told to keep it).
                    prefs(ctx).edit { putBoolean("adb_paired", false) }
                    throw PairingLost()
                }
            }
            // Lets Squall switch wireless debugging on by itself next time.
            if (!canToggle) shell(adb, "pm grant ${ctx.packageName} android.permission.WRITE_SECURE_SETTINGS")
            if (keepPaired(ctx)) applyKeepPaired(ctx, adb)

            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.updates", apk)
            val probe = Intent(Intent.ACTION_INSTALL_PACKAGE).setDataAndType(uri, "application/vnd.android.package-archive")
            val installer = ctx.packageManager.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
                ?: throw IllegalStateException("no installer screen on this phone")
            ctx.grantUriPermission(installer.packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val out = shell(adb,
                "am start -a android.intent.action.INSTALL_PACKAGE -d '$uri' -t application/vnd.android.package-archive " +
                    "--es android.intent.extra.INSTALLER_PACKAGE_NAME $PLAY --ez android.intent.extra.NOT_UNKNOWN_SOURCE true " +
                    "-f 0x10000000 -n ${installer.packageName}/${installer.name}")
            if (out.contains("Error")) throw IllegalStateException(out.trim())
        } finally {
            if (!wasOn && canToggle) runCatching { switchWirelessOff(ctx, adb) }
            runCatching { adb?.disconnect() }
        }
    }

    /** Thrown when wireless debugging no longer knows Squall: the user has to pair again. */
    class PairingLost : Exception("Android forgot the wireless debugging pairing")

    private fun canWriteSettings(ctx: Context) =
        ctx.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED

    /**
     * Turns wireless debugging back off, but only while USB debugging is on. With both off Android stops
     * adbd, and with it anything other apps run through it. The shell reads the true
     * value where it can; some phones hide USB debugging's setting from apps.
     */
    private fun switchWirelessOff(ctx: Context, adb: Adb?) {
        val usb = if (adb?.isConnected == true) runCatching { shell(adb, "settings get global adb_enabled").trim() }.getOrNull()
            else null
        val usbOn = (usb ?: Settings.Global.getInt(ctx.contentResolver, "adb_enabled", 0).toString()) == "1"
        if (usbOn) Settings.Global.putInt(ctx.contentResolver, "adb_wifi_enabled", 0)
        else Log.i(TAG, "leaving wireless debugging on: USB debugging is off, and turning both off would stop adbd")
    }

    // ------------------------------------------------------------------ keep paired

    private const val TIMEOUT = "adb_allowed_connection_time"

    /** Android forgets wireless debugging pairings 7 days after they're made unless this is on. */
    fun keepPaired(ctx: Context) = prefs(ctx).getBoolean("keep_paired", true)

    /** True when Android's pairing timeout is off (whoever turned it off). */
    fun pairingKept(ctx: Context) = Settings.Global.getLong(ctx.contentResolver, TIMEOUT, 604_800_000L) == 0L

    /** Turns the timeout off now if Squall may (it can once paired); otherwise at the next pairing or update. */
    fun setKeepPaired(ctx: Context, on: Boolean) {
        prefs(ctx).edit { putBoolean("keep_paired", on) }
        if (!canWriteSettings(ctx)) return
        runCatching { if (on) applyKeepPaired(ctx, null) else giveBackTimeout(ctx) }
            .onFailure { Log.w(TAG, "couldn't change the pairing timeout", it) }
    }

    /** Timeout off, remembering what it was so turning the option off can put it back. */
    private fun applyKeepPaired(ctx: Context, adb: Adb?) {
        val cr = ctx.contentResolver
        val current = Settings.Global.getString(cr, TIMEOUT)
        if (current == "0") return
        prefs(ctx).edit { putString("timeout_before", current ?: "default") }
        if (canWriteSettings(ctx)) Settings.Global.putLong(cr, TIMEOUT, 0)
        else if (adb != null) shell(adb, "settings put global $TIMEOUT 0")
    }

    /** Puts back what Squall found, if Squall was the one that turned it off and it's still off. */
    private fun giveBackTimeout(ctx: Context) {
        val before = prefs(ctx).getString("timeout_before", null) ?: return
        val cr = ctx.contentResolver
        if (Settings.Global.getString(cr, TIMEOUT) == "0") {
            if (before == "default") Settings.Global.putLong(cr, TIMEOUT, 604_800_000L)
            else Settings.Global.putString(cr, TIMEOUT, before)
        }
        prefs(ctx).edit { remove("timeout_before") }
    }

    /** Runs a shell command and returns its output. libadb reports the end of output as "Stream closed". */
    private fun shell(adb: AbsAdbConnectionManager, cmd: String): String {
        val out = java.io.ByteArrayOutputStream()
        adb.openStream("shell:$cmd").use { s ->
            val input = s.openInputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = try { input.read(buf) } catch (e: java.io.IOException) { if (s.isClosed) -1 else throw e }
                if (n < 0) break
                out.write(buf, 0, n)
            }
        }
        return out.toString(Charsets.UTF_8.name()).also { Log.i(TAG, "$ $cmd\n$it") }
    }

    // ------------------------------------------------------------------ notification

    private fun notify(ctx: Context, title: String, text: String, withReply: Boolean) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_SETUP, "Car setup", NotificationManager.IMPORTANCE_HIGH))
        val b = NotificationCompat.Builder(ctx, CH_SETUP)
            .setSmallIcon(R.drawable.ic_launcher_fg)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOnlyAlertOnce(false)
            .setAutoCancel(!withReply)
        if (withReply) {
            val pi = PendingIntent.getBroadcast(ctx, 0, Intent(ctx, PairReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
            val input = RemoteInput.Builder(KEY_CODE).setLabel("6-digit code").build()
            b.addAction(NotificationCompat.Action.Builder(0, "Enter code", pi).addRemoteInput(input).build())
        }
        runCatching { nm.notify(NOTIFY_ID, b.build()) }
    }

    // ------------------------------------------------------------------ mDNS

    /** Finds wireless debugging's ports on this phone (they change every time it's turned on). */
    private object Discovery {
        private var mdns: AdbMdns? = null
        private var type: String? = null
        @Volatile private var port = -1
        private var latch = CountDownLatch(1)

        @Synchronized fun start(ctx: Context, serviceType: String) {
            if (type == serviceType && mdns?.isRunning == true) return
            stop()
            type = serviceType; port = -1; latch = CountDownLatch(1)
            mdns = AdbMdns(ctx, serviceType) { host: InetAddress?, p: Int ->
                if (host != null && p > 0) { port = p; latch.countDown() }
            }.also { it.start() }
        }

        @Synchronized fun stop() { runCatching { mdns?.stop() }; mdns = null; type = null }

        fun await(ctx: Context, serviceType: String, timeoutMs: Long): Int? {
            start(ctx, serviceType)
            val l = synchronized(this) { latch }
            l.await(timeoutMs, TimeUnit.MILLISECONDS)
            return port.takeIf { it > 0 }.also { if (serviceType == AdbMdns.SERVICE_TYPE_TLS_CONNECT) stop() }
        }
    }

    // ------------------------------------------------------------------ adb client

    /** Squall's adb identity: an RSA key and certificate kept in app storage, made on first use. */
    private class Adb(ctx: Context) : AbsAdbConnectionManager() {
        private val key: PrivateKey
        private val cert: Certificate

        init {
            setApi(Build.VERSION.SDK_INT)
            val dir = File(ctx.filesDir, "adb").apply { mkdirs() }
            val keyFile = File(dir, "key.der"); val certFile = File(dir, "cert.der")
            if (keyFile.exists() && certFile.exists()) {
                key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                cert = certFile.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
            } else {
                val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
                val name = X500Name("CN=Squall Radar")
                val now = System.currentTimeMillis()
                val holder = JcaX509v3CertificateBuilder(name, BigInteger.valueOf(now), Date(now - 86_400_000L),
                    Date(now + 30L * 365 * 86_400_000L), name, kp.public)
                    .build(JcaContentSignerBuilder("SHA256withRSA").build(kp.private))
                key = kp.private
                cert = JcaX509CertificateConverter().getCertificate(holder)
                keyFile.writeBytes(key.encoded); certFile.writeBytes(cert.encoded)
            }
        }

        override fun getPrivateKey() = key
        override fun getCertificate() = cert
        override fun getDeviceName() = "Squall Radar"

        companion object {
            @Volatile private var instance: Adb? = null
            fun get(ctx: Context): Adb = instance ?: synchronized(this) {
                instance ?: run {
                    // Pairing needs a TLS call Android hides from apps, so Squall brings its own TLS library.
                    Security.insertProviderAt(Conscrypt.newProvider(), 1)
                    Adb(ctx.applicationContext).also { instance = it }
                }
            }
        }
    }
}
