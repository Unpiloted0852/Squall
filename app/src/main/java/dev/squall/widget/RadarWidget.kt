package dev.squall.widget

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.squall.Clock
import dev.squall.MainActivity
import dev.squall.R
import dev.squall.Units
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/** The home screen widget: the nearest radar around a place, and what matters most there. */
class RadarWidget : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        WidgetScheduler.ensurePeriodic(ctx)
        WidgetScheduler.now(ctx)
    }

    override fun onAppWidgetOptionsChanged(ctx: Context, mgr: AppWidgetManager, id: Int, options: Bundle) {
        // Resized: draw the map again at the new size.
        WidgetScheduler.now(ctx)
    }

    override fun onDeleted(ctx: Context, ids: IntArray) { ids.forEach { WidgetPlaces.remove(ctx, it) } }

    override fun onDisabled(ctx: Context) = WidgetScheduler.cancelAll(ctx)

    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == ACTION_REFRESH) {
            val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            if (id != AppWidgetManager.INVALID_APPWIDGET_ID) {
                AppWidgetManager.getInstance(ctx).partiallyUpdateAppWidget(id, RemoteViews(ctx.packageName, R.layout.widget_radar).apply {
                    setTextViewText(R.id.w_stamp, "Updating…")
                })
            }
            WidgetScheduler.now(ctx)
            return
        }
        super.onReceive(ctx, intent)
    }

    companion object {
        const val ACTION_REFRESH = "dev.squall.widget.REFRESH"

        fun ids(ctx: Context): IntArray =
            AppWidgetManager.getInstance(ctx).getAppWidgetIds(ComponentName(ctx, RadarWidget::class.java))
    }
}

/** When the widgets refresh: every 15 minutes, and every 5 while a warning or watch is in force at one. */
object WidgetScheduler {
    private const val NOW = "widget-now"
    private const val SOON = "widget-soon"
    private const val PERIODIC = "widget-periodic"
    private fun online() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun now(ctx: Context) {
        WorkManager.getInstance(ctx).enqueueUniqueWork(
            NOW, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<WidgetWorker>().setConstraints(online()).build(),
        )
    }

    fun ensurePeriodic(ctx: Context) {
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
            PERIODIC, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<WidgetWorker>(15, TimeUnit.MINUTES).setConstraints(online()).build(),
        )
    }

    /** After a refresh: come back in 5 minutes while something is in force, otherwise wait for the regular one. */
    fun afterRefresh(ctx: Context, active: Boolean) {
        val wm = WorkManager.getInstance(ctx)
        if (active) wm.enqueueUniqueWork(
            SOON, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<WidgetWorker>().setInitialDelay(5, TimeUnit.MINUTES).setConstraints(online()).build(),
        ) else wm.cancelUniqueWork(SOON)
    }

    fun cancelAll(ctx: Context) {
        val wm = WorkManager.getInstance(ctx)
        wm.cancelUniqueWork(NOW); wm.cancelUniqueWork(SOON); wm.cancelUniqueWork(PERIODIC)
    }
}

class WidgetWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        Clock.init(ctx); Units.init(ctx); MainActivity.initFeeds(ctx)
        val mgr = AppWidgetManager.getInstance(ctx)
        val ids = RadarWidget.ids(ctx)
        if (ids.isEmpty()) { WidgetScheduler.cancelAll(ctx); return Result.success() }
        WidgetScheduler.ensurePeriodic(ctx)
        var active = false
        for (id in ids) {
            active = runCatching { withTimeout(60_000) { WidgetUpdater.update(ctx, mgr, id) } }
                .onFailure { Log.w("Squall", "widget $id: ${it.message}"); WidgetUpdater.showFailed(ctx, mgr, id) }
                .getOrDefault(false) || active
        }
        WidgetScheduler.afterRefresh(ctx, active)
        return Result.success()
    }
}

object WidgetUpdater {
    /** Redraws widget [id]; true when a warning or watch is in force at its place. */
    suspend fun update(ctx: Context, mgr: AppWidgetManager, id: Int): Boolean {
        val cfg = WidgetPlaces.get(ctx, id)
        if (cfg == null) { mgr.updateAppWidget(id, setupViews(ctx, id)); return false }
        val loc = if (cfg.here) (WidgetPlaces.currentLocation(ctx)?.also { WidgetPlaces.noteFix(ctx, it) } ?: WidgetPlaces.lastFix(ctx)) else cfg.lat to cfg.lon
        if (loc == null) {
            mgr.updateAppWidget(id, setupViews(ctx, id, "Location not available yet. Open Squall once, or pick a place."))
            return false
        }

        val (wDp, hDp) = sizeDp(mgr, id)
        val density = ctx.resources.displayMetrics.density
        val infoDp = 46
        val wPx = (wDp * density).toInt(); val hPx = ((hDp - infoDp).coerceAtLeast(60) * density).toInt()
        val (w, h) = WidgetSnapshot.clampSize(wPx, hPx)
        val snap = WidgetSnapshot.make(ctx, loc.first, loc.second, w, h, density * w / wPx, cfg.spanKm)
        mgr.updateAppWidget(id, views(ctx, id, snap, if (cfg.here) null else cfg.name, loc, w.toFloat() / wPx))
        // Warnings and watches bring faster refreshes; the outlook alone doesn't.
        // DWD's lowest level (frost, light snow and the like) can stand for days; it keeps the usual pace.
        // MeteoAlarm's warnings may not be shown more than 10 minutes old, whatever their level.
        return snap.hazards.any { h -> val a = h.ref as? dev.squall.data.Alert
            h.rank >= 60 && (a?.level != 1 || a.source?.startsWith(dev.squall.data.MeteoAlarmFeed.CREDIT) == true) }
    }

    /** The widget's views for [snap]; [placeName] is null when following your location. */
    fun views(ctx: Context, id: Int, snap: Snapshot, placeName: String?, loc: Pair<Double, Double>, pxScale: Float = 1f): RemoteViews {
        val v = RemoteViews(ctx.packageName, R.layout.widget_radar)
        // The home screen may apply these over the views it already has, so set everything.
        v.setImageViewBitmap(R.id.w_map, roundTop(snap.map, cornerPx(ctx) * pxScale))
        v.setViewVisibility(R.id.w_status, View.GONE)
        v.setViewVisibility(R.id.w_stamp, View.VISIBLE)
        val place = placeName?.let { it.substringBefore(',') + " · " } ?: ""
        v.setTextViewText(R.id.w_stamp, place + (snap.site?.let { s ->
            s.icao + (snap.frameTimeMs?.let { " · " + Clock.time(it, withZone = false) } ?: " · no data")
        } ?: "No radar nearby"))

        val top = snap.hazards.firstOrNull()
        if (top != null) {
            v.setInt(R.id.w_color, "setColorFilter", top.color or 0xFF000000.toInt())
            v.setTextViewText(R.id.w_title, top.name)
            v.setTextViewText(R.id.w_until, if (top.untilMs > 0) "until " + Clock.timeSoon(top.untilMs) else "")
            val more = snap.hazards.size - 1
            val parts = listOfNotNull(top.detail, snap.storm, if (more > 0) "+$more more" else null)
            v.setTextViewText(R.id.w_detail, parts.joinToString(" · ").ifEmpty { "In force at this location" })
        } else {
            v.setInt(R.id.w_color, "setColorFilter", 0xFF2DD4BF.toInt())
            v.setTextViewText(R.id.w_title, "No warnings or watches")
            v.setTextViewText(R.id.w_until, "")
            v.setTextViewText(R.id.w_detail, snap.storm ?: "Updated " + Clock.time(System.currentTimeMillis(), withZone = false))
        }
        clicks(ctx, v, id, loc)
        return v
    }

    /** The widget's corner radius: the system's on Android 12 and later. */
    fun cornerPx(ctx: Context): Float =
        if (Build.VERSION.SDK_INT >= 31) ctx.resources.getDimension(android.R.dimen.system_app_widget_background_radius)
        else 18 * ctx.resources.displayMetrics.density

    /** Rounds the map's top corners to match the widget's, for home screens that don't clip to them. */
    private fun roundTop(src: android.graphics.Bitmap, r: Float): android.graphics.Bitmap {
        val out = android.graphics.Bitmap.createBitmap(src.width, src.height, android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(out)
        val path = android.graphics.Path().apply {
            addRoundRect(0f, 0f, src.width.toFloat(), src.height.toFloat(), floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f), android.graphics.Path.Direction.CW)
        }
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { shader = android.graphics.BitmapShader(src, android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP) }
        c.drawPath(path, paint)
        src.recycle()
        return out
    }

    fun showFailed(ctx: Context, mgr: AppWidgetManager, id: Int) {
        mgr.partiallyUpdateAppWidget(id, RemoteViews(ctx.packageName, R.layout.widget_radar).apply {
            setTextViewText(R.id.w_stamp, "Couldn't update · tap ↻ to retry")
        })
    }

    private fun setupViews(ctx: Context, id: Int, msg: String = "Tap to choose a place"): RemoteViews =
        RemoteViews(ctx.packageName, R.layout.widget_radar).apply {
            setViewVisibility(R.id.w_status, View.VISIBLE)
            setImageViewBitmap(R.id.w_map, android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888))
            setTextViewText(R.id.w_status, msg)
            setTextViewText(R.id.w_title, "Squall Radar")
            setTextViewText(R.id.w_detail, "")
            setViewVisibility(R.id.w_stamp, View.GONE)
            val cfg = Intent(ctx, WidgetConfigActivity::class.java)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            setOnClickPendingIntent(android.R.id.background, PendingIntent.getActivity(ctx, id, cfg, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            setOnClickPendingIntent(R.id.w_refresh, refreshIntent(ctx, id))
        }

    private fun clicks(ctx: Context, v: RemoteViews, id: Int, loc: Pair<Double, Double>) {
        val open = Intent(ctx, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_LAT, loc.first).putExtra(MainActivity.EXTRA_LON, loc.second)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        v.setOnClickPendingIntent(android.R.id.background, PendingIntent.getActivity(ctx, id, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        v.setOnClickPendingIntent(R.id.w_refresh, refreshIntent(ctx, id))
    }

    private fun refreshIntent(ctx: Context, id: Int): PendingIntent {
        val i = Intent(ctx, RadarWidget::class.java).setAction(RadarWidget.ACTION_REFRESH).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
        return PendingIntent.getBroadcast(ctx, id, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /** The widget's size in dp, as laid out in the current orientation. */
    private fun sizeDp(mgr: AppWidgetManager, id: Int): Pair<Int, Int> {
        val o = mgr.getAppWidgetOptions(id)
        val land = android.content.res.Resources.getSystem().configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val w = if (land) o.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH) else o.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH)
        val h = if (land) o.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT) else o.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT)
        return (if (w > 0) w else 250) to (if (h > 0) h else 180)
    }
}

/** Each widget's place: where you are, or a place chosen when it was added. */
object WidgetPlaces {
    class Config(val here: Boolean, val lat: Double, val lon: Double, val name: String, val spanKm: Int)

    /** How much the map shows, in km across. */
    const val SPAN_STATE = 500
    const val SPAN_COUNTY = 150
    const val SPAN_CITY = 40

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("widgets", Context.MODE_PRIVATE)

    fun get(ctx: Context, id: Int): Config? {
        val p = prefs(ctx)
        val mode = p.getString("$id.mode", null) ?: return null
        return Config(mode == "here", p.getFloat("$id.lat", 0f).toDouble(), p.getFloat("$id.lon", 0f).toDouble(), p.getString("$id.name", "") ?: "", p.getInt("$id.span", SPAN_COUNTY))
    }

    fun setHere(ctx: Context, id: Int, spanKm: Int) = prefs(ctx).edit().putString("$id.mode", "here").putInt("$id.span", spanKm).apply()

    fun setPlace(ctx: Context, id: Int, lat: Double, lon: Double, name: String, spanKm: Int) =
        prefs(ctx).edit().putString("$id.mode", "place").putInt("$id.span", spanKm).putFloat("$id.lat", lat.toFloat()).putFloat("$id.lon", lon.toFloat()).putString("$id.name", name).apply()

    /** The last fix seen, kept for when a fresh one can't be had (no access in the background). */
    fun noteFix(ctx: Context, l: Pair<Double, Double>) =
        prefs(ctx).edit().putFloat("fixLat", l.first.toFloat()).putFloat("fixLon", l.second.toFloat()).putLong("fixAt", System.currentTimeMillis()).apply()

    fun lastFix(ctx: Context): Pair<Double, Double>? = prefs(ctx).let { p ->
        if (!p.contains("fixLat")) null else p.getFloat("fixLat", 0f).toDouble() to p.getFloat("fixLon", 0f).toDouble()
    }

    fun remove(ctx: Context, id: Int) {
        val e = prefs(ctx).edit()
        listOf("mode", "lat", "lon", "name", "span").forEach { e.remove("$id.$it") }
        e.apply()
    }

    fun hasLocation(ctx: Context) =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun hasBackgroundLocation(ctx: Context) =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** A recent fix: the newest the phone already has, or a fresh one if that is over 10 minutes old. */
    @SuppressLint("MissingPermission")
    suspend fun currentLocation(ctx: Context): Pair<Double, Double>? {
        if (!hasLocation(ctx)) return null
        val lm = ctx.getSystemService(LocationManager::class.java)
        val providers = buildList {
            if (Build.VERSION.SDK_INT >= 31) add(LocationManager.FUSED_PROVIDER)
            add(LocationManager.GPS_PROVIDER); add(LocationManager.NETWORK_PROVIDER); add(LocationManager.PASSIVE_PROVIDER)
        }
        val last = providers.mapNotNull { p -> runCatching { lm.getLastKnownLocation(p) }.getOrNull() }.maxByOrNull { it.time }
        if (last != null && System.currentTimeMillis() - last.time < 10 * 60_000) return last.latitude to last.longitude
        if (Build.VERSION.SDK_INT >= 30) {
            val p = if (Build.VERSION.SDK_INT >= 31 && lm.isProviderEnabled(LocationManager.FUSED_PROVIDER)) LocationManager.FUSED_PROVIDER
            else LocationManager.NETWORK_PROVIDER
            val fresh = withTimeoutOrNull(10_000) {
                suspendCancellableCoroutine<Location?> { cont ->
                    val cancel = android.os.CancellationSignal()
                    cont.invokeOnCancellation { cancel.cancel() }
                    runCatching { lm.getCurrentLocation(p, cancel, ctx.mainExecutor) { cont.resume(it) } }.onFailure { cont.resume(null) }
                }
            }
            if (fresh != null) return fresh.latitude to fresh.longitude
        }
        return last?.let { it.latitude to it.longitude }
    }

}
