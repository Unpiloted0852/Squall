package dev.squall

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import dev.squall.data.Alert
import dev.squall.data.AlertFeed
import dev.squall.data.DwdFeed
import dev.squall.data.MeteoAlarmFeed
import dev.squall.data.Net
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Watches the NWS for warnings that cover the phone's location and raises a loud notification,
 * with the two-tone attention signal, when a new one appears.
 */
class WarningService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lm by lazy { getSystemService(LOCATION_SERVICE) as LocationManager }
    private val nm by lazy { getSystemService(NotificationManager::class.java) }
    private val prefs by lazy { getSharedPreferences("squall", MODE_PRIVATE) }
    private var wake: PowerManager.WakeLock? = null
    @Volatile private var last: Location? = null
    private val listener = LocationListener { onLocation(it) }
    private var started = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // After startForegroundService() Android kills the whole app unless startForeground() follows
        // within a few seconds, so it comes first on every path, stops included.
        val foreground = goForeground()
        if (intent?.action == ACTION_STOP) {
            prefs.edit().putBoolean(PREF, false).apply()
            return quit()
        }
        // Without location, or when Android won't run a location service from the background,
        // stop for now; the app starts it again when opened.
        if (!foreground || !hasLocation()) return quit()
        Clock.init(this)
        if (!started) {
            started = true
            wake = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Squall:warnings").apply { setReferenceCounted(false); acquire() }
            startLocation()
            scope.launch { loop() }
        }
        return START_STICKY
    }

    /** Tries to show the watch notification as a location service; true if that worked. */
    private fun goForeground(): Boolean {
        createChannels(this)
        val n = watchNotification()
        try {
            startForeground(ID_WATCH, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            return true
        } catch (e: Exception) {
            // Missing location access, or a start from the background: Android 14+ refuses the location type.
            Log.w("Squall", "warning watch: ${e.message}")
        }
        // Still answer startForegroundService(), with a type that needs no permission, then quit.
        if (Build.VERSION.SDK_INT >= 34) {
            runCatching { startForeground(ID_WATCH, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE) }
                .onFailure { Log.w("Squall", "warning watch fallback: ${it.message}") }
        }
        return false
    }

    private fun quit(): Int {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        lm.removeUpdates(listener)
        wake?.release()
        super.onDestroy()
    }

    private fun hasLocation() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun startLocation() {
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
            runCatching { lm.getLastKnownLocation(p)?.let { onLocation(it) } }
        }
        for (p in listOf(LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
            runCatching { if (lm.isProviderEnabled(p)) lm.requestLocationUpdates(p, 120_000L, 250f, listener, mainLooper) }
        }
    }

    private fun onLocation(l: Location) {
        val cur = last
        if (cur == null || l.time >= cur.time) last = l
    }

    private suspend fun loop() {
        while (scope.isActive) {
            runCatching { check() }.onFailure { Log.w("Squall", "warning check: ${it.message}") }
            delay(POLL_MS)
        }
    }

    private suspend fun check() {
        val loc = last ?: return
        if (DwdFeed.covers(loc.latitude, loc.longitude)) return checkEurope(loc, DwdFeed.current(), "dwd")
        if (MeteoAlarmFeed.near(loc.latitude, loc.longitude)) return checkEurope(loc, MeteoAlarmFeed.current(this, listOf(loc.latitude to loc.longitude)), "ma")
        val url = "https://api.weather.gov/alerts/active?status=actual&message_type=alert,update&point=" +
            "%.4f,%.4f".format(Locale.US, loc.latitude, loc.longitude) +
            "&event=" + AlertFeed.events.joinToString(",") { URLEncoder.encode(it, "UTF-8") }
        val body = Net.text(url, mapOf("User-Agent" to AlertFeed.USER_AGENT, "Accept" to "application/geo+json"))
        val feats = JSONObject(body).optJSONArray("features") ?: return
        val now = System.currentTimeMillis()
        val seen = loadSeen(now)
        val want = AlertPrefs.read(prefs)
        var changed = false
        for (i in 0 until feats.length()) {
            val p = feats.getJSONObject(i).getJSONObject("properties")
            val params = p.optJSONObject("parameters")
            fun param(n: String) = params?.optJSONArray(n)?.optString(0)?.takeIf { it.isNotBlank() }
            val vtec = param("VTEC")
            val action = vtec?.split('.')?.getOrNull(1)
            if (action == "CAN" || action == "EXP") continue
            val event = p.optString("event")
            // A kind the user turned off isn't marked seen, so turning it back on alerts for it.
            if (!want.wants(AlertKind.of(event, null), 0)) continue
            // One alert per warning, however many follow-up statements it gets.
            val key = vtec?.split('.')?.let { if (it.size > 6) "${it[2]}.${it[3]}.${it[4]}.${it[5]}" else null } ?: p.optString("id")
            val exp = parseTime(p.optString("ends").takeIf { it != "null" && it.isNotBlank() } ?: p.optString("expires"))
            if (exp in 1 until now) continue
            if (key in seen) continue
            seen[key] = if (exp > 0) exp else now + 6 * 3600_000L
            changed = true
            val details = listOfNotNull(
                param("tornadoDetection")?.let { "Tornado ${it.lowercase()}" },
                param("tornadoDamageThreat")?.let { "${it.lowercase().replaceFirstChar(Char::titlecase)} damage threat" },
                param("thunderstormDamageThreat")?.let { "${it.lowercase().replaceFirstChar(Char::titlecase)} damage threat" },
                param("flashFloodDamageThreat")?.let { "${it.lowercase().replaceFirstChar(Char::titlecase)} damage threat" },
                param("maxHailSize")?.let { "Hail $it in" },
                param("maxWindGust")?.let { "Wind $it" },
            )
            val until = if (exp > 0) "Until " + Clock.time(exp) else null
            val line = listOfNotNull(until, details.joinToString(" · ").takeIf { it.isNotEmpty() }).joinToString(" · ")
            val desc = p.optString("description").replace(Regex("\\s*\n\\s*"), " ").trim()
            notifyWarning(key.hashCode(), event, line.ifEmpty { p.optString("headline") }, listOf(line, desc).filter { it.isNotBlank() }.joinToString("\n\n"))
        }
        if (changed || seen.size != prefs.getStringSet(SEEN, emptySet())!!.size) saveSeen(seen)
    }

    /**
     * Europe: DWD (Germany) or MeteoAlarm warnings covering the location, of the kinds and levels the
     * user chose. MeteoAlarm's lists only summarise, so the full text is fetched for the notification.
     */
    private suspend fun checkEurope(loc: Location, list: List<Alert>, prefix: String) {
        val now = System.currentTimeMillis()
        val seen = loadSeen(now)
        var changed = false
        val want = AlertPrefs.read(prefs)
        for (a in alertsAt(list, loc.latitude, loc.longitude)) {
            if (!want.wants(a)) continue
            // One alert per kind and level, however often it's reissued; a higher level alerts again.
            val key = "$prefix.${a.group}.${a.level}"
            if (key in seen) continue
            seen[key] = if (a.expiresMs > now) a.expiresMs else now + 6 * 3600_000L
            changed = true
            val until = if (a.expiresMs > 0) "Until " + Clock.time(a.expiresMs) else null
            val line = listOfNotNull(until, a.tags.take(if (a.detailUrl != null) 3 else 2).joinToString(" · ").takeIf { it.isNotEmpty() }).joinToString(" · ")
            val full = MeteoAlarmFeed.detail(a)
            val desc = (full?.description?.takeIf { it.isNotBlank() } ?: a.description).replace(Regex("\\s*\n\\s*"), " ").trim() +
                (if (a.detailUrl != null) "\n\nSource: " + listOfNotNull(full?.sender?.takeIf { it.isNotBlank() }, MeteoAlarmFeed.CREDIT).joinToString(" via ") +
                    " · meteoalarm.org" else "")
            notifyWarning(key.hashCode(), a.event, line.ifEmpty { a.headline }, listOf(line, desc).filter { it.isNotBlank() }.joinToString("\n\n"))
        }
        if (changed || seen.size != prefs.getStringSet(SEEN, emptySet())!!.size) saveSeen(seen)
    }

    private fun notifyWarning(id: Int, title: String, text: String, big: String) {
        val n = Notification.Builder(this, if (prefs.getBoolean(PREF_LOUD, false)) CH_ALERT_LOUD else CH_ALERT)
            .setSmallIcon(R.drawable.ic_launcher_fg)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(big))
            .setCategory(Notification.CATEGORY_ALARM)
            .setColor(0xFFFF2B2B.toInt())
            .setAutoCancel(true)
            .setContentIntent(openApp(this))
            .build()
        nm.notify(id, n)
    }

    private fun watchNotification(): Notification {
        val stop = PendingIntent.getService(this, 1, Intent(this, WarningService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CH_WATCH)
            .setSmallIcon(R.drawable.ic_launcher_fg)
            .setContentTitle("Watching for warnings")
            .setContentText("Checking for warnings at your location")
            .setContentIntent(openApp(this))
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .setOngoing(true)
            .build()
    }

    private fun loadSeen(now: Long): MutableMap<String, Long> {
        val out = HashMap<String, Long>()
        for (s in prefs.getStringSet(SEEN, emptySet())!!) {
            val i = s.lastIndexOf('|')
            val exp = s.substring(i + 1).toLongOrNull() ?: continue
            if (exp > now) out[s.substring(0, i)] = exp
        }
        return out
    }

    private fun saveSeen(m: Map<String, Long>) =
        prefs.edit().putStringSet(SEEN, m.map { "${it.key}|${it.value}" }.toSet()).apply()

    private fun parseTime(s: String): Long = runCatching {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).parse(s)!!.time
    }.getOrDefault(0L)

    companion object {
        const val PREF = "alertWatch"
        private const val SEEN = "alertWatchSeen"
        private const val ACTION_STOP = "dev.squall.STOP_WARNINGS"
        private const val CH_WATCH = "watch"
        private const val CH_ALERT = "warning_alerts_ringer"
        private const val CH_ALERT_LOUD = "warning_alerts_alarm"
        const val PREF_LOUD = "alertLoud"
        private const val ID_WATCH = 7001
        private const val POLL_MS = 60_000L

        fun start(ctx: Context) {
            runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, WarningService::class.java)) }
                .onFailure { Log.w("Squall", "warning watch start: ${it.message}") }
        }

        fun stop(ctx: Context) {
            // stopService() right after start() can kill the service before it calls startForeground(),
            // which crashes the app; queuing a stop behind the start lets the start finish first.
            runCatching { ctx.startService(Intent(ctx, WarningService::class.java).setAction(ACTION_STOP)) }
                .onFailure { ctx.stopService(Intent(ctx, WarningService::class.java)) }
        }

        private fun openApp(ctx: Context) = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )

        fun createChannels(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CH_WATCH, "Warning watch", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Shown while Squall watches for warnings at your location"
                setShowBadge(false)
            })
            // Channel sound settings can't change after creation, so the old alarm-volume channel is retired.
            nm.deleteNotificationChannel("warning_alerts")
            val tone = Uri.parse("${ContentResolver.SCHEME_ANDROID_RESOURCE}://${ctx.packageName}/${R.raw.alert_tone}")
            fun channel(id: String, name: String, desc: String, usage: Int) =
                NotificationChannel(id, name, NotificationManager.IMPORTANCE_HIGH).apply {
                    description = desc
                    setSound(tone, AudioAttributes.Builder().setUsage(usage).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 2000, 500, 1000, 500, 1000)
                    enableLights(true)
                    lightColor = 0xFFFF2B2B.toInt()
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
            nm.createNotificationChannel(channel(CH_ALERT, "Warnings at your location",
                "Warnings covering where you are. Follows your ringer and notification volume", AudioAttributes.USAGE_NOTIFICATION_EVENT))
            nm.createNotificationChannel(channel(CH_ALERT_LOUD, "Warnings at your location (ring on silent)",
                "Used when \"Ring even on silent\" is on. Plays at alarm volume", AudioAttributes.USAGE_ALARM))
        }
    }
}
