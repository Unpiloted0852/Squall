package dev.squall.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.floor

/**
 * Lightning over Europe, Africa and the Middle East from the Lightning Imager on EUMETSAT's
 * Meteosat Third Generation satellite (MTG-I), through EUMETSAT's public map server (EUMETView).
 * No key or account. LI derived products are "Core" data under EUMETSAT's data policy: free and
 * unrestricted, commercial use included.
 *
 * The product is Accumulated Flash Area: on a 2 km grid, how many flashes lit each spot in a
 * 5-minute window. Each lit cell becomes one [Flash] at the cell's centre, timed within its window,
 * so markers, the nearest-strike readout and alerts work as they do for GOES.
 */
object Mtg {
    private const val WMS = "https://view.eumetsat.int/geoserver/wms"
    private const val CAPS = "https://view.eumetsat.int/geoserver/mtg_fd/li_afa/ows?service=WMS&version=1.3.0&request=GetCapabilities"
    const val STEP_MS = 5 * 60_000L

    /** Tiles of [TILE]° square, fetched [PX] pixels across (0.04°, about 4 km). */
    const val TILE = 20
    const val PX = 500

    /** Whether the Lightning Imager sees this point (the full disc under 0° longitude) and GOES doesn't. */
    fun covers(lat: Double, lon: Double): Boolean =
        lat in -66.0..66.0 && lon in -66.0..66.0 && !Glm.covers(lat, lon)

    /** South-west corner of the tile holding a point. */
    fun tileOf(lat: Double, lon: Double): Pair<Int, Int> =
        (floor(lat / TILE).toInt() * TILE) to (floor(lon / TILE).toInt() * TILE)

    /** Tiles within [reach]° of each point that the imager sees. */
    fun tilesAround(points: List<Pair<Double, Double>>, reach: Double = 6.0): Set<Pair<Int, Int>> {
        val out = LinkedHashSet<Pair<Int, Int>>()
        for ((lat, lon) in points) {
            if (!covers(lat, lon)) continue
            for (dy in listOf(-reach, 0.0, reach)) for (dx in listOf(-reach, 0.0, reach)) {
                val t = tileOf((lat + dy).coerceIn(-69.9, 69.9), (lon + dx).coerceIn(-69.9, 69.9))
                if (t.first in -70 until 70 && t.second in -70 until 70) out += t
            }
        }
        return out
    }

    /** Cells are grouped [BLOCK]×[BLOCK] (about 16 km): one marker per group, so a storm doesn't become a solid mesh. */
    const val BLOCK = 4

    /**
     * Tiles to fetch: those inside [box] (the map and a margin round it), nearest its centre first,
     * at most [max]; plus the tiles around [points] (the phone). Only where the imager sees.
     */
    fun tilesFor(box: DoubleArray?, points: List<Pair<Double, Double>>, max: Int = 16): Set<Pair<Int, Int>> {
        val out = LinkedHashSet<Pair<Int, Int>>()
        if (box != null) {
            val all = ArrayList<Pair<Int, Int>>()
            for (s in -80 until 80 step TILE) for (w in -80 until 80 step TILE) {
                if (!dev.squall.map.Prefetch.intersects(box, s.toDouble(), (s + TILE).toDouble(), w.toDouble(), (w + TILE).toDouble())) continue
                val cLat = s + TILE / 2.0; val cLon = w + TILE / 2.0
                // Only tiles with some of the imager's view not left to GOES.
                if (listOf(cLat to cLon, s + 1.0 to w + 1.0, s + 19.0 to w + 1.0, s + 1.0 to w + 19.0, s + 19.0 to w + 19.0).none { (la, lo) -> covers(la, lo) }) continue
                all += s to w
            }
            all.sortedBy { (s, w) -> dev.squall.map.Prefetch.fromCentre(box, s + TILE / 2.0, w + TILE / 2.0) }.take(max).forEach { out += it }
        }
        out += tilesAround(points)
        return out
    }

    /**
     * Flashes from one tile image: [argb] is [PX]×[PX], north row first. A cell with any colour
     * had lightning in the window starting at [startMs]. Each block with lightning gives one flash,
     * at one of its lit cells picked by position, so markers don't line up on a grid. Times are
     * spread over the window the same way, so thunder fronts don't all start together, and are
     * never later than [nowMs].
     */
    fun flashes(argb: IntArray, south: Int, west: Int, startMs: Long, nowMs: Long, shownMs: Long = 0L): List<Flash> {
        val out = ArrayList<Flash>()
        val deg = TILE.toDouble() / PX
        val lit = IntArray(BLOCK * BLOCK)
        for (br in 0 until PX step BLOCK) for (bc in 0 until PX step BLOCK) {
            var n = 0
            for (r in br until minOf(br + BLOCK, PX)) for (c in bc until minOf(bc + BLOCK, PX)) {
                if ((argb[r * PX + c] ushr 24) >= 0x40) lit[n++] = r * PX + c
            }
            if (n == 0) continue
            val h = ((br * 7919 + bc * 104729 + south * 31 + west) and 0x7FFFFFFF)
            val cell = lit[h % n]
            val lat = south + TILE - (cell / PX + 0.5) * deg
            val lon = west + (cell % PX + 0.5) * deg
            if (Glm.covers(lat, lon)) continue
            out += Flash(lat.toFloat(), lon.toFloat(), minOf(startMs + h % STEP_MS, nowMs)).also { it.showMs = shownMs }
        }
        return out
    }

    /**
     * When the window starting at [startMs] came out: its end plus the server's current delay
     * [lagMs] (how long after a window ends its map appears), but not after [nowMs].
     */
    fun publishedMs(startMs: Long, lagMs: Long, nowMs: Long): Long = minOf(startMs + STEP_MS + lagMs, nowMs)

    /** Window start times (newest last) from [sinceMs] up to [latestMs]. */
    fun steps(sinceMs: Long, latestMs: Long): List<Long> {
        if (latestMs <= 0) return emptyList()
        val first = maxOf(sinceMs - STEP_MS, 0L) / STEP_MS * STEP_MS
        return (first..latestMs step STEP_MS).filter { it + STEP_MS > sinceMs }
    }

    /** The newest window on the server, from the layer's time dimension. */
    fun latestFrom(caps: String): Long? {
        val m = Regex("<Dimension name=\"time\"[^>]*>[^<]*/(\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d)[^/<]*/PT5M").find(caps) ?: return null
        return synchronized(iso) { iso.parse(m.groupValues[1])?.time }
    }

    private val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }

    fun url(south: Int, west: Int, startMs: Long): String =
        "$WMS?service=WMS&version=1.3.0&request=GetMap&layers=mtg_fd:li_afa&styles=&crs=EPSG:4326" +
            "&bbox=$south,$west,${south + TILE},${west + TILE}&width=$PX&height=$PX&format=image/png&transparent=true" +
            "&time=" + synchronized(iso) { iso.format(startMs) } + "Z"

    /** Keeps tiles already fetched, so each poll only asks for new windows. */
    class Feed {
        private val tiles = HashMap<String, List<Flash>>()
        private val gate = Semaphore(4)
        private var latest = 0L
        private var checkedAt = 0L
        /** How long after a window ends its map appears, measured at each check of the newest window. */
        @Volatile var lag = 15 * 60_000L

        /** Flashes in the window, from tiles [want]. */
        suspend fun poll(windowMs: Long, want: Set<Pair<Int, Int>>): List<Flash> = coroutineScope {
            val now = System.currentTimeMillis()
            if (want.isEmpty()) return@coroutineScope emptyList()
            if (now - checkedAt > 60_000 || latest == 0L) {
                Net.text(CAPS).let(::latestFrom)?.let { latest = it; lag = (now - (it + STEP_MS)).coerceIn(0L, 40 * 60_000L) }
                checkedAt = now
            }
            // The window counts from when each map came out, so reach back by the delay too.
            val since = now - windowMs - lag
            val keys = steps(since, latest).flatMap { t -> want.map { Triple(it.first, it.second, t) } }
            synchronized(tiles) { tiles.keys.removeAll { k -> k.substringAfterLast('|').toLong() + STEP_MS < since } }
            keys.filter { (s, w, t) -> synchronized(tiles) { "$s|$w|$t" !in tiles } }.map { (s, w, t) ->
                async {
                    gate.withPermit {
                        runCatching {
                            val png = Net.bytes(url(s, w, t))
                            val list = withContext(Dispatchers.Default) {
                                val bmp = android.graphics.BitmapFactory.decodeByteArray(png, 0, png.size) ?: return@withContext emptyList()
                                val px = IntArray(PX * PX)
                                if (bmp.width == PX && bmp.height == PX) bmp.getPixels(px, 0, PX, 0, 0, PX, PX)
                                bmp.recycle()
                                flashes(px, s, w, t, now, publishedMs(t, lag, now))
                            }
                            synchronized(tiles) { tiles["$s|$w|$t"] = list }
                        }
                    }
                }
            }.awaitAll()
            synchronized(tiles) {
                keys.flatMap { (s, w, t) -> tiles["$s|$w|$t"].orEmpty() }.filter { it.seenMs >= now - windowMs }
            }
        }

        fun reset() { synchronized(tiles) { tiles.clear() }; latest = 0L; checkedAt = 0L }
    }
}
