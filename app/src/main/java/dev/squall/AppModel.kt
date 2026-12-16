package dev.squall

import android.app.Application
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.squall.data.Alert
import dev.squall.data.AlertFeed
import dev.squall.data.DwdFeed
import dev.squall.data.MeteoAlarmFeed
import dev.squall.data.RadarStatus
import dev.squall.data.Flash
import dev.squall.data.CompositeSource
import dev.squall.data.Composites
import dev.squall.data.Crop
import dev.squall.data.Mrms
import dev.squall.data.FrameRef
import dev.squall.data.LightningFeed
import dev.squall.data.LiveRadarFeed
import dev.squall.data.LiveSweep
import dev.squall.data.Level2
import dev.squall.data.Product
import dev.squall.data.Products
import dev.squall.data.RadarFeed
import dev.squall.data.OdimFeed
import dev.squall.data.international
import dev.squall.data.RadarFrame
import dev.squall.gl.AlertShape
import dev.squall.gl.AreaShape
import dev.squall.gl.Highlight
import dev.squall.data.MapArea
import dev.squall.data.SpcFeed
import dev.squall.data.StormProducts
import dev.squall.data.StormReport
import dev.squall.data.StormSet
import dev.squall.gl.FlashBuf
import dev.squall.gl.Layers
import dev.squall.map.BaseMap
import dev.squall.map.Cam
import dev.squall.map.Earth
import dev.squall.map.Prefetch
import dev.squall.map.Merc
import dev.squall.map.Site
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

class NearestFlash(val distKm: Double, val bearing: Double, val ageMs: Long, val count5min: Int)

/** Thunder fronts drawn on the map expand at the speed of sound out to audible range. */
object Thunder {
    /** Speed of sound near the ground (about 20 °C). */
    const val SOUND_KM_PER_S = 0.343
    /** Thunder is rarely heard beyond about 10 miles. */
    const val AUDIBLE_KM = 16.0
}

class AppModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("squall", Context.MODE_PRIVATE)

    var base by mutableStateOf<BaseMap?>(null); private set
    var site by mutableStateOf<Site?>(null); private set
    var product by mutableStateOf(Products.byShort(prefs.getString("product", null)) ?: Products.REF); private set
    var tilt by mutableStateOf(prefs.getString("tilt", "N0") ?: "N0"); private set
    /** Showing NOAA's multi-radar composite of the US instead of one radar. */
    var composite by mutableStateOf(prefs.getBoolean("composite", false)); private set
    var frames by mutableStateOf<List<RadarFrame>>(emptyList()); private set
    var frameIndex by mutableStateOf(-1)
    var playing by mutableStateOf(false); private set
    var loading by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set
    var layers by mutableStateOf(loadLayers())

    /** Vector-tile basemap; [tilesVersion] bumps as tiles arrive so labels recompose. */
    val tiles = dev.squall.map.TileManager(app)
    var tilesVersion by mutableStateOf(0)
    var loopCount by mutableStateOf(prefs.getInt("loopCount", 20)); private set
    var loopSpeed by mutableStateOf(prefs.getInt("loopSpeed", 3)) // 1..4

    /** Background alerts for warnings at the phone's location. */
    var alertWatch by mutableStateOf(prefs.getBoolean(WarningService.PREF, false))
    /** Set by the activity: asks for permissions as needed, then turns the watch on or off. */
    var onAlertWatch: ((Boolean) -> Unit)? = null
    fun refreshAlertWatch() { alertWatch = prefs.getBoolean(WarningService.PREF, false) }
    var alertLoud by mutableStateOf(prefs.getBoolean(WarningService.PREF_LOUD, false)); private set
    fun updateAlertLoud(on: Boolean) { alertLoud = on; prefs.edit().putBoolean(WarningService.PREF_LOUD, on).apply() }
    /** Which warnings sound an alert (kinds and, for European warnings, the lowest level). */
    var alertPrefs by mutableStateOf(AlertPrefs.read(prefs)); private set
    fun setAlertKind(kind: AlertKind, on: Boolean) {
        val off = if (on) alertPrefs.off - kind else alertPrefs.off + kind
        prefs.edit().putStringSet(AlertPrefs.OFF, off.map { it.name }.toSet()).apply()
        alertPrefs = AlertPrefs(off, alertPrefs.minLevel)
    }
    fun setAlertMinLevel(level: Int) {
        prefs.edit().putInt(AlertPrefs.MIN_LEVEL, level).apply()
        alertPrefs = AlertPrefs(alertPrefs.off, level)
    }
    var cam by mutableStateOf<Cam?>(null)
    var myLoc by mutableStateOf<Pair<Double, Double>?>(null)
    /** A place to bring into view once the map is up (from the widget). */
    var focusRequest by mutableStateOf<Pair<Double, Double>?>(null)

    /** The map keeps itself centred on [myLoc] while this is on. */
    var follow by mutableStateOf(false); private set
    /** Radars that are down (no data for a while): skipped when picking the nearest, drawn red. */
    var downSites by mutableStateOf<Set<String>>(emptySet()); private set
    var onFollow: ((Boolean) -> Unit)? = null
    fun setFollowing(on: Boolean) {
        if (follow == on) return
        follow = on
        if (on) { pickNearest = true; autoSite = site?.icao } else trackUp = false
        onFollow?.invoke(on)
    }
    /** While following: turn the map with the direction of travel instead of keeping north up. */
    var trackUp by mutableStateOf(false)
    /**
     * Direction of travel in degrees from GPS course over ground (never the compass, which is
     * thrown off by the car's metal and electrics); the last one taken while moving, null before.
     */
    var heading by mutableStateOf<Double?>(null); private set
    fun noteCourse(l: android.location.Location) {
        // Network fixes carry no real course, and GPS courses are noise at walking pace and below.
        val gps = l.provider == android.location.LocationManager.GPS_PROVIDER || l.provider == "fused"
        if (gps && l.hasBearing() && l.hasSpeed() && l.speed > 2.5f) heading = l.bearing.toDouble()
    }
    var flashes by mutableStateOf<List<Flash>>(emptyList()); private set
    var flashBuf by mutableStateOf<FlashBuf?>(null); private set
    var lightningAt by mutableStateOf(0L); private set
    var lightningError by mutableStateOf(false); private set
    var nearest by mutableStateOf<NearestFlash?>(null); private set
    var alerts by mutableStateOf<List<Alert>>(emptyList()); private set

    var alertShapes by mutableStateOf<List<AlertShape>>(emptyList()); private set

    // ---- Storm products, watches, outlook, reports ----

    /** Storm cells, mesocyclones and TVSs from the selected radar's latest scan. */
    var storms by mutableStateOf<StormSet?>(null); private set
    var stormLines by mutableStateOf<List<AlertShape>>(emptyList()); private set
    var watches by mutableStateOf<List<MapArea>>(emptyList()); private set
    var outlook by mutableStateOf<List<MapArea>>(emptyList()); private set
    var reports by mutableStateOf<List<StormReport>>(emptyList()); private set
    /** Watches and outlook as filled shapes for the map, outlook first. */
    var areaShapes by mutableStateOf<List<AreaShape>>(emptyList()); private set

    fun watchAt(lat: Double, lon: Double): MapArea? = watchesAt(watches, lat, lon).lastOrNull()
    fun watchesAt(lat: Double, lon: Double): List<MapArea> = watchesAt(watches, lat, lon)
    fun outlookAt(lat: Double, lon: Double): MapArea? = outlookAt(outlook, lat, lon)
    /** Warnings, watches and outlook at a point, most pressing first, for the layers shown. */
    fun hazardsAt(lat: Double, lon: Double): List<Hazard> =
        hazardsAt(alerts, watches.takeIf { layers.watches }, outlook.takeIf { layers.outlook }, lat, lon)

    private suspend fun setStorms(set: StormSet?) {
        storms = set
        stormLines = withContext(Dispatchers.Default) { stormLinesOf(set) }
    }

    private suspend fun rebuildAreas() {
        val o = if (layers.outlook) outlook else emptyList()
        val now = System.currentTimeMillis()
        val w = if (layers.watches) watches.filter { it.endsMs == 0L || it.endsMs > now } else emptyList()
        val a = if (layers.warnings) alerts else emptyList()
        areaShapes = withContext(Dispatchers.Default) { alertFillsOf(a) + areaShapesOf(o, w, now) }
    }

    /** The outline to pick out [rings] on the map while its sheet is open. */
    suspend fun highlightOf(rings: List<List<Pair<Double, Double>>>, argb: Int): Highlight = withContext(Dispatchers.Default) {
        val fans = ArrayList<Float>(); val lines = ArrayList<Float>()
        for (r in rings) {
            val xs = FloatArray(r.size) { Merc.x(r[it].second).toFloat() }; val ys = FloatArray(r.size) { Merc.y(r[it].first).toFloat() }
            for (i in 1 until r.size - 1) { fans += xs[0]; fans += ys[0]; fans += xs[i]; fans += ys[i]; fans += xs[i + 1]; fans += ys[i + 1] }
            for (i in r.indices) { val j = (i + 1) % r.size; lines += xs[i]; lines += ys[i]; lines += xs[j]; lines += ys[j] }
        }
        Highlight(fans.toFloatArray(), lines.toFloatArray(), argb)
    }

    private var stormSite: String? = null
    private var stormAt = 0L
    private var watchesAt = 0L; private var outlookAt = 0L; private var reportsAt = 0L

    /**
     * Storm products every 15 s for the selected NEXRAD, watches every 30 s, reports every minute and
     * the outlook every 2 minutes. Each check only downloads when the file has changed.
     */
    private suspend fun pollSevere() {
        val nowMs = System.currentTimeMillis()
        val s = site
        val wantStorms = (layers.stormTracks || layers.stormMarkers) && !composite && s != null && !s.tdwr && !s.international
        if (!wantStorms) { if (storms != null) setStorms(null); stormSite = null }
        else if (s!!.icao != stormSite || nowMs - stormAt > 15_000) {
            if (s.icao != stormSite) setStorms(null)
            stormSite = s.icao; stormAt = nowMs
            runCatching { StormProducts.fetch(s.icao) }.getOrNull()?.let { (set, changed) ->
                val old = storms
                // Also redo it when the products go stale (the decoder then drops the cells).
                if (site?.icao == set.site && (changed || old == null || old.site != set.site || old.cells.size != set.cells.size)) setStorms(set)
            }
        }
        var areasChanged = false
        if (layers.watches && nowMs - watchesAt > 30_000) {
            watchesAt = nowMs
            runCatching { SpcFeed.watches() }.onSuccess { if (it != null) { watches = it; areasChanged = true } }.onFailure { watchesAt = nowMs - 20_000 }
        }
        if (layers.outlook && nowMs - outlookAt > 120_000) {
            outlookAt = nowMs
            runCatching { SpcFeed.outlook() }.onSuccess { if (it != null) { outlook = it; areasChanged = true } }.onFailure { outlookAt = nowMs - 100_000 }
        }
        if (layers.reports && nowMs - reportsAt > 60_000) {
            reportsAt = nowMs
            runCatching { SpcFeed.reports() }.onSuccess { if (it != null) reports = it }.onFailure { reportsAt = nowMs - 40_000 }
        }
        if (areasChanged) rebuildAreas()
    }
    var tiltInfo by mutableStateOf<Map<String, Float?>>(emptyMap()); private set
    var now by mutableStateOf(System.currentTimeMillis()); private set

    private val flashBase = System.currentTimeMillis() - 3_600_000L
    private val lightning = LightningFeed()
    private var radarJob: Job? = null
    private var loopJob: Job? = null
    private var pollJobs = listOf<Job>()

    val current: RadarFrame?
        get() {
            val f = displayFrames
            if (f.isEmpty()) return null
            return if (frameIndex in f.indices) f[frameIndex] else f.last()
        }

    init {
        dev.squall.data.Opera.diskDir = java.io.File(app.cacheDir, "opera")
        dev.squall.data.Mrms.diskDir = java.io.File(app.cacheDir, "mrms")
        viewModelScope.launch {
            val b = withContext(Dispatchers.IO) { BaseMap.load(app) }
            base = b
            val saved = prefs.getString("site", null)
            site = b.sites.firstOrNull { it.icao == saved } ?: b.sites.first { it.icao == "KTLX" }
            Clock.stationTz = site?.tz
            reloadRadar()
        }
    }

    fun savedCamera(): Triple<Double, Double, Double>? {
        if (!prefs.contains("camLat")) return null
        return Triple(prefs.getFloat("camLat", 0f).toDouble(), prefs.getFloat("camLon", 0f).toDouble(), prefs.getFloat("camZoom", 6f).toDouble())
    }

    fun saveCamera(c: Cam) {
        prefs.edit().putFloat("camLat", c.lat.toFloat()).putFloat("camLon", c.lon.toFloat()).putFloat("camZoom", c.zoom.toFloat()).apply()
    }

    // ---- Selection ----

    fun selectSite(s: Site) {
        if (s.icao == site?.icao) {
            // Picking a radar while the composite shows goes back to that radar.
            if (composite) showComposite(false)
            return
        }
        if (composite) { composite = false; prefs.edit().putBoolean("composite", false).apply() }
        site = s
        Clock.stationTz = s.tz
        prefs.edit().putString("site", s.icao).apply()
        tiltInfo = emptyMap()
        if (!supports(s, product)) { product = Products.REF; prefs.edit().putString("product", "REF").apply() }
        if (s.tdwr) {
            // TDWRs only publish REF and VEL on three tilts.
            if (!Products.tdwrSupports(product)) { product = Products.REF; prefs.edit().putString("product", "REF").apply() }
            if (Products.TILTS.indexOf(tilt) >= Products.TDWR_TILTS) { tilt = Products.TILTS[0]; prefs.edit().putString("tilt", tilt).apply() }
        }
        reloadRadar()
    }

    fun selectProduct(p: Product) {
        if (composite) {
            composite = false; prefs.edit().putBoolean("composite", false).apply()
            if (p == product) { reloadRadar(); return }
        }
        if (p == product) return
        site?.let { if (!supports(it, p)) return }
        // In split view, picking the right-hand product for the left swaps the two sides.
        if (split && p == product2) { product2 = product; prefs.edit().putString("product2", product.short).apply() }
        product = p
        prefs.edit().putString("product", p.short).apply()
        reloadRadar()
    }

    fun showComposite(on: Boolean) {
        if (on == composite) return
        composite = on
        if (on) { compSource = null; compCrop = null }
        prefs.edit().putBoolean("composite", on).apply()
        reloadRadar()
    }

    /** Whether [s] publishes product [p]. */
    fun supports(s: Site, p: Product) = when {
        s.international -> OdimFeed.supports(s, p)
        s.tdwr -> Products.tdwrSupports(p)
        else -> true
    }

    fun selectTilt(t: String) {
        if (t == tilt) return
        tilt = t
        prefs.edit().putString("tilt", t).apply()
        reloadRadar()
    }

    /** Whether tilt applies to what is on screen (either side, in split view). */
    val tiltable: Boolean get() = !composite && (product.tilted || (splitActive && splitProduct?.tilted == true))

    fun stepTilt(dir: Int) {
        if (!tiltable) return
        val i = Products.TILTS.indexOf(tilt) + dir
        val max = if (site?.tdwr == true) Products.TDWR_TILTS else Products.TILTS.size
        if (i in 0 until max) selectTilt(Products.TILTS[i])
    }

    fun setLoopLength(n: Int) {
        loopCount = n
        prefs.edit().putInt("loopCount", n).apply()
        reloadRadar()
    }

    /**
     * The phone app and the car each have a model of their own; when either saves a layer change,
     * the other picks it up here, so both maps show the same layers.
     */
    private val layerSync = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key in LAYER_KEYS) {
            val now = readLayers(prefs)
            if (now != layers) applyLayers(now)
        }
    }
    init { prefs.registerOnSharedPreferenceChangeListener(layerSync) }
    override fun onCleared() { prefs.unregisterOnSharedPreferenceChangeListener(layerSync) }

    /** Takes on [l] without saving it, redoing whatever depends on what changed. */
    private fun applyLayers(l: Layers) {
        val old = layers
        layers = l
        if (old.lightningMinutes != l.lightningMinutes) { lightning.reset(); lightningAt = 0L; if (pollJobs.isNotEmpty()) restartPolling() }
        if (old.watches != l.watches || old.outlook != l.outlook || old.warnings != l.warnings) viewModelScope.launch { rebuildAreas() }
    }

    fun updateLayers(l: Layers) {
        val old = layers
        layers = l
        // Store only what the user changed, so untouched layers keep following the defaults.
        val e = prefs.edit()
        fun b(k: String, o: Boolean, n: Boolean) { if (o != n) e.putBoolean(k, n) }
        b("cities", old.cities, l.cities); b("water", old.water, l.water); b("parks", old.parks, l.parks)
        b("urban", old.urban, l.urban); b("airports", old.airports, l.airports); b("rail", old.rail, l.rail)
        b("buildings", old.buildings, l.buildings); b("oled", old.oled, l.oled); b("tdwr", old.tdwr, l.tdwr)
        if (old.siteMode != l.siteMode) e.putInt("siteMode", l.siteMode); b("lightning", old.lightning, l.lightning); b("warnings", old.warnings, l.warnings); b("coverage", old.coverage, l.coverage)
        b("rings", old.rings, l.rings); b("counties", old.counties, l.counties)
        b("stormTracks", old.stormTracks, l.stormTracks); b("stormMarkers", old.stormMarkers, l.stormMarkers)
        b("watches", old.watches, l.watches); b("outlook", old.outlook, l.outlook); b("reports", old.reports, l.reports)
        if (old.roadLevel != l.roadLevel) e.putInt("roadLevel", l.roadLevel)
        if (old.roadOpacity != l.roadOpacity) e.putFloat("roadOpacity", l.roadOpacity)
        if (old.radarOpacity != l.radarOpacity) e.putFloat("opacity", l.radarOpacity)
        if (old.lightningMinutes != l.lightningMinutes) e.putInt("lwin", l.lightningMinutes)
        e.putInt("loopSpeed", loopSpeed).apply()
        if (old.lightningMinutes != l.lightningMinutes) { lightning.reset(); lightningAt = 0L; restartPolling() }
        if (old.watches != l.watches || old.outlook != l.outlook || old.warnings != l.warnings) viewModelScope.launch { rebuildAreas() }
    }

    private fun loadLayers(): Layers {
        // Version 2 changed the map defaults (roads, buildings, rail, parks off); earlier builds
        // saved every layer whether or not it was touched, so drop those saved values once.
        if (prefs.getInt("layersVersion", 1) < 2) {
            prefs.edit().remove("roads").remove("roadLevel").remove("buildings").remove("rail").remove("parks")
                .putInt("layersVersion", 2).apply()
        }
        return readLayers(prefs)
    }

    companion object {
        /** Back within this long, the loop is kept and only what's new is fetched; after it, a fresh start. */
        private const val RESUME_KEEP_MS = 10 * 60_000L
        private val LAYER_KEYS = setOf(
            "cities", "water", "parks", "urban", "airports", "rail", "buildings", "oled", "tdwr", "siteMode", "sites",
            "lightning", "warnings", "rings", "coverage", "counties", "stormTracks", "stormMarkers", "watches", "outlook", "reports",
            "roadLevel", "roadOpacity", "opacity", "lwin",
        )

        /** The map layers as last saved, for drawing outside the app (the widget). */
        fun readLayers(prefs: android.content.SharedPreferences): Layers {
        val d = Layers()
        return Layers(
            counties = prefs.getBoolean("counties", d.counties),
            roadLevel = prefs.getInt("roadLevel", d.roadLevel), roadOpacity = prefs.getFloat("roadOpacity", d.roadOpacity),
            water = prefs.getBoolean("water", d.water), parks = prefs.getBoolean("parks", d.parks),
            urban = prefs.getBoolean("urban", d.urban), airports = prefs.getBoolean("airports", d.airports),
            rail = prefs.getBoolean("rail", d.rail), buildings = prefs.getBoolean("buildings", d.buildings),
            oled = prefs.getBoolean("oled", d.oled), tdwr = prefs.getBoolean("tdwr", d.tdwr),
            cities = prefs.getBoolean("cities", d.cities), siteMode = prefs.getInt("siteMode", if (prefs.getBoolean("sites", true)) d.siteMode else 0),
            lightning = prefs.getBoolean("lightning", d.lightning), warnings = prefs.getBoolean("warnings", d.warnings),
            rings = prefs.getBoolean("rings", d.rings), coverage = prefs.getBoolean("coverage", d.coverage), radarOpacity = prefs.getFloat("opacity", d.radarOpacity),
            lightningMinutes = prefs.getInt("lwin", d.lightningMinutes),
            stormTracks = prefs.getBoolean("stormTracks", d.stormTracks), stormMarkers = prefs.getBoolean("stormMarkers", d.stormMarkers),
            watches = prefs.getBoolean("watches", d.watches), outlook = prefs.getBoolean("outlook", d.outlook),
            reports = prefs.getBoolean("reports", d.reports),
        )
        }
    }

    // ---- Radar ----

    fun refresh() = reloadRadar()

    private var selKey = ""

    /**
     * Loads the loop history from Level 3, then keeps it current: Level 3 is re-listed every
     * few seconds, and for REF/VEL/CC/ZDR a Level 2 live sweep paints new radials within
     * seconds of the antenna passing. With [resume], existing frames are kept and only
     * what changed while paused is fetched.
     */
    private fun reloadRadar(resume: Boolean = false) {
        reloadSplit(resume)
        if (composite) return reloadComposite(resume)
        val s = site ?: return
        val p = product
        val intl = s.international
        val ti = Products.TILTS.indexOf(tilt).coerceAtLeast(0)
        val code = if (intl) "${p.short}$ti".takeIf { OdimFeed.supports(s, p) } else Products.l3Code(p, tilt, s.tdwr)
        if (code == null && intl) {
            radarJob?.cancel(); liveJob?.cancel(); stopLoop()
            frames = emptyList(); frameIndex = -1; live = null; sweep = null; liveAz = null; selKey = ""
            error = "${s.icao} doesn't publish ${p.name.lowercase()}"
            return
        }
        if (code == null) {
            radarJob?.cancel(); liveJob?.cancel(); stopLoop()
            frames = emptyList(); frameIndex = -1; live = null; sweep = null; liveAz = null; selKey = ""
            error = "${s.icao} is a TDWR: reflectivity and velocity on the lowest three tilts only"
            return
        }
        val key = "${s.icao}/$code/$loopCount"
        radarJob?.cancel(); liveJob?.cancel()
        val reuse = resume && key == selKey && frames.isNotEmpty()
        selKey = key
        if (!reuse) {
            stopLoop()
            frames = emptyList(); frameIndex = -1
            live = null; sweep = null; liveAz = null
        }
        val latestRefs: suspend (Int) -> List<FrameRef> =
            if (intl) { n -> OdimFeed.latest(s, p, ti, n) } else { n -> RadarFeed.latest(s.id3, code, n) }
        val sinceRefs: suspend (FrameRef?) -> List<FrameRef> =
            if (intl) { a -> OdimFeed.since(s, p, ti, a) } else { a -> RadarFeed.since(s.id3, code, a) }
        val loadRef: suspend (FrameRef) -> RadarFrame =
            if (intl) { r -> OdimFeed.load(r, p) } else { r -> RadarFeed.load(r, p) }
        radarJob = viewModelScope.launch {
            try {
                if (!reuse) {
                    loading = true; error = null
                    val refs = latestRefs(loopCount)
                    if (refs.isEmpty()) {
                        error = if (tilt == "N0" || !p.tilted) "No data from ${s.icao} today — radar may be down" else "No ${p.short} data at this tilt"; loading = false
                        if (tilt == "N0" || !p.tilted) noteNoData(s)
                        return@launch
                    }
                    // Nothing for half an hour at the lowest tilt: the radar is down for now.
                    if (tilt == "N0" || !p.tilted) {
                        if (System.currentTimeMillis() - refs.last().timeMs > RadarStatus.SILENT_MS) noteNoData(s) else RadarStatus.markOk(s.icao)
                    }
                    // Newest first so the map fills in immediately, then the loop history.
                    val newest = loadRef(refs.last())
                    frames = listOf(newest)
                    noteTilt(newest)
                    startLive(s, p)
                    val gate = Semaphore(3)
                    val older = refs.dropLast(1).map { r ->
                        async { gate.withPermit { runCatching { loadRef(r) }.getOrNull() } }
                    }.awaitAll().filterNotNull()
                    frames = (older + newest).sortedBy { it.timeMs }
                    loading = false
                    ensureHistory() // lightning for the whole loop, ready before the user scrubs
                } else startLive(s, p)
                var last: FrameRef? = frames.lastOrNull()?.let { FrameRef(it.key, it.timeMs) }
                while (isActive) {
                    val fresh = runCatching { sinceRefs(last) }.getOrDefault(emptyList()).takeLast(loopCount)
                    for (r in fresh) {
                        val f = runCatching { loadRef(r) }.getOrNull() ?: continue
                        val wasLatest = frameIndex !in displayFrames.indices || frameIndex == displayFrames.lastIndex
                        frames = (frames + f).sortedBy { it.timeMs }.takeLast(loopCount)
                        if (!playing && wasLatest) frameIndex = -1
                        last = r
                        noteTilt(f)
                        sweep?.let { sw -> sw.seed(f); publishLive(sw) }
                        error = null
                    }
                    // Level 3 lands ~25 s after each sweep ends; check often. The live sweep
                    // already shows the newest data, so Level 3 only feeds the loop then.
                    delay(if (intl) OdimFeed.pollMs(s, ti) else if (liveJob?.isActive == true) 15_000 else 6_000)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = "Couldn't load radar (${e.message?.take(60)})"
                loading = false
            }
        }
    }

    // ---- Multi-radar composites (MRMS, OPERA) ----

    /** The network whose composite is showing (picked from the view). */
    var compSource by mutableStateOf<CompositeSource?>(null); private set
    /** The part of the mosaic unpacked for the current view. */
    private var compCrop: Crop? = null
    private var recropJob: Job? = null
    /** Whether the whole loop finished loading (a pause part-way through must not keep a short loop). */
    private var compFull = false

    private fun outside() = "No composite covers this area"

    private fun reloadComposite(resume: Boolean) {
        val src = compSource ?: cam?.let { Composites.pick(it) } ?: Mrms.CONUS
        val key = "COMP/${src.id}/$loopCount"
        radarJob?.cancel(); liveJob?.cancel(); recropJob?.cancel()
        val reuse = resume && key == selKey && frames.isNotEmpty() && compFull
        selKey = key
        if (compSource != src) compCrop = null
        compSource = src
        live = null; sweep = null; liveAz = null
        if (!reuse) { stopLoop(); frames = emptyList(); frameIndex = -1 }
        radarJob = viewModelScope.launch {
            try {
                val crop = compCrop ?: cam?.let { src.cropFor(it) }
                if (crop == null) { error = outside(); loading = false; return@launch }
                compCrop = crop
                if (!reuse) {
                    loading = true; error = null; compFull = false
                    // Recent frames already on the phone show at once, while the server is asked for newer ones.
                    src.saved(1).lastOrNull()?.takeIf { System.currentTimeMillis() - it.timeMs < 30 * 60_000L }?.let { r ->
                        runCatching { src.load(r, crop) }.getOrNull()?.let { frames = listOf(it) }
                    }
                    val refs = src.latest(loopCount)
                    if (refs.isEmpty()) { error = "No composite data right now"; loading = false; return@launch }
                    val newest = frames.lastOrNull()?.takeIf { it.timeMs == refs.last().timeMs } ?: src.load(refs.last(), crop)
                    frames = listOf(newest)
                    // Several at once: the European cache is slow per request more than per byte.
                    val gate = Semaphore(4)
                    val older = refs.dropLast(1).reversed().map { r ->
                        async { gate.withPermit { runCatching { src.load(r, compCrop ?: crop) }.getOrNull() } }
                    }.awaitAll().filterNotNull()
                    frames = (older + frames).sortedBy { it.timeMs }
                    loading = false; compFull = true
                    ensureHistory()
                }
                var last: FrameRef? = frames.lastOrNull()?.let { FrameRef(CompositeSource.parseKey(it.key).second, it.timeMs) }
                while (isActive) {
                    delay(30_000)
                    val fresh = runCatching { src.since(last) }.getOrDefault(emptyList()).takeLast(loopCount)
                    for (r in fresh) {
                        val f = runCatching { src.load(r, compCrop ?: crop) }.getOrNull() ?: continue
                        val wasLatest = frameIndex !in displayFrames.indices || frameIndex == displayFrames.lastIndex
                        frames = (frames + f).sortedBy { it.timeMs }.takeLast(loopCount)
                        if (!playing && wasLatest) frameIndex = -1
                        last = r
                        error = null
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = "Couldn't load the composite (${e.message?.take(60)})"
                loading = false
            }
        }
    }

    /**
     * The map moved: switch network if the view is now over another one's area; otherwise, if
     * the unpacked part no longer covers the view at a fitting resolution, unpack every frame
     * again for the new view (the one on screen first).
     */
    fun compositeView(c: Cam) {
        if (!composite) return
        val src = Composites.pick(c, compSource)
        if (src == null) { if (frames.isNotEmpty()) error = outside(); return }
        if (src != compSource) { compSource = src; compCrop = src.cropFor(c); reloadComposite(false); return }
        val want = src.cropFor(c) ?: run { error = outside(); return }
        val cur = compCrop
        if (cur != null && cur.serves(want)) return
        compCrop = want
        if (frames.isEmpty()) { reloadComposite(false); return }
        if (error == outside()) error = null
        recropJob?.cancel()
        recropJob = viewModelScope.launch {
            val shown = current
            val order = listOfNotNull(shown) + frames.filter { it !== shown }.reversed()
            for (f in order) {
                val ref = FrameRef(CompositeSource.parseKey(f.key).second, f.timeMs)
                val nf = runCatching { src.load(ref, want) }.getOrNull() ?: continue
                frames = frames.map { if (it.timeMs == nf.timeMs) nf else it }
            }
        }
    }

    // ---- Split view ----

    /** Split view: a second product on the right of a divider the user drags, over the same map. */
    var split by mutableStateOf(prefs.getBoolean("split", false)); private set
    /** The product chosen for the right-hand side; [splitProduct] is what the radar can show of it. */
    var product2 by mutableStateOf(Products.byShort(prefs.getString("product2", null)) ?: Products.VEL); private set
    /** Where the divider sits, as a fraction of the map's width from the left. */
    var splitAt by mutableStateOf(SplitView.clamp(prefs.getFloat("splitAt", 0.5f))); private set
    var frames2 by mutableStateOf<List<RadarFrame>>(emptyList()); private set
    var live2 by mutableStateOf<RadarFrame?>(null); private set
    var loading2 by mutableStateOf(false); private set
    var error2 by mutableStateOf<String?>(null); private set
    private var sweep2: LiveSweep? = null
    private var sweep2Site = ""
    private var splitJob: Job? = null
    private var splitKey = ""

    /** Split view applies to a single radar; the composite has only reflectivity. */
    val splitActive: Boolean get() = split && !composite && site != null

    /** The right-hand product: [product2] if the radar publishes it, else the nearest sensible other one. */
    val splitProduct: Product?
        get() {
            val s = site ?: return null
            return SplitView.productFor(product2, product) { supports(s, it) && (!s.tdwr || Products.tdwrSupports(it)) }
        }

    /** The right-hand frame to show beside [current]: the live sweep with live data, else the scan nearest in time. */
    val current2: RadarFrame?
        get() {
            if (!splitActive) return null
            val f2 = frames2
            val t = viewTimeMs ?: return live2 ?: f2.lastOrNull()
            val i = SplitView.matchIndex(f2.map { it.timeMs }, t)
            return if (i >= 0) f2[i] else live2
        }

    fun showSplit(on: Boolean) {
        if (on == split) return
        split = on
        prefs.edit().putBoolean("split", on).apply()
        if (on && composite) { composite = false; prefs.edit().putBoolean("composite", false).apply(); reloadRadar(); return }
        reloadRadar(resume = true)
    }

    fun selectProduct2(p: Product) {
        val s = site
        if (s != null && !supports(s, p)) return
        // Picking the left-hand product for the right swaps the two sides.
        if (p == product) {
            val old = splitProduct ?: return
            product2 = p; product = old
            prefs.edit().putString("product", old.short).putString("product2", p.short).apply()
            reloadRadar()
            return
        }
        if (p == product2 && splitKey.isNotEmpty()) return
        product2 = p
        prefs.edit().putString("product2", p.short).apply()
        reloadRadar(resume = true)
    }

    /** Moves the divider; [save] stores it (at the end of a drag rather than every step). */
    fun moveSplit(f: Float, save: Boolean = false) {
        splitAt = SplitView.clamp(f)
        if (save) prefs.edit().putFloat("splitAt", splitAt).apply()
    }

    /**
     * Loads the right-hand product's loop for the same radar and tilt, then keeps it current as
     * [reloadRadar] does for the left; its live sweep shares the left's Level 2 stream.
     */
    private fun reloadSplit(resume: Boolean) {
        splitJob?.cancel()
        val s = site
        val p = splitProduct
        if (!splitActive || s == null || p == null) {
            frames2 = emptyList(); live2 = null; sweep2 = null; splitKey = ""; loading2 = false
            error2 = if (splitActive && s != null && p == null) "${s.icao} has only ${product.name.lowercase()}" else null
            return
        }
        val intl = s.international
        val ti = Products.TILTS.indexOf(tilt).coerceAtLeast(0)
        val code = if (intl) "${p.short}$ti" else Products.l3Code(p, tilt, s.tdwr)
        if (code == null) {
            frames2 = emptyList(); live2 = null; sweep2 = null; splitKey = ""; loading2 = false
            error2 = "No ${p.short} at this tilt"
            return
        }
        val key = "${s.icao}/$code/$loopCount"
        val reuse = resume && key == splitKey && frames2.isNotEmpty()
        splitKey = key
        if (!reuse) { frames2 = emptyList(); live2 = null; sweep2 = null }
        val latestRefs: suspend (Int) -> List<FrameRef> =
            if (intl) { n -> OdimFeed.latest(s, p, ti, n) } else { n -> RadarFeed.latest(s.id3, code, n) }
        val sinceRefs: suspend (FrameRef?) -> List<FrameRef> =
            if (intl) { a -> OdimFeed.since(s, p, ti, a) } else { a -> RadarFeed.since(s.id3, code, a) }
        val loadRef: suspend (FrameRef) -> RadarFrame =
            if (intl) { r -> OdimFeed.load(r, p) } else { r -> RadarFeed.load(r, p) }
        splitJob = viewModelScope.launch {
            try {
                if (!reuse) {
                    loading2 = true; error2 = null
                    val refs = latestRefs(loopCount)
                    if (refs.isEmpty()) { error2 = "No ${p.short} data at this tilt"; loading2 = false; return@launch }
                    val newest = loadRef(refs.last())
                    frames2 = listOf(newest)
                    val gate = Semaphore(3)
                    val older = refs.dropLast(1).map { r ->
                        async { gate.withPermit { runCatching { loadRef(r) }.getOrNull() } }
                    }.awaitAll().filterNotNull()
                    frames2 = (older + newest).sortedBy { it.timeMs }
                    loading2 = false
                }
                var last: FrameRef? = frames2.lastOrNull()?.let { FrameRef(it.key, it.timeMs) }
                while (isActive) {
                    delay(if (intl) OdimFeed.pollMs(s, ti) else if (liveJob?.isActive == true) 15_000 else 6_000)
                    val fresh = runCatching { sinceRefs(last) }.getOrDefault(emptyList()).takeLast(loopCount)
                    for (r in fresh) {
                        val f = runCatching { loadRef(r) }.getOrNull() ?: continue
                        frames2 = (frames2 + f).sortedBy { it.timeMs }.takeLast(loopCount)
                        last = r
                        sweep2?.let { sw -> sw.seed(f); publishLive2(sw) }
                        error2 = null
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error2 = "Couldn't load ${p.short} (${e.message?.take(60)})"
                loading2 = false
            }
        }
    }

    /** The right-hand live sweep, made once that side has a scan to seed it from. */
    private fun sweep2For(s: Site, p: Product): LiveSweep? {
        val newest = frames2.lastOrNull()?.takeIf { it.product == p } ?: return null
        sweep2?.takeIf { it.product == p && it.targetElev == newest.elevation && sweep2Site == s.icao }?.let { return it }
        return LiveSweep(p, newest.elevation).also { n -> frames2.forEach(n::seed); sweep2 = n; sweep2Site = s.icao }
    }

    private fun publishLive2(sw: LiveSweep) {
        if (sw !== sweep2 || sw.liveRadials == 0) return
        val ref = frames2.lastOrNull() ?: return
        live2 = sw.toFrame(ref.values, ref.folded, ref.palette)
    }

    // ---- Live sweep (Level 2) ----

    var live by mutableStateOf<RadarFrame?>(null); private set
    var liveAz by mutableStateOf<Float?>(null); private set
    var liveMode by mutableStateOf(prefs.getInt("liveMode", 2)); private set // 0 off, 1 Wi-Fi only, 2 always
    private var sweep: LiveSweep? = null
    private var sweepSite = ""
    private var liveJob: Job? = null

    /** History frames plus the live sweep as the newest frame. */
    val displayFrames: List<RadarFrame>
        get() = live?.let { frames + it } ?: frames

    fun chooseLiveMode(m: Int) {
        liveMode = m
        prefs.edit().putInt("liveMode", m).apply()
        liveJob?.cancel()
        if (m == 0 || !liveAllowed()) { live = null; liveAz = null; live2 = null }
        reloadRadar(resume = true)
    }

    private fun liveAllowed(): Boolean = when (liveMode) {
        2 -> true
        1 -> {
            val cm = getApplication<Application>().getSystemService(android.net.ConnectivityManager::class.java)
            cm?.isActiveNetworkMetered == false
        }
        else -> false
    }

    private fun startLive(s: Site, p: Product) {
        // TDWR Level 2 uses a different gate layout; its Level 3 already updates every minute.
        if (s.tdwr || s.international) return
        if (!liveAllowed()) return
        val enc = Level2.encodingFor(p.kind)
        val newest = frames.lastOrNull()
        val sw = if (enc == null || newest == null) null
            else sweep?.takeIf { it.product == p && it.targetElev == newest.elevation && sweepSite == s.icao }
                ?: LiveSweep(p, newest.elevation).also { n -> frames.forEach(n::seed) }
        sweep = sw; sweepSite = s.icao
        // Split view's other product rides the same stream: each chunk is fetched once, decoded twice.
        val p2 = if (splitActive) splitProduct else null
        val enc2 = p2?.let { Level2.encodingFor(it.kind) }
        if (sw == null && enc2 == null) return
        val encs = listOfNotNull(enc.takeIf { sw != null }, enc2)
        liveJob?.cancel()
        liveJob = viewModelScope.launch {
            while (isActive) {
                try {
                    LiveRadarFeed.stream(s.icao, encs) { rads, newVol ->
                        // Never paint an old volume over current data.
                        val cutoff = System.currentTimeMillis() - 30 * 60_000L
                        var k = 0
                        if (sw != null) {
                            val rad = rads[k++]
                            if (newVol) sw.newVolume()
                            if (sw.add(rad.filter { it.timeMs >= cutoff })) publishLive(sw)
                        }
                        if (p2 != null && enc2 != null) {
                            val rad = rads[k]
                            sweep2For(s, p2)?.let { sw2 ->
                                if (newVol) sw2.newVolume()
                                if (sw2.add(rad.filter { it.timeMs >= cutoff })) publishLive2(sw2)
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    delay(10_000) // stream hiccup: Level 3 keeps the map current meanwhile
                }
            }
        }
    }

    private fun publishLive(sw: LiveSweep) {
        if (sw !== sweep || sw.liveRadials == 0) return
        val ref = frames.lastOrNull() ?: return
        val wasLatest = frameIndex !in displayFrames.indices || frameIndex == displayFrames.lastIndex
        live = sw.toFrame(ref.values, ref.folded, ref.palette)
        liveAz = sw.lastAz
        if (!playing && wasLatest) frameIndex = -1
    }

    private fun noteTilt(f: RadarFrame) {
        if (product.tilted) tiltInfo = tiltInfo + (tilt to f.elevation)
    }

    /** Checks which tilts currently have data, with their elevation angles. */
    fun probeTilts() {
        val s = site ?: return
        val p = product
        if (!p.tilted) return
        viewModelScope.launch {
            val res = Products.TILTS.map { t ->
                async {
                    t to runCatching {
                        if (s.international) {
                            val i = Products.TILTS.indexOf(t)
                            val refs = OdimFeed.latest(s, p, i, 1)
                            return@runCatching refs.lastOrNull()?.takeIf { System.currentTimeMillis() - it.timeMs < 30 * 60_000L }?.let { OdimFeed.load(it, p).elevation }
                        }
                        val code = Products.l3Code(p, t, s.tdwr) ?: return@runCatching null
                        val refs = RadarFeed.latest(s.id3, code, 1)
                        refs.lastOrNull()?.takeIf { System.currentTimeMillis() - it.timeMs < 30 * 60_000L }?.let { RadarFeed.load(it, p).elevation }
                    }.getOrNull()
                }
            }.awaitAll().toMap()
            if (site == s && product == p) tiltInfo = res
        }
    }

    // ---- Loop ----

    fun togglePlay() = if (playing) stopLoop() else startLoop()

    private fun startLoop() {
        if (displayFrames.size < 2) return
        playing = true
        ensureHistory()
        loopJob = viewModelScope.launch {
            if (frameIndex !in displayFrames.indices || frameIndex == displayFrames.lastIndex) frameIndex = 0
            while (isActive) {
                val n = displayFrames.lastIndex
                delay(if (frameIndex >= n) 1400L else longArrayOf(600, 400, 250, 140)[loopSpeed.coerceIn(1, 4) - 1])
                frameIndex = if (frameIndex >= displayFrames.lastIndex) 0 else frameIndex + 1
            }
        }
    }

    fun stopLoop() {
        loopJob?.cancel(); loopJob = null
        playing = false
    }

    private var lastScrubAt = 0L

    /** Shows a specific frame (from the timeline); snaps back to live after 90 s. */
    fun pickFrame(i: Int) {
        stopLoop()
        lastScrubAt = System.currentTimeMillis()
        frameIndex = i.coerceIn(0, maxOf(0, displayFrames.lastIndex))
        ensureHistory()
    }

    fun step(dir: Int) {
        stopLoop()
        lastScrubAt = System.currentTimeMillis()
        val f = displayFrames
        if (f.isEmpty()) return
        val i = if (frameIndex in f.indices) frameIndex else f.lastIndex
        frameIndex = (i + dir).coerceIn(0, f.lastIndex)
        ensureHistory()
    }

    // ---- Lightning, warnings, clock ----

    /** Pick everything up again immediately when the app comes back to the foreground. */
    fun onResume() {
        restartPolling()
        // Back after a while: start afresh with the normal loop, rather than fetching (and showing
        // one by one) everything that came in meanwhile.
        val brief = pausedAt == 0L || System.currentTimeMillis() - pausedAt < RESUME_KEEP_MS
        pausedAt = 0L
        if (site != null) reloadRadar(resume = brief)
    }

    /** When the app went to the background; 0 while it's in front. */
    private var pausedAt = 0L

    /** Stop all network activity in the background. */
    fun onPause() {
        pausedAt = System.currentTimeMillis()
        pollJobs.forEach { it.cancel() }; pollJobs = emptyList()
        radarJob?.cancel(); liveJob?.cancel(); splitJob?.cancel()
        stopLoop()
    }


    private fun restartPolling() {
        pollJobs.forEach { it.cancel() }
        pollJobs = listOf(
            viewModelScope.launch {
                while (isActive) {
                    if (layers.lightning) pollLightning()
                    // GOES writes a file per 20 s; it lands ~5 s after the window closes.
                    // Sleep until the next one is due, then retry briskly until it appears.
                    val end = lightning.newestEndMs
                    val due = end + 20_000 + 5_000 - System.currentTimeMillis()
                    delay(if (end == 0L) 5_000 else due.coerceIn(1_500, 12_000))
                }
            },
            viewModelScope.launch {
                while (isActive) {
                    pollSevere()
                    delay(5_000)
                }
            },
            viewModelScope.launch {
                while (isActive) {
                    if (layers.warnings) runCatching { AlertFeed.fetch() }.onSuccess { if (it != null) { nwsAlerts = it; setAlerts() } }
                    delay(15_000)
                }
            },
            // Germany's warnings, while the map or the phone is near enough to need them.
            viewModelScope.launch {
                var fetched = 0L
                while (isActive) {
                    val t = System.currentTimeMillis()
                    // Checked every few seconds, so panning onto Germany loads it at once; fetched at
                    // most every minute. Panning away keeps what's loaded: it's cleared only with the layer.
                    if (layers.warnings && dwdWanted() && t - fetched >= 60_000) {
                        fetched = t
                        runCatching { DwdFeed.current() }.onSuccess { if (it !== dwdAlerts) { dwdAlerts = it; setAlerts() } }
                    } else if (!layers.warnings && dwdAlerts.isNotEmpty()) { dwdAlerts = emptyList(); setAlerts() }
                    delay(3_000)
                }
            },
            // Which radars are down, from the NWS (it refreshes itself every 5 minutes).
            viewModelScope.launch {
                while (isActive) {
                    val d = runCatching { RadarStatus.refresh() }.getOrElse { RadarStatus.down() }
                    if (d != downSites) { downSites = d; recheckAuto() }
                    delay(60_000)
                }
            },
            // The rest of Europe, from MeteoAlarm; it refreshes each country every 2 minutes and drops
            // any country it couldn't refresh within 10, as MeteoAlarm's terms require.
            viewModelScope.launch {
                while (isActive) {
                    val pts = if (layers.warnings) wantedPoints() else emptyList()
                    val view = if (layers.warnings) viewBox() else null
                    val list = if (pts.isEmpty()) emptyList() else runCatching { MeteoAlarmFeed.current(getApplication<Application>(), pts, view = view, ahead = view?.let { Prefetch.expand(it) }, wait = false) }.onFailure { android.util.Log.w("Squall", "MeteoAlarm: $it") }.getOrDefault(emptyList())
                    if (list.map { it.id to it.sentMs } != maAlerts.map { it.id to it.sentMs }) { maAlerts = list; setAlerts() }
                    // Fetches run in the background and each country at most every 2 minutes, so a
                    // quick look-round costs nothing: this picks up countries the map has moved onto,
                    // and feeds that have just arrived.
                    delay(2_000)
                }
            },
            viewModelScope.launch {
                while (isActive) {
                    now = System.currentTimeMillis()
                    if (historyPolled > 0 && historyMs() == 0L) historyPolled = 0L
                    // Don't leave an old frame on screen: return to the latest after 90 s idle.
                    if (!playing && frameIndex != -1 && frameIndex != displayFrames.lastIndex && now - lastScrubAt > 90_000) frameIndex = -1
                    delay(1_000)
                }
            },
        )
    }

    /**
     * Extra lightning history so strikes can be shown at a past frame's time. Preloaded for the
     * whole loop whenever the live sweep setting allows the data (always, or on Wi-Fi); otherwise
     * fetched once the user scrubs or plays the loop, and kept for 10 minutes after that.
     */
    private fun historyMs(): Long {
        val nowMs = System.currentTimeMillis()
        if (!liveAllowed() && !playing && nowMs - lastScrubAt > 10 * 60_000) return 0L
        val oldest = frames.firstOrNull()?.timeMs ?: return 0L
        // GOES lightning runs about 1 MB a minute on a stormy day: on mobile data, go back 30 min at most.
        val cm = getApplication<Application>().getSystemService(android.net.ConnectivityManager::class.java)
        val cap = if (cm?.isActiveNetworkMetered == false) 3 * 3_600_000L else 30 * 60_000L
        return (nowMs - oldest + 60_000).coerceIn(0L, cap)
    }

    /** Time the map shows: a past frame's scan time while scrubbing or looping, else null (live). */
    val viewTimeMs: Long?
        get() {
            val f = displayFrames
            if (frameIndex !in f.indices || frameIndex == f.lastIndex) return null
            return f[frameIndex].timeMs
        }

    private var historyPolled = 0L

    /** Starts the history download right away when the loop is first used. */
    private fun ensureHistory() {
        if (!layers.lightning || historyPolled >= historyMs() - 120_000) return
        historyPolled = historyMs()
        viewModelScope.launch { pollLightning() }
    }

    private suspend fun pollLightning() {
        val window = layers.lightningMinutes * 60_000L + historyMs()
        // On a cold start show the last two minutes right away, then backfill the rest.
        if (lightningAt == 0L) pollLightning(minOf(window, 120_000L), cold = true)
        pollLightning(window, cold = lightningAt == 0L)
    }

    private suspend fun pollLightning(window: Long, cold: Boolean) {
        // Loaded for the map and a margin round it, so panning finds lightning already there.
        val box = viewBox()?.let { Prefetch.expand(it) }
        val west = box == null || box[2] < -104.0
        // Meteosat's Lightning Imager covers where GOES can't see: fetched around the map and the phone.
        val around = listOfNotNull(myLoc, cam?.let { it.lat to it.lon })
        runCatching { lightning.poll(window, west, box, around) }
            .onSuccess { res ->
                val nowMs = System.currentTimeMillis()
                // Markers appear as soon as data arrives; timing is shown by each flash's
                // thunder front, which is drawn where the sound really is right now.
                val list = res.all
                flashes = list
                lightningAt = nowMs
                lightningError = false
                flashBuf = withContext(Dispatchers.Default) {
                    val a = FloatArray(list.size * 4)
                    var k = 0
                    for (f in list) {
                        a[k++] = Merc.x(f.lon.toDouble()).toFloat(); a[k++] = Merc.y(f.lat.toDouble()).toFloat()
                        a[k++] = (f.timeMs - flashBase) / 1000f
                        a[k++] = if (f.showMs == 0L) -1e6f else (f.showMs - flashBase) / 1000f
                    }
                    FlashBuf(a, list.size, flashBase)
                }
                updateNearest()
            }
            .onFailure { if (it is CancellationException) throw it; lightningError = true }
    }

    fun updateNearest() {
        val loc = myLoc ?: run { nearest = null; return }
        val nowMs = System.currentTimeMillis()
        var best: Flash? = null; var bestD = Double.MAX_VALUE; var n5 = 0
        val cut = nowMs - layers.lightningMinutes * 60_000L
        for (f in flashes) {
            if (f.seenMs < cut) continue
            if (kotlin.math.abs(f.lat - loc.first) > 1.5 || kotlin.math.abs(f.lon - loc.second) > 2.0) continue
            val d = Earth.distanceKm(loc.first, loc.second, f.lat.toDouble(), f.lon.toDouble())
            if (d < 80 && nowMs - f.timeMs < 5 * 60_000) n5++
            if (d < bestD) { bestD = d; best = f }
        }
        nearest = best?.takeIf { bestD < 80 }?.let {
            NearestFlash(bestD, Earth.bearingDeg(loc.first, loc.second, it.lat.toDouble(), it.lon.toDouble()), nowMs - it.timeMs, n5)
        }
    }

    private var nwsAlerts: List<Alert> = emptyList()
    private var dwdAlerts: List<Alert> = emptyList()
    private var maAlerts: List<Alert> = emptyList()

    /** Where warnings matter now: the map's centre, the phone and the selected radar. */
    /** The visible map as south, north, west, east (degrees), slightly enlarged; null without a map. */
    private fun viewBox(): DoubleArray? {
        val c = cam ?: return null
        if (c.width <= 0 || c.height <= 0) return null
        val mx = c.width * 0.1f; val my = c.height * 0.1f
        val n = Merc.lat(c.toWorldY(-my)); val s = Merc.lat(c.toWorldY(c.height + my))
        var w = Merc.lon(c.toWorldX(-mx)); var e = Merc.lon(c.toWorldX(c.width + mx))
        if (e <= w || c.width / c.scale >= 1.0) { w = -180.0; e = 180.0 } // across the date line, or the whole world
        return doubleArrayOf(s, n, w, e)
    }

    private fun wantedPoints(): List<Pair<Double, Double>> =
        listOfNotNull(cam?.let { it.lat to it.lon }, myLoc, site?.let { it.lat to it.lon })

    private fun dwdWanted(): Boolean {
        // The car's map doesn't set [cam], so its radar and the phone's position count too.
        val c = cam
        // Germany anywhere in the map or the margin round it: loaded before it's panned to.
        val ahead = viewBox()?.let { Prefetch.expand(it) }
        if (ahead != null && Prefetch.intersects(ahead, 47.2, 55.1, 5.8, 15.1)) return true
        return (c != null && DwdFeed.near(c.lat, c.lon)) || myLoc?.let { (la, lo) -> DwdFeed.near(la, lo) } == true ||
            site?.let { DwdFeed.near(it.lat, it.lon) } == true
    }

    private suspend fun setAlerts() {
        val list = nwsAlerts + dwdAlerts + maAlerts
        alerts = list
        alertShapes = withContext(Dispatchers.Default) { alertShapesOf(list) }
        rebuildAreas()
    }

    fun alertAt(lat: Double, lon: Double): Alert? = alertsAt(alerts, lat, lon).lastOrNull()
    fun alertsAt(lat: Double, lon: Double): List<Alert> = alertsAt(alerts, lat, lon)

    private var pickNearest = false
    /**
     * While following, the radar the app picked for you. As you travel it hands over to whichever is
     * nearest; picking a radar by hand (any other) stops that until following is turned on again.
     */
    private var autoSite: String? = null

    /** The location button: switch to the radar nearest to where you are, now and again on the next fresh fix. */
    fun pickNearestRadar() {
        pickNearest = true
        myLoc?.let { (la, lo) -> pickAt(la, lo) }
    }

    /** The nearest radar that's down and was passed over for the one picked, to go back to when it's working. */
    private var skipped: String? = null

    /** Picks the nearest working radar to (lat, lon), noting a nearer one that's down. */
    private fun pickAt(lat: Double, lon: Double) {
        val n = nearestSite(lat, lon) ?: return
        skipped = nearestSite(lat, lon, includeDown = true)?.icao?.takeIf { it != n.icao }
        selectSite(n); autoSite = n.icao
    }

    /** A radar the app picked has gone down, or the one it passed over is back: pick again. */
    private fun recheckAuto() {
        val loc = myLoc ?: return
        val cur = site ?: return
        if (composite || cur.icao != autoSite) return
        val back = skipped?.takeIf { it !in downSites }
        if (cur.icao in downSites || back != null) pickAt(loc.first, loc.second)
    }

    /** No recent data from [s]: mark it down, and move off it if the app picked it. */
    private fun noteNoData(s: Site) {
        RadarStatus.markNoData(s.icao)
        downSites = RadarStatus.down()
        recheckAuto()
    }

    /** Called with each location fix. */
    fun onFix() {
        val loc = myLoc
        if (pickNearest && loc != null) {
            pickNearest = false
            pickAt(loc.first, loc.second)
        } else if (site?.icao == autoSite && (site?.icao in downSites || skipped?.let { it !in downSites } == true)) {
            recheckAuto()
        } else if (follow && !composite && loc != null && site != null && site?.icao == autoSite) {
            // Hand over once another radar is clearly nearer, so it doesn't flip back and forth halfway between.
            val cur = site!!
            nearestSite(loc.first, loc.second)?.takeIf { it.icao != cur.icao }?.let { n ->
                val dCur = Earth.distanceKm(loc.first, loc.second, cur.lat, cur.lon)
                val dNew = Earth.distanceKm(loc.first, loc.second, n.lat, n.lon)
                if (dNew + 20.0 < dCur) { selectSite(n); autoSite = n.icao }
            }
        }
        updateNearest()
    }

    /** The car screen's zoom, kept from one drive to the next. */
    fun savedCarZoom(): Double? = if (prefs.contains("carZoom")) prefs.getFloat("carZoom", 7f).toDouble() else null
    fun saveCarZoom(z: Double) { prefs.edit().putFloat("carZoom", z.toFloat()).apply() }

    /**
     * With the composite zoomed in past its own detail (cells a few dp across), the radar near
     * the middle of the view that would show it better, if one is close enough.
     */
    fun localRadarFor(c: Cam): Site? {
        val src = compSource ?: return null
        if (!composite) return null
        val cellKm = if (src.geo.proj is dev.squall.data.LatLon) src.geo.dy * 111.2 else src.geo.dy / 1000.0
        val kmPerPx = 40075.0 * kotlin.math.cos(Math.toRadians(c.lat)) / c.scale
        if (cellKm / kmPerPx / c.density < 3.0) return null
        return base?.sites?.filter { !it.tdwr }
            ?.minByOrNull { Earth.distanceKm(c.lat, c.lon, it.lat, it.lon) }
            ?.takeIf { Earth.distanceKm(c.lat, c.lon, it.lat, it.lon) < 150 }
    }

    /** Nearest full NEXRAD (TDWRs are short-range and lack dual-pol products) that's working, unless [includeDown]. */
    fun nearestSite(lat: Double, lon: Double, includeDown: Boolean = false): Site? {
        val down = if (includeDown) emptySet() else downSites
        return base?.sites?.filter { !it.tdwr && it.icao !in down }?.minByOrNull { Earth.distanceKm(lat, lon, it.lat, it.lon) }
    }
}
