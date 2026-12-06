package dev.squall.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Engineering status of a US radar from api.weather.gov/radar/stations: the same numbers the NWS
 * shows on its NEXRAD status pages (VCP, RDA state, latency, transmitter readings, alarms).
 */
object RadarInfo {
    class Section(val title: String, val rows: List<Pair<String, String>>)
    /** A Free Text Message (FTM): the site's own note about outages, maintenance or degraded data. */
    class Message(val timeMs: Long, val text: String)

    /** Latest free text messages for a radar, newest first, from the last [days] days. */
    suspend fun freeText(icao: String, days: Int = 30, max: Int = 3): List<Message> = withContext(Dispatchers.IO) {
        val h = mapOf("User-Agent" to AlertFeed.USER_AGENT, "Accept" to "application/ld+json")
        val list = JSONObject(Net.text("https://api.weather.gov/products/types/FTM/locations/${icao.substring(1)}", h)).optJSONArray("@graph")
            ?: return@withContext emptyList()
        val cutoff = System.currentTimeMillis() - days * 86_400_000L
        val out = ArrayList<Message>()
        for (i in 0 until list.length()) {
            if (out.size >= max) break
            val item = list.optJSONObject(i) ?: continue
            val t = item.str("issuanceTime")?.let { s -> runCatching { synchronized(iso) { iso.parse(s)!!.time } }.getOrNull() } ?: continue
            if (t < cutoff) break
            val id = item.str("id") ?: continue
            val body = runCatching { JSONObject(Net.text("https://api.weather.gov/products/$id", h)).optString("productText") }.getOrNull() ?: continue
            cleanFtm(body)?.let { out += Message(t, it) }
        }
        out
    }

    /** Drops the WMO/AWIPS header, the "MESSAGE DATE" line and the trailing $$ and initials. */
    private fun cleanFtm(raw: String): String? {
        val lines = raw.replace("\r", "").lines().map { it.trimEnd() }
        val start = lines.indexOfFirst { it.startsWith("FTM") }.let { if (it < 0) 0 else it + 1 }
        val end = lines.indexOfFirst { it.trim() == "$$" }.let { if (it < 0) lines.size else it }
        val body = lines.subList(start, maxOf(start, end)).filterNot { it.startsWith("MESSAGE DATE:") }
        // Rejoin wrapped lines into paragraphs.
        val text = body.joinToString("\n").trim().split(Regex("\n\\s*\n")).joinToString("\n\n") { it.replace("\n", " ").trim() }
        return text.takeIf { it.isNotBlank() }
    }

    private val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)
    private val isoZ = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
    private val local = SimpleDateFormat("MMM d, h:mm a", Locale.US)

    private val VCP = mapOf(
        12 to "precipitation, fast low-level updates",
        212 to "precipitation, severe weather",
        112 to "precipitation, extra velocity coverage",
        215 to "precipitation, general",
        35 to "clear air",
        31 to "clear air, long pulse",
        32 to "clear air, short pulse",
        80 to "TDWR hazardous weather",
        90 to "TDWR monitor",
    )

    suspend fun load(icao: String): List<Section> = withContext(Dispatchers.IO) {
        val h = mapOf("User-Agent" to AlertFeed.USER_AGENT, "Accept" to "application/geo+json")
        val p = JSONObject(Net.text("https://api.weather.gov/radar/stations/$icao", h)).getJSONObject("properties")
        val alarms = runCatching { JSONObject(Net.text("https://api.weather.gov/radar/stations/$icao/alarms", h)).optJSONArray("@graph") }.getOrNull()
        build(p, alarms)
    }

    private fun build(p: JSONObject, alarms: JSONArray?): List<Section> {
        val out = ArrayList<Section>()
        val rda = p.optJSONObject("rda")?.optJSONObject("properties")
        val perf = p.optJSONObject("performance")?.optJSONObject("properties")
        val adapt = p.optJSONObject("adaptation")?.optJSONObject("properties")
        val lat = p.optJSONObject("latency")

        if (rda != null) out += Section("Status", rows {
            add("Status", rda.str("status"))
            add("Operability", rda.str("operabilityStatus"))
            add("Mode", rda.str("mode"))
            rda.str("volumeCoveragePattern")?.let { v ->
                val n = v.filter { it.isDigit() }.toIntOrNull()
                add("VCP", v + (VCP[n]?.let { " · $it" } ?: ""))
            }
            add("Alarms", rda.str("alarmSummary"))
            add("Control", rda.str("controlStatus"))
            add("Super resolution", rda.str("superResolutionStatus"))
            add("RDA build", rda.num("buildNumber")?.let { trim(it) })
            add("NL2 path", rda.str("nl2Path"))
            add("Updated", time(p.optJSONObject("rda")?.str("timestamp")))
        })

        if (lat != null) out += Section("Data feed", rows {
            add("Level II received", time(lat.str("levelTwoLastReceivedTime")))
            add("Latency now", lat.measure("current")?.let { "%.1f s".format(it) })
            add("Latency average", lat.measure("average")?.let { "%.1f s".format(it) })
            add("Latency max", lat.measure("max")?.let { "%.0f s".format(it) + (time(lat.str("maxLatencyTime"))?.let { t -> " at $t" } ?: "") })
            add("LDM host", lat.str("host"))
        })

        out += Section("Power", rows {
            add("Power source", perf?.str("powerSource"))
            add("Generator", rda?.str("generatorState"))
            add("Fuel level", perf?.measure("fuelLevel")?.let { "%.0f%%".format(it) })
            add("Transitional power", perf?.str("transitionalPowerSource"))
        })

        out += Section("Transmitter", rows {
            add("Frequency", adapt?.measure("transmitterFrequency")?.let { "%.0f MHz".format(it) })
            add("Peak power", perf?.measure("transmitterPeakPower")?.let { "%.0f kW".format(it) })
            add("Average power", rda?.measure("averageTransmitterPower")?.let { "%.0f W".format(it) })
            add("Short pulse width", adapt?.measure("pulseWidthTransmitterOutputShortPulse")?.let { "%.2f µs".format(it / 1000) })
            add("Long pulse width", adapt?.measure("pulseWidthTransmitterOutputLongPulse")?.let { "%.2f µs".format(it / 1000) })
            add("Antenna gain", adapt?.measure("antennaGainIncludingRadome")?.let { "%.1f dB".format(it) })
            add("Transmitter imbalance", perf?.measure("transmitterImbalance")?.let { "%.2f dB".format(it) })
            add("Recycle count", perf?.num("transmitterRecycleCount")?.let { trim(it) })
        })

        out += Section("Receiver & calibration", rows {
            add("Z calibration", rda?.measure("reflectivityCalibrationCorrection")?.let { "%+.2f dB".format(it) })
            add("Receiver bias", perf?.measure("receiverBias")?.let { "%+.2f dB".format(it) })
            add("ΔdBZ0 H / V", pair(perf?.measure("horizontalDeltadBZ0"), perf?.measure("verticalDeltadBZ0"), "%.2f dB"))
            add("dBZ0 short H / V", pair(perf?.measure("shortPulseHorizontaldBZ0"), perf?.measure("shortPulseVerticaldBZ0"), "%.1f dBZ"))
            add("dBZ0 long H / V", pair(perf?.measure("longPulseHorizontaldBZ0"), perf?.measure("longPulseVerticaldBZ0"), "%.1f dBZ"))
            add("Noise short / long", pair(perf?.measure("horizontalShortPulseNoise"), perf?.measure("horizontalLongPulseNoise"), "%.1f dBm"))
            add("Noise temperature", perf?.measure("horizontalNoiseTemperature")?.let { "%.1f °C".format(it) })
            add("Linearity", perf?.num("linearity")?.let { "%.4f".format(it) })
            add("Dynamic range", perf?.measure("dynamicRange")?.let { "%.0f dB".format(it) })
        })

        out += Section("Temperatures", rows {
            add("Radome air", perf?.measure("radomeAirTemperature")?.let { temp(it) })
            add("Shelter", perf?.measure("shelterTemperature")?.let { temp(it) })
            add("Transmitter exhaust", perf?.measure("transmitterLeavingAirTemperature")?.let { temp(it) })
        })

        out += Section("Hardware", rows {
            add("Azimuth encoder light", perf?.str("azimuthEncoderLight"))
            add("Elevation encoder light", perf?.str("elevationEncoderLight"))
            add("Command channel", perf?.str("commandChannel"))
            add("Performance check", time(perf?.str("performanceCheckTime")))
        })

        // Alarms repeat every few minutes; keep each message once, newest first.
        if (alarms != null && alarms.length() > 0) {
            val seen = LinkedHashMap<String, String>()
            for (i in 0 until alarms.length()) {
                val a = alarms.optJSONObject(i) ?: continue
                val m = a.str("message") ?: continue
                if (m !in seen) seen[m] = time(a.str("timestamp")) ?: ""
                if (seen.size >= 8) break
            }
            out += Section("Recent alarms", seen.map { (m, t) -> m.lowercase().replaceFirstChar { it.uppercase() } to t })
        }
        return out.filter { it.rows.isNotEmpty() }
    }

    private fun rows(f: MutableList<Pair<String, String>>.() -> Unit) = ArrayList<Pair<String, String>>().apply(f)
    private fun MutableList<Pair<String, String>>.add(k: String, v: String?) { if (!v.isNullOrBlank()) add(k to v) }

    private fun JSONObject.str(k: String): String? = if (isNull(k)) null else optString(k).takeIf { it.isNotBlank() }
    private fun JSONObject.num(k: String): Double? = (opt(k) as? Number)?.toDouble()
    /** NWS quantities look like {"unitCode": ..., "value": 1.2}. */
    private fun JSONObject.measure(k: String): Double? = (optJSONObject(k)?.opt("value") as? Number)?.toDouble()

    private fun trim(d: Double) = if (d == Math.floor(d)) d.toLong().toString() else d.toString()
    private fun temp(c: Double) = "%.0f °F (%.1f °C)".format(c * 9 / 5 + 32, c)
    private fun pair(a: Double?, b: Double?, f: String) = if (a == null && b == null) null else "${a?.let { f.format(it) } ?: "–"} / ${b?.let { f.format(it) } ?: "–"}"

    private fun time(s: String?): String? {
        s ?: return null
        val ms = runCatching { synchronized(iso) { iso.parse(s)!!.time } }.getOrNull()
            ?: runCatching { synchronized(isoZ) { isoZ.parse(s)!!.time } }.getOrNull() ?: return s
        return synchronized(local) { local.format(Date(ms)) }
    }
}
