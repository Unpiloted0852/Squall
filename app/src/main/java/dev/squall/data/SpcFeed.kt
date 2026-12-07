package dev.squall.data

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/** A shaded area on the map: a watch or an outlook category. Rings are (lat, lon); holes may be included. */
class MapArea(
    val name: String,
    /** Fill colour (alpha set when drawing) and outline colour. */
    val fill: Int, val stroke: Int,
    val rings: List<List<LatLon2>>,
    /** End of the valid time, or 0. */
    val endsMs: Long = 0L,
    /** NWS alert for a watch, to show its text when tapped. */
    val alertUrl: String? = null,
    /** Draw order within its layer: higher on top. */
    val rank: Int = 0,
)

/** A preliminary local storm report collected by the Storm Prediction Center. */
class StormReport(
    /** 'T' tornado, 'W' wind, 'H' hail. */
    val type: Char,
    val timeMs: Long,
    val lat: Double, val lon: Double,
    /** Hail size in inches, wind speed in mph, or an EF rating; "UNK" when not known. */
    val magnitude: String,
    val location: String, val county: String, val state: String,
    val comments: String,
)

/**
 * Severe weather outlooks, watches and reports, all keyless: watches as their official
 * county areas from NOAA's NWS map service, the day 1 categorical outlook and today's
 * preliminary storm reports from the Storm Prediction Center.
 */
object SpcFeed {
    private val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)

    /** The last watches and outlook read, for a second reader in the same process. */
    @Volatile var lastWatches: List<MapArea>? = null; private set
    @Volatile var lastOutlook: List<MapArea>? = null; private set
    suspend fun currentWatches(): List<MapArea> = watches() ?: lastWatches ?: emptyList()
    suspend fun currentOutlook(): List<MapArea> = outlook() ?: lastOutlook ?: emptyList()

    /** Active tornado and severe thunderstorm watches, one area per watch; null when unchanged since the last call. */
    suspend fun watches(): List<MapArea>? {
        val url = "https://mapservices.weather.noaa.gov/eventdriven/rest/services/WWA/watch_warn_adv/MapServer/1/query" +
            "?where=phenom+IN+(%27TO%27,%27SV%27)+AND+sig=%27A%27&outFields=phenom,event,ends,expiration,url" +
            "&returnGeometry=true&geometryPrecision=3&maxAllowableOffset=0.005&f=geojson"
        val (body, changed) = Net.revalidate(url, mapOf("User-Agent" to AlertFeed.USER_AGENT))
        if (!changed) return null
        val json = JSONObject(String(body))
        val feats = json.optJSONArray("features") ?: return emptyList<MapArea>().also { lastWatches = it }
        // Each feature is one county or zone of a watch; gather them by watch.
        class W(val tornado: Boolean, val num: String) { val rings = ArrayList<List<LatLon2>>(); var ends = 0L; var url: String? = null }
        val by = LinkedHashMap<String, W>()
        for (i in 0 until feats.length()) {
            val f = feats.getJSONObject(i)
            val p = f.optJSONObject("properties") ?: continue
            val phen = p.optString("phenom"); val num = p.optString("event")
            val w = by.getOrPut("$phen$num") { W(phen == "TO", num.trimStart('0')) }
            w.rings += rings(f.optJSONObject("geometry"))
            val end = time(p.optString("ends")).takeIf { it > 0 } ?: time(p.optString("expiration"))
            if (end > w.ends) w.ends = end
            if (w.url == null) w.url = p.optString("url").takeIf { it.startsWith("https://api.weather.gov/") }
        }
        return by.values.filter { it.rings.isNotEmpty() }.map { w ->
            if (w.tornado) MapArea("Tornado Watch ${w.num}", 0xFFFFE135.toInt(), 0xFFFFE135.toInt(), w.rings, w.ends, w.url, 2)
            else MapArea("Severe Thunderstorm Watch ${w.num}", 0xFFDB7093.toInt(), 0xFFDB7093.toInt(), w.rings, w.ends, w.url, 1)
        }.sortedBy { it.rank }.also { lastWatches = it }
    }

    /** The day 1 categorical convective outlook, lowest category first; null when unchanged since the last call. */
    suspend fun outlook(): List<MapArea>? {
        val (body, changed) = Net.revalidate("https://www.spc.noaa.gov/products/outlook/day1otlk_cat.nolyr.geojson")
        if (!changed) return null
        val json = JSONObject(String(body))
        val feats = json.optJSONArray("features") ?: return emptyList<MapArea>().also { lastOutlook = it }
        val out = ArrayList<MapArea>()
        for (i in 0 until feats.length()) {
            val f = feats.getJSONObject(i)
            val p = f.optJSONObject("properties") ?: continue
            val r = rings(f.optJSONObject("geometry"))
            if (r.isEmpty()) continue
            out += MapArea(
                p.optString("LABEL2").ifBlank { p.optString("LABEL") },
                color(p.optString("fill"), 0xFFC1E9C1.toInt()), color(p.optString("stroke"), 0xFF55BB55.toInt()),
                r, time(p.optString("EXPIRE_ISO")), null, p.optInt("DN"),
            )
        }
        return out.sortedBy { it.rank }.also { lastOutlook = it }
    }

    /** Today's preliminary storm reports (the SPC day runs 12Z to 12Z), oldest first; null when unchanged since the last call. */
    suspend fun reports(): List<StormReport>? {
        val (body, changed) = Net.revalidate("https://www.spc.noaa.gov/climo/reports/today_filtered.csv")
        if (!changed) return null
        val csv = String(body)
        // The day's reports began at the most recent 12Z.
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            if (get(Calendar.HOUR_OF_DAY) < 12) add(Calendar.DAY_OF_MONTH, -1)
            set(Calendar.HOUR_OF_DAY, 12); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        val start = cal.timeInMillis
        val out = ArrayList<StormReport>()
        var type = 'T'
        for (line in csv.lineSequence()) {
            if (line.isBlank()) continue
            if (line.startsWith("Time,")) {
                type = when (line.split(',').getOrNull(1)) { "F_Scale" -> 'T'; "Speed" -> 'W'; "Size" -> 'H'; else -> '?' }
                continue
            }
            val c = splitCsv(line)
            if (c.size < 8 || type == '?') continue
            val hhmm = c[0].toIntOrNull() ?: continue
            val minutes = (hhmm / 100) * 60 + hhmm % 100
            // Times run from 1200 to 2359, then 0000 to 1159 of the next UTC day.
            val t = start + (if (hhmm >= 1200) minutes - 720 else minutes + 720) * 60_000L
            val lat = c[5].toDoubleOrNull() ?: continue; val lon = c[6].toDoubleOrNull() ?: continue
            val mag = when (type) {
                'H' -> c[1].toIntOrNull()?.let { "%.2f".format(Locale.US, it / 100.0) } ?: c[1]
                else -> c[1]
            }
            out += StormReport(type, t, lat, lon, mag, c[2], c[3], c[4], c.drop(7).joinToString(","))
        }
        return out.sortedBy { it.timeMs }
    }

    private fun splitCsv(l: String): List<String> {
        val out = ArrayList<String>(); val sb = StringBuilder(); var q = false
        for (ch in l) when {
            ch == '"' -> q = !q
            ch == ',' && !q -> { out += sb.toString(); sb.setLength(0) }
            else -> sb.append(ch)
        }
        out += sb.toString()
        return out
    }

    private fun rings(g: JSONObject?): List<List<LatLon2>> {
        g ?: return emptyList()
        val out = ArrayList<List<LatLon2>>()
        fun poly(p: JSONArray) { for (k in 0 until p.length()) { val r = p.getJSONArray(k); out += (0 until r.length()).map { val c = r.getJSONArray(it); c.getDouble(1) to c.getDouble(0) } } }
        when (g.optString("type")) {
            "Polygon" -> poly(g.getJSONArray("coordinates"))
            "MultiPolygon" -> { val mp = g.getJSONArray("coordinates"); for (k in 0 until mp.length()) poly(mp.getJSONArray(k)) }
        }
        return out.filter { it.size >= 3 }
    }

    private fun time(s: String): Long = if (s.isBlank() || s == "null") 0L else runCatching { synchronized(iso) { iso.parse(s)!!.time } }.getOrDefault(0L)

    private fun color(hex: String, def: Int): Int = runCatching { (0xFF000000.toInt()) or hex.removePrefix("#").toInt(16) }.getOrDefault(def)
}
