package dev.squall.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

object Net {
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    suspend fun bytes(url: String, headers: Map<String, String> = emptyMap()): ByteArray = withContext(Dispatchers.IO) {
        val rb = Request.Builder().url(url)
        headers.forEach { (k, v) -> rb.header(k, v) }
        http.newCall(rb.build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code} for $url")
            r.body!!.bytes()
        }
    }

    suspend fun text(url: String, headers: Map<String, String> = emptyMap()) = String(bytes(url, headers))

    /**
     * MeteoAlarm's feed server answers most requests that carry a User-Agent with a server error,
     * browsers' included, and every request without one; OkHttp adds its own, so it's taken off.
     */
    private val bare by lazy {
        http.newBuilder().addNetworkInterceptor { c -> c.proceed(c.request().newBuilder().removeHeader("User-Agent").build()) }.build()
    }

    suspend fun textWithoutAgent(url: String): String = withContext(Dispatchers.IO) {
        bare.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code} for $url")
            r.body!!.string()
        }
    }

    /**
     * A whole file in pieces fetched side by side, for servers that are slow per connection. The
     * first piece also tells the file's size; a server that ignores ranges just sends it all.
     */
    suspend fun bytesInParallel(url: String, piece: Int = 512 * 1024, sizeGuess: Long = 0): ByteArray = withContext(Dispatchers.IO) {
        fun range(a: Long, b: Long): Pair<ByteArray, Long?> {
            val req = Request.Builder().url(url).header("Range", "bytes=$a-$b").build()
            http.newCall(req).execute().use { r ->
                // A guessed piece that starts past the end.
                if (r.code == 416) return ByteArray(0) to r.header("Content-Range")?.substringAfter('/')?.toLongOrNull()
                if (!r.isSuccessful) throw IOException("HTTP ${r.code} for $url")
                val body = r.body!!.bytes()
                return body to (if (r.code == 206) r.header("Content-Range")?.substringAfter('/')?.toLongOrNull() else null)
            }
        }
        // With a guess at the size, the pieces it covers start together rather than after the first.
        val early = coroutineScope {
            (1 until ((sizeGuess + piece - 1) / piece).toInt()).map { k -> async { range(k.toLong() * piece, (k + 1L) * piece - 1).first } }
                .let { rest -> range(0, piece - 1L) to rest }
        }.let { (f, rest) -> f to rest.awaitAll() }
        val (first, total) = early.first
        if (total == null || total <= first.size) return@withContext first
        val out = ByteArray(total.toInt())
        System.arraycopy(first, 0, out, 0, first.size)
        var at = first.size.toLong()
        for (b in early.second) {
            if (at >= total || b.isEmpty()) break
            System.arraycopy(b, 0, out, at.toInt(), minOf(b.size.toLong(), total - at).toInt()); at += b.size
        }
        coroutineScope {
            val parts = ArrayList<kotlinx.coroutines.Deferred<Unit>>()
            while (at < total) {
                val a = at; val b = minOf(total, at + piece) - 1
                parts += async { val (bytes, _) = range(a, b); System.arraycopy(bytes, 0, out, a.toInt(), minOf(bytes.size, out.size - a.toInt())) }
                at = b + 1
            }
            parts.awaitAll()
        }
        out
    }

    private class Held(val bytes: ByteArray, val etag: String?, val lastMod: String?)
    private val held = object : LinkedHashMap<String, Held>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Held>) = size > 32
    }

    /**
     * GET that asks the server whether [url] changed since the last call (ETag or Last-Modified),
     * so it can be polled often. Returns the body and whether it is new.
     */
    suspend fun revalidate(url: String, headers: Map<String, String> = emptyMap()): Pair<ByteArray, Boolean> = withContext(Dispatchers.IO) {
        val old = synchronized(held) { held[url] }
        val rb = Request.Builder().url(url).header("Cache-Control", "no-cache")
        headers.forEach { (k, v) -> rb.header(k, v) }
        old?.etag?.let { rb.header("If-None-Match", it) }
        old?.lastMod?.let { rb.header("If-Modified-Since", it) }
        http.newCall(rb.build()).execute().use { r ->
            if (r.code == 304 && old != null) return@withContext old.bytes to false
            if (!r.isSuccessful) throw IOException("HTTP ${r.code} for $url")
            val b = r.body!!.bytes()
            val changed = old == null || !old.bytes.contentEquals(b)
            synchronized(held) { held[url] = Held(b, r.header("ETag"), r.header("Last-Modified")) }
            b to changed
        }
    }

    /** Conditional GET: returns null when the server says nothing changed (304). */
    suspend fun conditional(url: String, etag: String?, headers: Map<String, String>): Pair<String, String?>? = withContext(Dispatchers.IO) {
        val rb = Request.Builder().url(url)
        headers.forEach { (k, v) -> rb.header(k, v) }
        if (etag != null) rb.header("If-None-Match", etag)
        http.newCall(rb.build()).execute().use { r ->
            if (r.code == 304) return@withContext null
            if (!r.isSuccessful) throw IOException("HTTP ${r.code} for $url")
            r.body!!.string() to r.header("ETag")
        }
    }

    /** Lists "folders" (common prefixes) under [prefix]. */
    suspend fun s3Prefixes(bucket: String, prefix: String): List<String> {
        val xml = text("https://$bucket.s3.amazonaws.com/?list-type=2&delimiter=/&prefix=" + enc(prefix))
        return Regex("<Prefix>([^<]+)</Prefix>").findAll(xml).map { it.groupValues[1] }.filter { it != prefix }.toList()
    }

    /** Lists keys in a public S3 bucket (ascending), following continuation. */
    suspend fun s3List(
        bucket: String, prefix: String, startAfter: String? = null, maxPages: Int = 5, maxKeys: Int? = null,
        base: String = "https://$bucket.s3.amazonaws.com/",
    ): List<String> {
        val out = ArrayList<String>()
        var token: String? = null
        var pages = 0
        do {
            val q = StringBuilder(base).append("?list-type=2&prefix=").append(enc(prefix))
            if (maxKeys != null) q.append("&max-keys=").append(maxKeys)
            if (token != null) q.append("&continuation-token=").append(enc(token))
            else if (startAfter != null) q.append("&start-after=").append(enc(startAfter))
            val xml = text(q.toString())
            KEY.findAll(xml).forEach { out += it.groupValues[1] }
            token = if (xml.contains("<IsTruncated>true")) TOKEN.find(xml)?.groupValues?.get(1) else null
        } while (token != null && ++pages < maxPages)
        return out
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private val KEY = Regex("<Key>([^<]+)</Key>")
    private val TOKEN = Regex("<NextContinuationToken>([^<]+)</NextContinuationToken>")
}

data class FrameRef(val key: String, val timeMs: Long)

/** NEXRAD Level 3 products from NOAA's open-data bucket on AWS. */
object RadarFeed {
    private const val BUCKET = "unidata-nexrad-level3"
    private val dayFmt = SimpleDateFormat("yyyy_MM_dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    private val keyFmt = SimpleDateFormat("yyyy_MM_dd_HH_mm_ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }

    private val cache = object : LinkedHashMap<String, RadarFrame>(32, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, RadarFrame>) = size > 36
    }

    fun timeOf(key: String): Long? = runCatching {
        synchronized(keyFmt) { keyFmt.parse(key.substringAfter('_').substringAfter('_'))!!.time }
    }.getOrNull()

    /** Most recent [count] frames, newest last. */
    suspend fun latest(site3: String, code: String, count: Int): List<FrameRef> {
        val now = System.currentTimeMillis()
        val out = ArrayList<FrameRef>()
        for (back in 0..1) {
            val day = synchronized(dayFmt) { dayFmt.format(now - back * 86_400_000L) }
            val keys = Net.s3List(BUCKET, "${site3}_${code}_$day")
            out.addAll(0, keys.mapNotNull { k -> timeOf(k)?.let { FrameRef(k, it) } })
            if (out.size >= count) break
        }
        return out.sortedBy { it.timeMs }.takeLast(count)
    }

    /** Frames newer than [after]. */
    suspend fun since(site3: String, code: String, after: FrameRef?): List<FrameRef> {
        val day = synchronized(dayFmt) { dayFmt.format(System.currentTimeMillis()) }
        val keys = Net.s3List(BUCKET, "${site3}_${code}_$day", startAfter = after?.key)
        return keys.mapNotNull { k -> timeOf(k)?.let { FrameRef(k, it) } }.filter { after == null || it.timeMs > after.timeMs }
    }

    fun cached(key: String): RadarFrame? = synchronized(cache) { cache[key] }

    suspend fun load(ref: FrameRef, product: Product): RadarFrame {
        cached(ref.key)?.let { return it }
        val bytes = Net.bytes("https://$BUCKET.s3.amazonaws.com/${ref.key}")
        val f = withContext(Dispatchers.Default) { Level3.decode(bytes, ref.key, product, ref.timeMs) }
        synchronized(cache) { cache[ref.key] = f }
        return f
    }
}

/**
 * Total lightning from the GOES-East (G19) and GOES-West (G18) Geostationary Lightning
 * Mappers. NOAA publishes a file every 20 seconds; it lands in the bucket within ~10 s.
 */
class LightningFeed {
    private val lastKey = HashMap<String, String>()
    private val flashes = ArrayList<Flash>()
    private val gate = Semaphore(4)
    private var lastWindowMs = 0L

    class Result(val all: List<Flash>, val fresh: List<Flash>)

    /** End time of the newest GOES-East file fetched (files cover 20 s each). */
    @Volatile var newestEndMs = 0L
        private set

    /** Returns all flashes newer than [windowMs] plus the ones that just arrived. */
    /**
     * [box] is the map with a margin round it (see [dev.squall.map.Prefetch]) and [around] the
     * phone's position: lightning outside GOES's view is loaded for both, so it's there on panning.
     */
    suspend fun poll(windowMs: Long, west: Boolean, box: DoubleArray? = null, around: List<Pair<Double, Double>> = emptyList()): Result = coroutineScope {
        val now = System.currentTimeMillis()
        // Europe, Africa and the Middle East, from Meteosat's Lightning Imager: at most once a minute.
        val tiles = Mtg.tilesFor(box, around)
        val europe = async {
            if (tiles.isEmpty()) emptyList()
            // Fetched again once a minute, or straight away when the area takes in other tiles.
            else if (now - mtgAt < 60_000 && windowMs <= mtgWindow && tiles == mtgTiles) mtgLast.filter { it.seenMs >= now - windowMs }
            else runCatching { mtg.poll(windowMs, tiles) }.getOrDefault(mtgLast)
                .also { mtgLast = it; mtgAt = now; mtgWindow = windowMs; mtgTiles = tiles }
        }
        // A longer window than last time (loop history): list again from the new edge so the
        // older files get fetched; already-fetched files are skipped via [done].
        synchronized(done) { if (windowMs > lastWindowMs) lastKey.clear(); lastWindowMs = windowMs }
        val sats = if (west) listOf("noaa-goes19", "noaa-goes18") else listOf("noaa-goes19")
        val jobs = sats.map { bucket -> async { fetchNew(bucket, now, windowMs, west) } }
        // Northern Europe: FMI's live strikes, every 30 s while the area or the phone comes within 500 km.
        val fmiWanted = around.any { (la, lo) -> Fmi.near(la, lo) } ||
            box?.let { dev.squall.map.Prefetch.intersects(it, 49.5, 76.0, -4.5, 44.0) } == true
        val north = async {
            if (!fmiWanted) emptyList()
            else if (now - fmiAt < 30_000 && windowMs <= fmiWindow) fmiLast.filter { it.seenMs >= now - windowMs }
            else runCatching { fmi.poll(windowMs) }.getOrDefault(fmiLast).also { fmiLast = it; fmiAt = now; fmiWindow = windowMs }
        }
        val fresh = jobs.awaitAll().flatten()
        // Where FMI detects, its strikes replace Meteosat's late maps.
        val eu = if (!fmiWanted) europe.await()
            else europe.await().filter { !Fmi.covers(it.lat.toDouble(), it.lon.toDouble()) } + north.await()
        synchronized(flashes) {
            flashes.addAll(fresh)
            val cut = now - windowMs
            flashes.removeAll { it.seenMs < cut }
            Result(ArrayList(flashes) + eu, fresh)
        }
    }

    private val mtg = Mtg.Feed()
    @Volatile private var mtgLast: List<Flash> = emptyList()
    @Volatile private var mtgAt = 0L
    @Volatile private var mtgWindow = 0L
    @Volatile private var mtgTiles: Set<Pair<Int, Int>> = emptySet()
    private val fmi = Fmi.Feed()
    @Volatile private var fmiLast: List<Flash> = emptyList()
    @Volatile private var fmiAt = 0L
    @Volatile private var fmiWindow = 0L

    private suspend fun fetchNew(bucket: String, now: Long, windowMs: Long, west: Boolean): List<Flash> = coroutineScope {
        val since = now - windowMs - 20_000
        val sat = if (bucket.endsWith("18")) "G18" else "G19"
        val keys = ArrayList<String>()
        // Keys sort by scan start time, so listing can begin right at the window edge.
        val hours = LinkedHashSet<String>()
        var t = since
        while (t < now + 3_600_000L) { hours += hourPrefix(minOf(t, now)); t += 3_600_000L }
        for (h in hours) {
            val edge = h + "OR_GLM-L2-LCFA_${sat}_s" + synchronized(stampFmt) { stampFmt.format(since) }
            val after = maxOf(edge, lastKey["$bucket|$h"] ?: "")
            keys += Net.s3List(bucket, h, startAfter = after)
        }
        val want = synchronized(done) { keys.filter { it !in done } }.sortedDescending()
        val isWest = bucket.endsWith("18")
        want.map { k ->
            async {
                gate.withPermit {
                    runCatching {
                        val b = Net.bytes("https://$bucket.s3.amazonaws.com/$k")
                        val list = withContext(Dispatchers.Default) { Glm.parse(b, Glm.startTimeMs(k)!!) }
                        synchronized(done) { done += k }
                        if (sat == "G19") Glm.startTimeMs(k)?.let { st -> if (st + 20_000 > newestEndMs) newestEndMs = st + 20_000 }
                        list
                    }.getOrDefault(emptyList())
                }
            }
        }.awaitAll().flatten().also {
            // Only skip ahead in an hour's listing once everything up to that point is in hand,
            // so past hours of the loop history aren't listed again on every poll.
            synchronized(done) {
                for (h in hours) {
                    val inHour = want.filter { it.startsWith(h) }
                    if (inHour.isNotEmpty() && inHour.all { it in done }) lastKey["$bucket|$h"] = maxOf(lastKey["$bucket|$h"] ?: "", inHour.first())
                }
                if (lastKey.size > 64) lastKey.keys.removeAll { k -> hours.none { k.endsWith("|$it") } }
                if (done.size > 2000) done.removeAll { (Glm.startTimeMs(it) ?: 0) < since }
            }
        }.filter { f ->
            // With both satellites on, split coverage at 110°W so flashes aren't doubled.
            if (!west) true else if (isWest) f.lon < -110f else f.lon >= -110f
        }
    }

    fun reset() {
        synchronized(flashes) { flashes.clear() }
        synchronized(done) { done.clear(); lastKey.clear() }
        mtg.reset(); mtgLast = emptyList(); mtgAt = 0L
        fmi.reset(); fmiLast = emptyList(); fmiAt = 0L
    }

    private val done = HashSet<String>()
    private val stampFmt = SimpleDateFormat("yyyyDDDHHmmss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    private val hourFmt = SimpleDateFormat("yyyy/DDD/HH", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    private fun hourPrefix(ms: Long) = "GLM-L2-LCFA/" + synchronized(hourFmt) { hourFmt.format(ms) } + "/"
}

/** An active NWS warning with a polygon. */
class Alert(
    val id: String,
    val event: String,
    val headline: String,
    val description: String,
    val instruction: String,
    val expiresMs: Long,
    val rings: List<List<Pair<Double, Double>>>, // (lat, lon)
    val tags: List<String>,
    val argb: Int,
    /** Warning level, 1 (minor) to 4 (extreme), for warnings ranked that way (DWD); 0 for NWS. */
    val level: Int = 0,
    /** The issuer's hazard group (DWD: WIND, THUNDERSTORM, …). */
    val group: String? = null,
    /** Credit line for warnings from outside the NWS. */
    val source: String? = null,
    /** When the issuer sent it, if known. */
    val sentMs: Long = 0,
    /** The issuer's own page for this warning. */
    val web: String? = null,
    /** Where the full warning (CAP) can be fetched, when the list only gives a summary. */
    val detailUrl: String? = null,
)

object AlertFeed {
    const val USER_AGENT = "Squall (github.com/Unpiloted0852/Squall)"

    val events = listOf(
        "Tornado Warning", "Severe Thunderstorm Warning", "Flash Flood Warning",
        "Special Marine Warning", "Snow Squall Warning", "Extreme Wind Warning",
    )

    private val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)

    private var etag: String? = null
    /** The warnings from the last call that got any, for a second reader in the same process. */
    @Volatile var last: List<Alert>? = null; private set

    /** Active warnings, whether or not they changed since the last call. */
    suspend fun current(): List<Alert> = fetch() ?: last ?: emptyList()

    /** Active warnings, or null if nothing changed since the last call. */
    suspend fun fetch(): List<Alert>? {
        val url = "https://api.weather.gov/alerts/active?status=actual&event=" +
            events.joinToString(",") { URLEncoder.encode(it, "UTF-8") }
        val (body, tag) = Net.conditional(url, etag, mapOf("User-Agent" to USER_AGENT, "Accept" to "application/geo+json"))
            ?: return null
        val json = JSONObject(body)
        val feats = json.optJSONArray("features") ?: return emptyList<Alert>().also { last = it }
        val out = ArrayList<Alert>()
        for (i in 0 until feats.length()) {
            val f = feats.getJSONObject(i)
            val geom = f.optJSONObject("geometry") ?: continue
            val p = f.getJSONObject("properties")
            val rings = ArrayList<List<Pair<Double, Double>>>()
            when (geom.optString("type")) {
                "Polygon" -> addPoly(geom.getJSONArray("coordinates"), rings)
                "MultiPolygon" -> { val mp = geom.getJSONArray("coordinates"); for (k in 0 until mp.length()) addPoly(mp.getJSONArray(k), rings) }
            }
            if (rings.isEmpty()) continue
            val params = p.optJSONObject("parameters")
            fun param(n: String) = params?.optJSONArray(n)?.optString(0)?.takeIf { it.isNotBlank() }
            val tags = listOfNotNull(
                param("tornadoDetection")?.let { "Tornado: ${it.lowercase()}" },
                param("tornadoDamageThreat")?.let { "Damage threat: ${it.lowercase()}" },
                param("maxHailSize")?.let { "Hail: $it in" },
                param("maxWindGust")?.let { "Wind: $it" },
                param("thunderstormDamageThreat")?.let { "Damage threat: ${it.lowercase()}" },
                param("flashFloodDamageThreat")?.let { "Damage threat: ${it.lowercase()}" },
            )
            val event = p.optString("event")
            val emergency = param("tornadoDamageThreat") == "CATASTROPHIC"
            val pds = param("tornadoDamageThreat") == "CONSIDERABLE" || param("thunderstormDamageThreat") == "DESTRUCTIVE"
            val color = when {
                event == "Tornado Warning" && emergency -> 0xFFFF2BD6.toInt()
                event == "Tornado Warning" -> 0xFFFF2B2B.toInt()
                event == "Severe Thunderstorm Warning" && pds -> 0xFFFF8C00.toInt()
                event == "Severe Thunderstorm Warning" -> 0xFFFFD21F.toInt()
                event == "Flash Flood Warning" -> 0xFF2BE35A.toInt()
                event == "Special Marine Warning" -> 0xFFFFA64D.toInt()
                event == "Snow Squall Warning" -> 0xFF8FD8FF.toInt()
                else -> 0xFFFF66CC.toInt()
            }
            val exp = runCatching { synchronized(isoFmt) { isoFmt.parse(p.optString("expires"))!!.time } }.getOrDefault(0L)
            out += Alert(f.optString("id"), event, p.optString("headline"), p.optString("description"),
                p.optString("instruction").takeIf { it != "null" } ?: "", exp, rings, tags, color)
        }
        // Draw order: least to most severe, so tornado outlines end up on top.
        val rank = mapOf("Tornado Warning" to 9, "Extreme Wind Warning" to 8, "Severe Thunderstorm Warning" to 6)
        etag = tag
        return out.sortedBy { rank[it.event] ?: 1 }.also { last = it }
    }

    private fun addPoly(poly: JSONArray, rings: MutableList<List<Pair<Double, Double>>>) {
        if (poly.length() == 0) return
        val r = poly.getJSONArray(0)
        rings += (0 until r.length()).map { val c = r.getJSONArray(it); c.getDouble(1) to c.getDouble(0) }
    }
}

/**
 * Streams Level 2 radials for one radar from NOAA's real-time chunk bucket. A new chunk
 * (about 60° of one sweep) lands every few seconds, roughly a second behind the antenna.
 */
object LiveRadarFeed {
    private const val BUCKET = "unidata-nexrad-level2-chunks"

    private suspend fun currentVolume(icao: String): Int? {
        val nums = Net.s3Prefixes(BUCKET, "$icao/").mapNotNull { it.removePrefix("$icao/").trimEnd('/').toIntOrNull() }.sorted()
        if (nums.isEmpty()) return null
        // Volume numbers wrap at 999 and the bucket keeps about two days, so the folders form one
        // run with a single hole: the newest volume sits just before the widest gap (counting
        // round the wrap). Check its neighbours and the ends too, and let start times decide.
        var cut = nums.lastIndex
        var widest = nums.first() + 999 - nums.last()
        for (i in 0 until nums.lastIndex) {
            val g = nums[i + 1] - nums[i]
            if (g > widest) { widest = g; cut = i }
        }
        val cands = (listOf(cut - 1, cut, cut + 1).filter { it in nums.indices }.map { nums[it] } +
            nums.takeLast(2) + nums.take(2)).distinct()
        return coroutineScope {
            cands.map { n -> async { n to Net.s3List(BUCKET, "$icao/$n/", maxKeys = 1, maxPages = 1).firstOrNull() } }
                .awaitAll().filter { it.second != null }
                .maxByOrNull { it.second!!.substringAfterLast('/').take(15) }?.first
        }
    }

    /**
     * Calls [onChunk] with each new chunk's radials, in order, forever. [newVolume] is true
     * on the first chunk of a volume scan. Starts at the newest chunk rather than replaying
     * the whole volume: the sweep is seeded from Level 3 instead.
     */
    suspend fun stream(icao: String, enc: Level2.Enc, onChunk: suspend (List<L2Radial>, Boolean) -> Unit): Unit =
        stream(icao, listOf(enc)) { rads, newVol -> onChunk(rads[0], newVol) }

    /** As [stream], decoding each chunk once per encoding in [encs] (split view shows two moments of one stream). */
    suspend fun stream(icao: String, encs: List<Level2.Enc>, onChunk: suspend (List<List<L2Radial>>, Boolean) -> Unit): Unit = coroutineScope {
        var vol = currentVolume(icao) ?: throw IOException("No live stream for $icao")
        var last: String? = Net.s3List(BUCKET, "$icao/$vol/").let { if (it.size >= 2) it[it.size - 2] else null }
        var idle = 0
        while (true) {
            val keys = runCatching { Net.s3List(BUCKET, "$icao/$vol/", startAfter = last) }.getOrDefault(emptyList())
            if (keys.isEmpty()) {
                // Missed the end marker or the radar paused: re-find the current volume now and then.
                if (++idle % 15 == 0) currentVolume(icao)?.let { if (it != vol) { vol = it; last = null } }
                kotlinx.coroutines.delay(2_000)
                continue
            }
            idle = 0
            val gate = Semaphore(4)
            val bodies = keys.map { k -> async { gate.withPermit { runCatching { Net.bytes("https://$BUCKET.s3.amazonaws.com/$k") }.getOrNull() } } }
            for ((i, k) in keys.withIndex()) {
                val b = bodies[i].await()
                if (b != null) {
                    val rad = withContext(Dispatchers.Default) { encs.map { enc -> runCatching { Level2.parseChunk(b, enc) }.getOrDefault(emptyList()) } }
                    onChunk(rad, k.endsWith("-S"))
                }
                last = k
                if (k.endsWith("-E")) { vol = vol % 999 + 1; last = null; break }
            }
        }
    }
}
