package dev.squall.data

import org.json.JSONObject
import java.time.OffsetDateTime
import java.util.concurrent.ConcurrentHashMap

/**
 * Which radars are down. US radars (NEXRAD and TDWR) from the NWS radar station list, which says
 * when each last sent data; a radar silent for [SILENT_MS] counts as down, whatever its status
 * says (some report "Operate" for hours with nothing coming in). Radars the NWS doesn't list are
 * marked down when the app finds no recent data from them ([markNoData]).
 */
object RadarStatus {
    const val SILENT_MS = 30 * 60_000L
    private const val REFRESH_MS = 5 * 60_000L
    /** How long a radar found without data stays marked, before it's tried again. */
    private const val LEARNED_MS = 20 * 60_000L

    @Volatile private var fromNws: Set<String> = emptySet()
    @Volatile private var fetchedAt = 0L
    private val learned = ConcurrentHashMap<String, Long>()

    /** Radars down now. */
    fun down(now: Long = System.currentTimeMillis()): Set<String> {
        learned.entries.removeIf { it.value < now }
        return fromNws + learned.keys
    }

    fun isDown(icao: String) = icao in down()

    /** Refreshes the NWS list if it's over 5 minutes old; keeps the last one if that fails. */
    suspend fun refresh(now: Long = System.currentTimeMillis()): Set<String> {
        if (now - fetchedAt >= REFRESH_MS) {
            val out = HashSet<String>()
            var ok = false
            for (type in listOf("WSR-88D", "TDWR")) {
                runCatching {
                    Net.text("https://api.weather.gov/radar/stations?stationType=$type",
                        mapOf("User-Agent" to AlertFeed.USER_AGENT, "Accept" to "application/geo+json"))
                }.getOrNull()?.let { out += parse(it, now); ok = true }
            }
            if (ok) { fromNws = out; fetchedAt = now }
        }
        return down(now)
    }

    /** The radars in an NWS station list that have sent nothing for [SILENT_MS]. */
    fun parse(json: String, now: Long): Set<String> {
        val feats = JSONObject(json).optJSONArray("features") ?: return emptySet()
        val out = HashSet<String>()
        for (i in 0 until feats.length()) {
            val p = feats.getJSONObject(i).optJSONObject("properties") ?: continue
            val id = p.optString("id").ifBlank { continue }
            val last = p.optJSONObject("latency")?.optString("levelTwoLastReceivedTime")?.takeIf { it.isNotBlank() && it != "null" }
                ?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() }
                ?: continue // no report: not known to be down
            if (now - last > SILENT_MS) out += id
        }
        return out
    }

    /** The app found no recent data from this radar. */
    fun markNoData(icao: String, now: Long = System.currentTimeMillis()) { learned[icao] = now + LEARNED_MS }

    /** The app has fresh data from this radar. */
    fun markOk(icao: String) { learned.remove(icao) }
}
