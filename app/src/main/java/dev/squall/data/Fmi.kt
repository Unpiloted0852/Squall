package dev.squall.data

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Live lightning for Northern Europe from the Finnish Meteorological Institute's open data
 * (NORDLIS network, CC BY 4.0, no key): individual strikes, mostly cloud-to-ground, with their
 * true time and position. Inside [covers] these replace Meteosat's late 5-minute maps.
 */
object Fmi {
    private const val WFS = "https://opendata.fmi.fi/wfs?service=WFS&version=2.0.0&request=getFeature" +
        "&storedquery_id=fmi::observations::lightning::simple&parameters=peak_current"

    /** Where the network detects well: the Nordic and Baltic countries and their seas. */
    fun covers(lat: Double, lon: Double): Boolean = lat in 54.0..71.5 && lon in 4.5..35.0

    /** Within [km] of that area: worth fetching for a map or phone there. */
    fun near(lat: Double, lon: Double, km: Double = 500.0): Boolean {
        val la = lat.coerceIn(54.0, 71.5); val lo = lon.coerceIn(4.5, 35.0)
        return dev.squall.map.Earth.distanceKm(lat, lon, la, lo) < km
    }

    private val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }

    fun url(startMs: Long): String = WFS + "&starttime=" + synchronized(iso) { iso.format(startMs) }

    private val ELEMENT = Regex("<gml:pos>([-\\d.]+) ([-\\d.]+)\\s*</gml:pos>[\\s\\S]*?<BsWfs:Time>([^<]+)</BsWfs:Time>")

    /** Strikes in a response, those outside [covers] left out. */
    fun parse(xml: String): List<Flash> = ELEMENT.findAll(xml).mapNotNull { m ->
        val lat = m.groupValues[1].toDoubleOrNull() ?: return@mapNotNull null
        val lon = m.groupValues[2].toDoubleOrNull() ?: return@mapNotNull null
        if (!covers(lat, lon)) return@mapNotNull null
        val t = runCatching { synchronized(iso) { iso.parse(m.groupValues[3])!!.time } }.getOrNull() ?: return@mapNotNull null
        Flash(lat.toFloat(), lon.toFloat(), t)
    }.toList()

    /** Keeps the strikes already fetched, so each poll asks only for the last few minutes. */
    class Feed {
        private val strikes = LinkedHashMap<String, Flash>()
        private var polledAt = 0L
        private var span = 0L

        /**
         * Strikes from the last [windowMs]. A strike that turns up more than a minute after it
         * happened counts its time on the map from when it arrived, as Meteosat's do.
         */
        suspend fun poll(windowMs: Long): List<Flash> {
            val now = System.currentTimeMillis()
            val cold = polledAt == 0L || windowMs > span
            // Strikes can be filed a little late: look back a few minutes past the last poll.
            val from = if (cold) now - windowMs else polledAt - 5 * 60_000L
            val got = parse(Net.text(url(from)))
            synchronized(strikes) {
                for (f in got) {
                    val k = "${f.timeMs}|${f.lat}|${f.lon}"
                    if (k in strikes) continue
                    if (!cold && now - f.timeMs > 60_000) f.showMs = now
                    strikes[k] = f
                }
                polledAt = now
                if (cold) span = windowMs
                strikes.values.removeAll { it.seenMs < now - windowMs }
                return ArrayList(strikes.values)
            }
        }

        fun reset() { synchronized(strikes) { strikes.clear(); polledAt = 0L; span = 0L } }
    }
}
