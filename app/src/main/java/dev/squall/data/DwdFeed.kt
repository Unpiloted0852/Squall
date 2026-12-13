package dev.squall.data

import java.io.ByteArrayInputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * Official weather warnings for Germany from the Deutscher Wetterdienst (opendata.dwd.de, CC BY 4.0,
 * no key). DWD publishes every warning in force as CAP files, one zip per language, with the warned
 * area drawn as polygons (municipalities merged) and holes given as exclude polygons.
 */
object DwdFeed {
    private const val BASE = "https://opendata.dwd.de/weather/alerts/cap/COMMUNEUNION_DWD_STAT/" +
        "Z_CAP_C_EDZW_LATEST_PVW_STATUS_PREMIUMDWD_COMMUNEUNION_"

    const val SOURCE = "Deutscher Wetterdienst (CC BY 4.0). Areas © GeoBasis-DE / BKG"

    /** Whether DWD warns for (lat, lon): Germany's extent, with a little to spare. */
    fun covers(lat: Double, lon: Double) = lat in 47.0..55.3 && lon in 5.6..15.3

    /** Worth fetching for a map centred at (lat, lon): Germany or near enough to see it. */
    fun near(lat: Double, lon: Double) = lat in 43.0..59.0 && lon in 0.0..21.0

    @Volatile var last: List<Alert>? = null; private set

    /** Warnings in force, whether or not they changed since the last call. */
    suspend fun current(): List<Alert> = fetch() ?: last ?: emptyList()

    /** Warnings in force, or null if nothing changed since the last call. */
    suspend fun fetch(): List<Alert>? {
        val (zip, changed) = Net.revalidate(BASE + language() + ".zip", mapOf("User-Agent" to AlertFeed.USER_AGENT))
        if (!changed && last != null) return null
        return parseZip(zip).also { last = it }
    }

    /** DWD writes the warnings in German, English, French and Spanish. */
    private fun language() = when (Locale.getDefault().language) { "de" -> "DE"; "fr" -> "FR"; "es" -> "ES"; else -> "EN" }

    fun parseZip(zip: ByteArray, now: Long = System.currentTimeMillis()): List<Alert> {
        val out = ArrayList<Alert>()
        ZipInputStream(ByteArrayInputStream(zip)).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (e.name.endsWith(".xml")) parse(String(z.readBytes(), Charsets.UTF_8), now)?.let { out += it }
            }
        }
        // Draw order: least to most severe, so the worst outlines end up on top.
        return out.sortedWith(compareBy<Alert> { it.level }.thenBy { it.expiresMs })
    }

    private val dateFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)

    /** One CAP alert, or null if it isn't a live warning with an area. */
    fun parse(xml: String, now: Long = System.currentTimeMillis()): Alert? {
        fun tag(name: String, s: String = xml) = Regex("<$name>([\\s\\S]*?)</$name>").find(s)?.groupValues?.get(1)?.let(::unescape)
        if (tag("status") != "Actual" || tag("msgType") == "Cancel") return null
        val info = tag("info") ?: return null
        fun code(name: String) = Regex("<valueName>$name</valueName>\\s*<value>([^<]*)</value>").find(info)?.groupValues?.get(1)?.let(::unescape)
        val expires = tag("expires", info)?.let { s -> runCatching { synchronized(dateFmt) { dateFmt.parse(s)!!.time } }.getOrNull() } ?: 0L
        if (expires in 1 until now) return null

        val rings = ArrayList<List<Pair<Double, Double>>>()
        fun ring(s: String) = s.trim().split(Regex("\\s+")).mapNotNull { p ->
            val c = p.split(','); if (c.size < 2) null else c[0].toDoubleOrNull()?.let { la -> c[1].toDoubleOrNull()?.let { lo -> la to lo } }
        }.takeIf { it.size >= 3 }
        Regex("<polygon>([^<]*)</polygon>").findAll(info).forEach { m -> ring(m.groupValues[1])?.let { rings += it } }
        // Holes: an even-odd test over all the rings leaves these out.
        Regex("<valueName>EXCLUDE_POLYGON</valueName>\\s*<value>([^<]*)</value>").findAll(info).forEach { m -> ring(m.groupValues[1])?.let { rings += it } }
        if (rings.isEmpty()) return null

        val level = when (tag("severity", info)) { "Minor" -> 1; "Moderate" -> 2; "Severe" -> 3; "Extreme" -> 4; else -> 0 }
        val argb = code("AREA_COLOR")?.trim()?.split(Regex("\\s+"))?.mapNotNull { it.toIntOrNull() }?.takeIf { it.size == 3 }
            ?.let { (r, g, b) -> (0xFF shl 24) or (r shl 16) or (g shl 8) or b }
            ?: when (level) { 1 -> 0xFFFFEB3B; 2 -> 0xFFFB8C00; 3 -> 0xFFE53935; else -> 0xFF880E4F }.toInt()
        val event = tag("event", info).orEmpty().let { e ->
            // English comes in lower case ("gale-force gusts"), German in capitals ("STURMBÖEN").
            if (e.any { it.isLowerCase() }) e.replaceFirstChar { it.titlecase(Locale.getDefault()) }
            else e.lowercase(Locale.GERMAN).split(' ').joinToString(" ") { w -> w.replaceFirstChar { it.titlecase(Locale.GERMAN) } }
        }.ifBlank { "Warning" }
        val params = Regex("<parameter>\\s*<valueName>([^<]*)</valueName>\\s*<value>([^<]*)</value>").findAll(info).map { m ->
            val v = unescape(m.groupValues[2]).replace(Regex("\\[([^]]*)]"), "$1").replace(Regex("\\s+"), " ").trim()
            unescape(m.groupValues[1]).replaceFirstChar { it.titlecase(Locale.getDefault()) } + " " + v
        }.toList()
        return Alert(
            id = tag("identifier") ?: "", event = event, headline = tag("headline", info).orEmpty(),
            description = tag("description", info).orEmpty(), instruction = tag("instruction", info).orEmpty(),
            expiresMs = expires, rings = rings, tags = params, argb = argb,
            level = level, group = code("GROUP"), source = SOURCE,
        )
    }

    private fun unescape(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
        .replace("&apos;", "'").replace("&#xD;", "").replace("&amp;", "&")
}
