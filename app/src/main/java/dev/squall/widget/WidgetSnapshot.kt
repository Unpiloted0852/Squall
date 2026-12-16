package dev.squall.widget

import android.content.Context
import android.graphics.Bitmap
import dev.squall.AppModel
import dev.squall.Hazard
import dev.squall.alertFillsOf
import dev.squall.alertShapesOf
import dev.squall.areaShapesOf
import dev.squall.data.AlertFeed
import dev.squall.data.DwdFeed
import dev.squall.data.MeteoAlarmFeed
import dev.squall.data.RadarStatus
import dev.squall.map.Earth
import dev.squall.data.OdimFeed
import dev.squall.data.Products
import dev.squall.data.RadarFeed
import dev.squall.data.RadarFrame
import dev.squall.data.SpcFeed
import dev.squall.data.StormCell
import dev.squall.data.StormProducts
import dev.squall.data.StormSet
import dev.squall.data.international
import dev.squall.gl.MapRenderer
import dev.squall.hazardsAt
import dev.squall.map.BaseMap
import dev.squall.map.Cam
import dev.squall.map.LabelKind
import dev.squall.map.Merc
import dev.squall.map.Site
import dev.squall.map.TileManager
import dev.squall.stormLinesOf
import dev.squall.ui.OverlayPaints
import dev.squall.ui.SevereMarks
import dev.squall.ui.SiteHits
import dev.squall.ui.StormHits
import dev.squall.ui.buildMarks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/** What the widget shows: the map picture and the line about what matters most at the place. */
class Snapshot(
    val map: Bitmap,
    val site: Site?,
    val frameTimeMs: Long?,
    /** Most pressing first. */
    val hazards: List<Hazard>,
    /** The nearest storm with a forecast track, said in words; null when none is near. */
    val storm: String?,
)

/** Nearest storm with a forecast track and, if its track passes close, when. */
class StormNote(val cell: StormCell, val km: Double, val bearing: Double, val passMs: Long?)

object WidgetSnapshot {
    /** GL work for every widget goes through one thread. */
    private val glThread = Executors.newSingleThreadExecutor { r -> Thread(r, "widget-map") }.asCoroutineDispatcher()
    private var tiles: TileManager? = null

    suspend fun make(ctx: Context, lat: Double, lon: Double, wPx: Int, hPx: Int, density: Float, spanKm: Int = WidgetPlaces.SPAN_COUNTY): Snapshot = coroutineScope {
        val app = ctx.applicationContext
        val base = withContext(Dispatchers.IO) { BaseMap.load(app) }
        val tm = synchronized(this@WidgetSnapshot) { tiles ?: TileManager(app).also { tiles = it } }
        val layers = AppModel.readLayers(app.getSharedPreferences("squall", Context.MODE_PRIVATE))
            .copy(lightning = false, siteMode = 0, reports = false)

        // The nearest full NEXRAD that's working, or the nearest radar abroad.
        val down = runCatching { RadarStatus.refresh() }.getOrElse { RadarStatus.down() }
        val site = base.sites.filter { !it.tdwr && it.icao !in down }.minByOrNull { Earth.distanceKm(lat, lon, it.lat, it.lon) }
            ?.takeIf { Earth.distanceKm(lat, lon, it.lat, it.lon) < 400 }
        val nexrad = site != null && !site.international

        val frameJob = async { site?.let { runCatching { latestFrame(it) }.getOrNull() } }
        val alertsJob = async {
            val nws = async { if (nexrad || site == null) runCatching { AlertFeed.current() }.getOrDefault(emptyList()) else emptyList() }
            val dwd = async { if (DwdFeed.near(lat, lon)) runCatching { DwdFeed.current() }.getOrDefault(emptyList()) else emptyList() }
            val ma = async { runCatching { MeteoAlarmFeed.current(app, listOf(lat to lon)) }.getOrDefault(emptyList()) }
            nws.await() + dwd.await() + ma.await()
        }
        val watchesJob = async { if (nexrad && layers.watches) runCatching { SpcFeed.currentWatches() }.getOrNull() else null }
        val outlookJob = async { if (nexrad && layers.outlook) runCatching { SpcFeed.currentOutlook() }.getOrNull() else null }
        val stormsJob = async {
            if (nexrad && (layers.stormTracks || layers.stormMarkers)) runCatching { StormProducts.fetch(site!!.icao)?.first }.getOrNull() else null
        }

        val cam = camFor(lat, lon, wPx, hPx, density, spanKm)
        // Map tiles for the view, while the radar data comes in.
        val tilesJob = async { waitForTiles(tm, cam) }

        val frame = frameJob.await()
        val alerts = alertsJob.await()
        val watches = watchesJob.await()
        val outlook = outlookJob.await()
        val storms = stormsJob.await()
        tilesJob.await()

        val hazards = hazardsAt(alerts, watches, outlook, lat, lon)
        val note = storms?.let { nearestStorm(it, lat, lon) }

        val renderer = MapRenderer(base, tm)
        renderer.cam = cam
        renderer.layers = layers
        renderer.frame = frame
        renderer.keepKeys = setOfNotNull(frame?.key)
        if (layers.warnings) renderer.alerts = alertShapesOf(alerts)
        renderer.areas = (if (layers.warnings) alertFillsOf(alerts) else emptyList()) + areaShapesOf(outlook.orEmpty(), watches.orEmpty())
        if (layers.stormTracks) renderer.stormLines = stormLinesOf(storms)
        val paints = OverlayPaints(density)
        val labels = tm.labels(cam).filter {
            when (it.kind) {
                LabelKind.AIRPORT -> false
                LabelKind.SHIELD -> layers.roadLevel > 0
                else -> layers.cities
            }
        }
        val severe = SevereMarks(storms, layers.stormTracks, layers.stormMarkers, emptyList(), null, System.currentTimeMillis(), StormHits())
        renderer.marks = buildMarks(base, cam, paints, SiteHits(), site, lat to lon, layers.cities, 0, null, labels, false, layers.roadOpacity, severe = severe)

        val bmp = withContext(glThread) { OffscreenMap.draw(renderer, wPx, hPx) {} }
        Snapshot(bmp, site, frame?.timeMs, hazards, note?.let { describe(it) })
    }

    private suspend fun latestFrame(s: Site): RadarFrame? {
        val p = Products.REF
        return if (s.international) {
            OdimFeed.latest(s, p, 0, 1).lastOrNull()?.let { OdimFeed.load(it, p) }
        } else {
            val code = Products.l3Code(p, "N0", false) ?: return null
            RadarFeed.latest(s.id3, code, 1).lastOrNull()?.let { RadarFeed.load(it, p) }
        }
    }

    /** Centred on the place, about [spanKm] across: measured on the widget's average side, so wide and square widgets show much the same area. */
    private fun camFor(lat: Double, lon: Double, w: Int, h: Int, density: Float, spanKm: Int): Cam {
        val sideDp = kotlin.math.sqrt(w.toDouble() * h) / density
        val kmPerDp = spanKm / sideDp
        // At zoom z, one dp spans 40075 km × cos(lat) / (256 × 2^z).
        val z = ln(40075.0 * kotlin.math.cos(Math.toRadians(lat)) / (256.0 * kmPerDp)) / ln(2.0)
        return Cam(Merc.x(lon), Merc.y(lat), z.coerceIn(4.0, 12.0), w, h, density)
    }

    private suspend fun waitForTiles(tm: TileManager, cam: Cam) {
        val ids = TileManager.visible(cam)
        val until = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < until) {
            tm.want(ids)
            if (ids.all { tm.get(it) != null }) return
            delay(150)
        }
    }

    /** The closest storm with a forecast, within 150 km, and when its track comes nearest the place if that's within 10 km. */
    fun nearestStorm(set: StormSet, lat: Double, lon: Double): StormNote? {
        val best = set.cells.filter { it.forecast.isNotEmpty() }
            .minByOrNull { Earth.distanceKm(lat, lon, it.pos.first, it.pos.second) } ?: return null
        val km = Earth.distanceKm(lat, lon, best.pos.first, best.pos.second)
        if (km > 150) return null
        // Walk the forecast track (15 minutes a step) for its closest approach.
        val pts = listOf(best.pos) + best.forecast
        var bestD = Double.MAX_VALUE; var bestT = 0.0
        for (i in 1 until pts.size) {
            for (k in 0..10) {
                val f = k / 10.0
                val la = pts[i - 1].first + (pts[i].first - pts[i - 1].first) * f
                val lo = pts[i - 1].second + (pts[i].second - pts[i - 1].second) * f
                val d = Earth.distanceKm(lat, lon, la, lo)
                if (d < bestD) { bestD = d; bestT = (i - 1 + f) * 15.0 }
            }
        }
        val pass = if (bestD <= 10.0 && bestT > 0.0) set.timeMs + (bestT * 60_000).toLong() else null
        return StormNote(best, km, Earth.bearingDeg(lat, lon, best.pos.first, best.pos.second), pass)
    }

    private fun describe(n: StormNote): String {
        val where = "Storm ${n.cell.id} · ${dev.squall.Units.dist(n.km)} ${dev.squall.ui.compass(n.bearing)}"
        val motion = n.cell.motionFromDeg?.let { from ->
            n.cell.motionKt?.let { kt -> " · moving ${dev.squall.ui.compass((from + 180.0) % 360.0)} ${"%.0f %s".format(dev.squall.Units.speedValue(kt.toDouble()), dev.squall.Units.speed.label)}" }
        } ?: ""
        val pass = n.passMs?.let { " · nearest ${dev.squall.Clock.time(it, withZone = false)}" } ?: ""
        return where + motion + pass
    }

    internal fun clampSize(w: Int, h: Int): Pair<Int, Int> {
        // RemoteViews bitmaps must stay modest; keep the longer side within 1200 px.
        val s = min(1.0, 1200.0 / max(w, h))
        return max(1, (w * s).toInt()) to max(1, (h * s).toInt())
    }
}
