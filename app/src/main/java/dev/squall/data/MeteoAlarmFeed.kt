package dev.squall.data

import android.content.Context
import dev.squall.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Official warnings for the rest of Europe, from MeteoAlarm's keyless Atom feeds (one per country;
 * terms equivalent to CC BY 4.0 plus MeteoAlarm's redistribution rules). Germany comes from DWD
 * instead, which draws its warnings more finely.
 *
 * MeteoAlarm's rules this follows: credit to the national service and to EUMETNET – MeteoAlarm,
 * the time of issue and a link to meteoalarm.org on every warning, the original text alongside
 * ours, their disclaimer, and never showing a warning list more than 10 minutes old.
 */
object MeteoAlarmFeed {
    const val CREDIT = "EUMETNET – MeteoAlarm"
    const val LINK = "https://www.meteoalarm.org"
    const val DISCLAIMER = "Time delays between this website and the www.meteoalarm.org website are possible. " +
        "For the most up-to-date awareness information as published by the participating National Meteorological " +
        "and Hydrological Services, please refer to www.meteoalarm.org."

    /** MeteoAlarm requires redistributed warnings to be under 10 minutes behind, so older lists are dropped. */
    const val MAX_AGE_MS = 10 * 60_000L
    /** How often each country's list is fetched while wanted: well inside the 5-minute average. */
    private const val REFRESH_MS = 2 * 60_000L
    /** Countries just off the map: refreshed within the 10 minutes, so they can be shown on arrival. */
    private const val AHEAD_REFRESH_MS = 8 * 60_000L

    class Country(val slug: String, val name: String, val la0: Double, val la1: Double, val lo0: Double, val lo1: Double) {
        fun distance(lat: Double, lon: Double): Double {
            val dla = maxOf(la0 - lat, 0.0, lat - la1)
            val dlo = maxOf(lo0 - lon, 0.0, lon - lo1) * Math.cos(Math.toRadians(lat))
            return Math.hypot(dla, dlo)
        }
    }

    val countries = listOf(
        Country("andorra", "Andorra", 42.4, 42.7, 1.4, 1.8),
        Country("austria", "Austria", 46.3, 49.1, 9.5, 17.2),
        Country("belgium", "Belgium", 49.5, 51.6, 2.5, 6.4),
        Country("bosnia-herzegovina", "Bosnia and Herzegovina", 42.5, 45.3, 15.7, 19.7),
        Country("bulgaria", "Bulgaria", 41.2, 44.3, 22.3, 28.7),
        Country("croatia", "Croatia", 42.3, 46.6, 13.4, 19.5),
        Country("cyprus", "Cyprus", 34.5, 35.8, 32.2, 34.7),
        Country("czechia", "Czechia", 48.5, 51.1, 12.0, 18.9),
        Country("denmark", "Denmark", 54.5, 57.8, 8.0, 15.2),
        Country("estonia", "Estonia", 57.5, 59.8, 21.7, 28.3),
        Country("finland", "Finland", 59.7, 70.1, 20.5, 31.6),
        Country("france", "France", 41.3, 51.1, -5.2, 9.6),
        Country("greece", "Greece", 34.8, 41.8, 19.3, 29.7),
        Country("hungary", "Hungary", 45.7, 48.6, 16.1, 22.9),
        Country("iceland", "Iceland", 63.2, 66.6, -24.6, -13.4),
        Country("ireland", "Ireland", 51.4, 55.4, -10.7, -5.9),
        Country("israel", "Israel", 29.4, 33.4, 34.2, 35.9),
        Country("italy", "Italy", 35.4, 47.1, 6.6, 18.6),
        Country("latvia", "Latvia", 55.6, 58.1, 20.9, 28.3),
        Country("lithuania", "Lithuania", 53.9, 56.5, 20.9, 26.9),
        Country("luxembourg", "Luxembourg", 49.4, 50.2, 5.7, 6.6),
        Country("malta", "Malta", 35.8, 36.1, 14.1, 14.6),
        Country("moldova", "Moldova", 45.4, 48.5, 26.6, 30.2),
        Country("montenegro", "Montenegro", 41.8, 43.6, 18.4, 20.4),
        Country("netherlands", "The Netherlands", 50.7, 53.7, 3.3, 7.3),
        Country("norway", "Norway", 57.9, 71.2, 4.5, 31.2),
        Country("poland", "Poland", 49.0, 54.9, 14.1, 24.2),
        Country("portugal", "Portugal", 36.9, 42.2, -9.6, -6.2),
        Country("republic-of-north-macedonia", "North Macedonia", 40.8, 42.4, 20.4, 23.1),
        Country("romania", "Romania", 43.6, 48.3, 20.2, 29.8),
        Country("serbia", "Serbia", 42.2, 46.2, 18.8, 23.0),
        Country("slovakia", "Slovakia", 47.7, 49.7, 16.8, 22.6),
        Country("slovenia", "Slovenia", 45.4, 46.9, 13.3, 16.6),
        Country("spain", "Spain", 35.9, 43.8, -9.4, 4.4),
        Country("sweden", "Sweden", 55.3, 69.1, 10.9, 24.2),
        Country("switzerland", "Switzerland", 45.8, 47.9, 5.9, 10.5),
        Country("ukraine", "Ukraine", 44.3, 52.4, 22.1, 40.3),
        Country("united-kingdom", "United Kingdom", 49.9, 60.9, -8.7, 1.8),
    )

    /** Countries worth fetching for these points (map centre, the phone, the radar): within about 100 km, nearest first. */
    fun countriesNear(points: List<Pair<Double, Double>>, max: Int = 4): List<Country> =
        countries.map { c -> c to points.minOfOrNull { (la, lo) -> c.distance(la, lo) } }
            .filter { (_, d) -> d != null && d < 1.0 }.sortedBy { it.second }.take(max).map { it.first }

    fun near(lat: Double, lon: Double) = countriesNear(listOf(lat to lon), 1).isNotEmpty()

    /**
     * Countries to fetch: every one the visible map ([view]: south, north, west, east) touches,
     * nearest the centre first, plus those near [points] (the phone, the radar). Capped at [max]
     * so a map of all Europe doesn't fetch every feed.
     */
    fun countriesFor(view: DoubleArray?, points: List<Pair<Double, Double>>, max: Int = 10, ahead: DoubleArray? = null, aheadMax: Int = 16): List<Country> {
        val out = LinkedHashSet<Country>()
        fun inBox(b: DoubleArray, cap: Int) {
            val (s, n, w, e) = b.toList()
            val cLat = (s + n) / 2; val cLon = (w + e) / 2
            countries.filter { c -> c.la1 >= s && c.la0 <= n && c.lo1 >= w && c.lo0 <= e }
                .sortedBy { it.distance(cLat, cLon) }.forEach { if (out.size < cap) out += it }
        }
        if (view != null) inBox(view, max)
        out += countriesNear(points)
        // Then the countries round the map ([ahead]), so panning finds their warnings loaded.
        if (ahead != null) inBox(ahead, maxOf(aheadMax, out.size))
        return out.toList()
    }

    private class Cached(val alerts: List<Alert>, val at: Long)
    private val cache = ConcurrentHashMap<String, Cached>()

    /**
     * Warnings in force for the countries on the map or near these points, plus any other country
     * fetched in the last 10 minutes (so panning away and back doesn't blink them out). A country
     * whose list is over 10 minutes old is left out, as MeteoAlarm's terms require.
     *
     * With [wait] false (the map) it returns what's already loaded at once and fetches in the
     * background; call again shortly to pick up what arrived. The alert service and widget wait.
     */
    suspend fun current(
        ctx: Context, points: List<Pair<Double, Double>>, now: Long = System.currentTimeMillis(),
        view: DoubleArray? = null, ahead: DoubleArray? = null, wait: Boolean = true,
    ): List<Alert> {
        val shown = countriesFor(view, points).toSet()
        val want = countriesFor(view, points, ahead = ahead)
        // Countries only in the margin round the map are kept just fresh enough to show the moment
        // they're panned to: the feeds are large and uncompressed.
        val app = ctx.applicationContext
        val jobs = want.map { c -> start(app, c, if (c in shown) REFRESH_MS else AHEAD_REFRESH_MS) }
        if (wait) jobs.filterNotNull().forEach { runCatching { it.join() } }
        val t = System.currentTimeMillis()
        return cache.values.filter { t - it.at < MAX_AGE_MS }.flatMap { it.alerts }
            .filter { it.expiresMs == 0L || it.expiresMs > now }
            .sortedWith(compareBy<Alert> { it.level }.thenBy { it.expiresMs })
    }

    /** Fetches run here, one at a time per country, so the map never waits on the slowest feed. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Job>()

    private fun start(ctx: Context, c: Country, every: Long): Job? {
        val have = cache[c.slug]
        if (have != null && System.currentTimeMillis() - have.at < every) return null
        inFlight[c.slug]?.takeIf { it.isActive }?.let { return it }
        return scope.launch { runCatching { refresh(ctx, c, every) } }.also { job ->
            inFlight[c.slug] = job
            job.invokeOnCompletion { inFlight.remove(c.slug, job) }
        }
    }

    private suspend fun refresh(ctx: Context, c: Country, every: Long) {
        val have = cache[c.slug]
        if (have != null && System.currentTimeMillis() - have.at < every) return
        // The feeds fail now and then with a server error; a retry or two usually gets through.
        var wait = 2_000L
        repeat(3) { attempt ->
            val r = runCatching { Net.textWithoutAgent("https://feeds.meteoalarm.org/feeds/meteoalarm-legacy-atom-${c.slug}") }
            r.getOrNull()?.let { xml ->
                cache[c.slug] = Cached(parse(xml, c.name, areas(ctx)), System.currentTimeMillis())
                return
            }
            android.util.Log.w("Squall", "MeteoAlarm ${c.slug}: ${r.exceptionOrNull()?.message}")
            if (attempt < 2) { delay(wait); wait *= 3 }
        }
    }

    // ---- Area outlines (MeteoAlarm geocodes, simplified into assets/emma.bin) ----

    @Volatile private var outlines: Map<String, List<List<Pair<Double, Double>>>>? = null

    fun areas(ctx: Context): Map<String, List<List<Pair<Double, Double>>>> = outlines ?: synchronized(this) {
        outlines ?: readAreas(ctx.assets.open("emma.bin").use { it.readBytes() }).also { outlines = it }
    }

    fun readAreas(bytes: ByteArray): Map<String, List<List<Pair<Double, Double>>>> {
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val out = HashMap<String, List<List<Pair<Double, Double>>>>()
        repeat(b.int) {
            val code = ByteArray(b.get().toInt() and 0xFF).also { b.get(it) }.toString(Charsets.US_ASCII)
            out[code] = List(b.short.toInt() and 0xFFFF) { List(b.int) { b.float.toDouble() to b.float.toDouble() } }
        }
        return out
    }

    // ---- Parsing ----

    private val dateFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)
    private fun time(s: String?) = s?.let { runCatching { synchronized(dateFmt) { dateFmt.parse(it)!!.time } }.getOrNull() } ?: 0L

    private val types = mapOf(
        "wind" to "Wind", "snow-ice" to "Snow and ice", "thunderstorm" to "Thunderstorm", "fog" to "Fog",
        "high-temperature" to "Heat", "low-temperature" to "Cold", "coastalevent" to "Coastal",
        "forest-fire" to "Forest fire", "avalanches" to "Avalanche", "rain" to "Rain", "flooding" to "Flood",
        "rain-flood" to "Rain and flood", "marine-hazard" to "Marine", "drought" to "Drought",
    )

    /**
     * One country's feed. Each entry is one area of one warning; areas warned for the same hazard,
     * level and times are merged into one alert (some countries issue a warning per county). An area is drawn from the entry's own polygon, or else its MeteoAlarm code.
     */
    fun parse(xml: String, country: String, areas: Map<String, List<List<Pair<Double, Double>>>>, now: Long = System.currentTimeMillis()): List<Alert> {
        class Part(val title: String, val type: String, val level: Int, val area: String, val rings: List<List<Pair<Double, Double>>>, val own: Boolean,
                   val sent: Long, val onset: Long, val expires: Long, val cap: String?, val web: String?)
        val parts = ArrayList<Part>()
        for (m in Regex("<entry>([\\s\\S]*?)</entry>").findAll(xml)) {
            val e = m.groupValues[1]
            fun tag(n: String) = Regex("<$n>([^<]*)</$n>").find(e)?.groupValues?.get(1)?.let(::unescape)?.trim()
            if (tag("cap:status") != "Actual" || tag("cap:message_type") == "Cancel") continue
            val title = tag("title") ?: continue
            val t = Regex("^(Yellow|Orange|Red) (\\S+) Warning", RegexOption.IGNORE_CASE).find(title) ?: continue
            val level = when (t.groupValues[1].lowercase()) { "yellow" -> 1; "orange" -> 2; else -> 3 }
            val expires = time(tag("cap:expires"))
            if (expires in 1 until now) continue
            val own = Regex("<cap:polygon>([^<]*)</cap:polygon>").findAll(e).mapNotNull { ring(it.groupValues[1]) }.toList()
            val rings = own.ifEmpty { Regex("EMMA_ID:([A-Z0-9]+)").find(e)?.groupValues?.get(1)?.let { areas[it] }.orEmpty() }
            if (rings.isEmpty()) continue
            parts += Part(
                title, t.groupValues[2].lowercase(), level, tag("cap:areaDesc").orEmpty(), rings, own.isNotEmpty(),
                time(tag("cap:sent")), time(tag("cap:onset")), expires,
                Regex("<link type=\"application/cap\\+xml\" href=\"([^\"]+)\"").find(e)?.groupValues?.get(1)?.let(::unescape),
                Regex("<link title=\"[^\"]*\" href=\"(https://meteoalarm\\.org\\?(?:geocode|polygon)=[^\"]+)\"").find(e)?.groupValues?.get(1)?.let(::unescape),
            )
        }
        return parts.groupBy { listOf(it.type, it.level, it.onset, it.expires) }.map { (_, all) ->
            // An area can be listed more than once, with its own polygon and by code; overlapping
            // outlines would cancel out in the inside test (it counts crossings), so keep one, its own first.
            val ps = all.groupBy { it.area.ifBlank { it.rings.hashCode().toString() } }.values.map { same -> same.firstOrNull { it.own } ?: same.first() }
            val p = ps.first()
            val name = types[p.type] ?: p.type.replace('-', ' ').replaceFirstChar { it.titlecase(Locale.US) }
            val areaNames = ps.map { it.area }.filter { it.isNotBlank() }.distinct()
            Alert(
                id = "ma:" + (p.cap ?: "$country.${p.type}.${p.level}.${p.onset}"),
                event = "$name warning",
                headline = p.title.substringBeforeLast(" - "),
                description = if (areaNames.isEmpty()) "" else "Areas: " + areaNames.joinToString(", "),
                instruction = "",
                expiresMs = p.expires,
                rings = ps.flatMap { it.rings }.distinct(),
                tags = listOfNotNull(
                    listOf("Yellow", "Orange", "Red")[p.level - 1],
                    if (p.onset > now) "From " + Clock.timeSoon(p.onset) else null,
                    if (p.sent > 0) "Issued " + Clock.timeSoon(p.sent) else null,
                ),
                argb = when (p.level) { 1 -> 0xFFFFD600; 2 -> 0xFFFB8C00; else -> 0xFFE53935 }.toInt(),
                level = p.level, group = "MA:" + p.type, source = "$CREDIT ($country)",
                sentMs = p.sent, web = p.web ?: LINK, detailUrl = p.cap,
            )
        }
    }

    private fun ring(s: String) = s.trim().split(Regex("\\s+")).mapNotNull { p ->
        val c = p.split(','); if (c.size < 2) null else c[0].toDoubleOrNull()?.let { la -> c[1].toDoubleOrNull()?.let { lo -> la to lo } }
    }.takeIf { it.size >= 3 }

    // ---- The full warning, fetched when one is opened ----

    class Detail(val headline: String, val description: String, val instruction: String, val sender: String)
    private val details = ConcurrentHashMap<String, Detail>()

    /** The issuer's own text for a warning, in English where they give it. */
    suspend fun detail(a: Alert): Detail? {
        val url = a.detailUrl ?: return null
        details[url]?.let { return it }
        val xml = runCatching { Net.textWithoutAgent(url) }.getOrNull() ?: return null
        return parseDetail(xml)?.also { details[url] = it }
    }

    fun parseDetail(xml: String): Detail? {
        val infos = Regex("<info>([\\s\\S]*?)</info>").findAll(xml).map { it.groupValues[1] }.toList()
        val info = infos.firstOrNull { Regex("<language>en").containsMatchIn(it) } ?: infos.firstOrNull() ?: return null
        fun tag(n: String) = Regex("<$n>([\\s\\S]*?)</$n>").find(info)?.groupValues?.get(1)?.let(::unescape)?.trim().orEmpty()
        return Detail(tag("headline"), tag("description"), tag("instruction").replace("|", "\n"), tag("senderName"))
    }

    private fun unescape(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
        .replace("&apos;", "'").replace("&#39;", "'").replace("&amp;", "&")
}
