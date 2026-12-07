package dev.squall.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** A point as (lat, lon). */
typealias LatLon2 = Pair<Double, Double>

/** One storm cell tracked by the radar's storm cell identification and tracking (SCIT). */
class StormCell(
    val id: String,
    val pos: LatLon2,
    /** Earlier positions, newest first. */
    val past: List<LatLon2>,
    /** Forecast positions every 15 minutes. */
    val forecast: List<LatLon2>,
    /** Direction the cell is moving from, in degrees, and its speed in knots; null for a new cell. */
    val motionFromDeg: Int?, val motionKt: Int?,
    val maxDbz: Int?, val maxDbzHeightKft: Double?,
    /** Hail: probability of severe hail and of any hail (%), and the maximum expected size as given. */
    val posh: Int? = null, val poh: Int? = null, val hailSize: String? = null, val hailSizeIn: Double? = null,
)

/** A circulation from the mesocyclone detection algorithm. */
class Meso(val id: String, val pos: LatLon2, val strengthRank: Int, val stormId: String?)

/** A tornado vortex signature; [elevated] for an ETVS (detected aloft only). */
class Tvs(val pos: LatLon2, val elevated: Boolean, val stormId: String?)

class StormSet(val site: String, val timeMs: Long, val cells: List<StormCell>, val mesos: List<Meso>, val tvs: List<Tvs>)

/**
 * The radar's storm products from the NWS (tgftp.nws.noaa.gov, latest scan, no key): storm
 * tracks (58), hail index (59), tornado vortex signatures (61) and mesocyclones (141). Positions
 * come from the products' drawing packets; details from their text tables.
 */
object StormProducts {
    private const val BASE = "https://tgftp.nws.noaa.gov/SL.us008001/DF.of/DC.radar/"

    /**
     * The newest products for [icao], and whether any of them changed since the last call. Each
     * file is revalidated, so this is cheap to call often: the radar writes them at the end of
     * every volume scan, a few seconds apart.
     */
    suspend fun fetch(icao: String): Pair<StormSet, Boolean>? = coroutineScope {
        val si = "SI.${icao.lowercase()}/sn.last"
        fun get(ds: String) = async { runCatching { Net.revalidate("$BASE$ds/$si") }.getOrNull() }
        val all = listOf(get("DS.58sti"), get("DS.p59hi"), get("DS.141md"), get("DS.61tvs")).map { it.await() }
        val sti = all[0] ?: return@coroutineScope null
        val set = withContext(Dispatchers.Default) { decode(icao, sti.first, all[1]?.first, all[2]?.first, all[3]?.first) } ?: return@coroutineScope null
        set to all.any { it?.second == true }
    }

    internal fun decode(icao: String, sti: ByteArray, hi: ByteArray?, md: ByteArray?, tv: ByteArray?, now: Long = System.currentTimeMillis()): StormSet? {
        val s = Msg.parse(sti) ?: return null
        // An old product means the radar has stopped updating it; show nothing rather than stale cells.
        if (now - s.timeMs > 20 * 60_000L) return StormSet(icao, s.timeMs, emptyList(), emptyList(), emptyList())

        // Storm tracks: each cell is a storm ID packet followed by its past and forecast tracks.
        class Raw(val id: String, val pos: LatLon2) { var past = listOf<LatLon2>(); var fcst = listOf<LatLon2>() }
        val raws = ArrayList<Raw>()
        s.packets { code, b, sub ->
            when (code) {
                15 -> raws += Raw(String(b, 4, 2, Charsets.US_ASCII).trim(), s.at(hw(b, 0), hw(b, 2)))
                23 -> raws.lastOrNull()?.past = s.symbolPoints(sub)
                24 -> raws.lastOrNull()?.fcst = s.symbolPoints(sub)
            }
        }
        val table = stiTable(text(sti))
        val hail = hi?.let { hailTable(text(it)) }.orEmpty()
        val cells = raws.map { r ->
            val t = table[r.id]; val h = hail[r.id]
            StormCell(r.id, r.pos, r.past, r.fcst, t?.fromDeg, t?.kt, t?.dbz, t?.hgt, h?.posh, h?.poh, h?.size, h?.sizeIn)
        }

        // Mesocyclones: a point packet plus a text packet with the circulation ID at the same spot.
        val mesos = ArrayList<Meso>()
        md?.let { Msg.parse(it) }?.let { m ->
            val ranks = mdaTable(text(md))
            val pts = ArrayList<Pair<Pair<Int, Int>, Int>>() // (i, j), feature type
            val ids = HashMap<Pair<Int, Int>, String>()
            m.packets { code, b, _ ->
                when (code) {
                    20 -> pts += (hw(b, 0) to hw(b, 2)) to hw(b, 4)
                    8 -> ids[hw(b, 2) to hw(b, 4)] = String(b, 6, b.size - 6, Charsets.US_ASCII).trim()
                }
            }
            for ((ij, _) in pts) {
                val id = ids[ij] ?: continue
                val (rank, storm) = ranks[id] ?: continue
                // Strength rank 5 and up is what the algorithm calls a mesocyclone.
                if (rank >= 5) mesos += Meso(id, m.at(ij.first, ij.second), rank, storm)
            }
        }

        // Tornado vortex signatures (12) and elevated ones (26), each followed by its storm ID.
        val tvs = ArrayList<Tvs>()
        tv?.let { Msg.parse(it) }?.takeIf { now - it.timeMs < 20 * 60_000L }?.let { m ->
            m.packets { code, b, _ ->
                when (code) {
                    12, 26 -> tvs += Tvs(m.at(hw(b, 0), hw(b, 2)), code == 26, null)
                }
            }
        }
        return StormSet(icao, s.timeMs, cells, mesos, tvs)
    }

    private fun hw(b: ByteArray, o: Int) = ((b[o].toInt() shl 8) or (b[o + 1].toInt() and 0xFF)).toShort().toInt()

    /** One Level 3 product message: its radar position, scan time and symbology packets. */
    private class Msg(val m: ByteBuffer, val lat: Double, val lon: Double, val timeMs: Long, val sym: Int) {
        /** Position of (i, j) in quarter kilometres east and north of the radar. */
        fun at(i: Int, j: Int): LatLon2 {
            val x = i / 4.0; val y = j / 4.0
            return dest(lat, lon, Math.toDegrees(atan2(x, y)), hypot(x, y))
        }

        /** Calls [visit] with each packet's code and body; nested packets (23, 24) get their parts too. */
        fun packets(visit: (Int, ByteArray, List<Pair<Int, ByteArray>>) -> Unit) {
            if (sym <= 0) return
            var p = sym + 10
            val nl = m.getShort(sym + 8).toInt()
            repeat(nl) {
                if (p + 6 > m.limit()) return
                val len = m.getInt(p + 2); p += 6
                val end = minOf(m.limit(), p + len)
                while (p + 4 <= end) {
                    val code = m.getShort(p).toInt(); val n = m.getShort(p + 2).toInt() and 0xFFFF
                    if (p + 4 + n > end) break
                    val body = ByteArray(n).also { m.position(p + 4); m.get(it) }
                    val sub = if (code == 23 || code == 24) split(body) else emptyList()
                    visit(code, body, sub)
                    p += 4 + n
                }
                p = end
            }
        }

        private fun split(b: ByteArray): List<Pair<Int, ByteArray>> {
            val out = ArrayList<Pair<Int, ByteArray>>()
            var q = 0
            while (q + 4 <= b.size) {
                val c = hw(b, q); val n = hw(b, q + 2) and 0xFFFF
                if (q + 4 + n > b.size) break
                out += c to b.copyOfRange(q + 4, q + 4 + n)
                q += 4 + n
            }
            return out
        }

        /** The track points of a past or forecast track: its symbol packets (2), in order. */
        fun symbolPoints(sub: List<Pair<Int, ByteArray>>) = sub.filter { it.first == 2 && it.second.size >= 4 }.map { at(hw(it.second, 0), hw(it.second, 2)) }

        companion object {
            fun parse(bytes: ByteArray): Msg? {
                // Skip the WMO header: the message starts where a product code is followed, 18 bytes
                // on, by the product description block's divider.
                var o = -1
                for (k in 0 until minOf(200, bytes.size - 130)) {
                    val code = hw(bytes, k)
                    if (code in CODES && hw(bytes, k + 18) == -1) { o = k; break }
                }
                if (o < 0) return null
                val m = ByteBuffer.wrap(bytes, o, bytes.size - o).slice().order(ByteOrder.BIG_ENDIAN)
                val lat = m.getInt(20) / 1000.0; val lon = m.getInt(24) / 1000.0
                val day = m.getShort(40).toInt() and 0xFFFF; val sec = m.getInt(42)
                val t = (day - 1).toLong() * 86_400_000L + sec * 1000L
                val sym = m.getInt(108) * 2
                return Msg(m, lat, lon, t, if (sym in 1 until m.limit()) sym else 0)
            }
            private val CODES = setOf(58, 59, 61, 141)
        }
    }

    /** The printable lines of a product's text blocks (each line carries a length prefix we drop). */
    private fun text(b: ByteArray): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        for (x in b) {
            val c = x.toInt() and 0xFF
            if (c in 32..126) sb.append(c.toChar()) else { if (sb.length >= 12) out += sb.toString(); sb.setLength(0) }
        }
        if (sb.length >= 12) out += sb.toString()
        return out
    }

    private class Sti(val fromDeg: Int?, val kt: Int?, val dbz: Int?, val hgt: Double?)

    /** Motion and strongest reflectivity per storm, from the storm track product's attribute rows. */
    private fun stiTable(lines: List<String>): Map<String, Sti> {
        val out = HashMap<String, Sti>()
        var ids = listOf<String>()
        var mv = listOf<Pair<Int, Int>?>()
        for (l in lines) {
            when {
                "STORM ID" in l && "PROBABILITY" !in l -> { ids = l.substringAfter("STORM ID").trim().split(Regex("\\s+")).filter { ID.matches(it) }; mv = emptyList() }
                "FCST MVT" in l -> mv = Regex("(\\d+)/\\s*(\\d+)|NEW").findAll(l.substringAfter("FCST MVT")).map { r ->
                    if (r.value == "NEW") null else r.groupValues[1].toInt() to r.groupValues[2].toInt()
                }.toList()
                "DBZM HGT" in l -> {
                    val nums = Regex("(\\d+)\\s+([\\d.]+)").findAll(l.substringAfter("DBZM HGT")).toList()
                    ids.forEachIndexed { k, id ->
                        val m = mv.getOrNull(k); val d = nums.getOrNull(k)
                        out[id] = Sti(m?.first, m?.second, d?.groupValues?.get(1)?.toIntOrNull(), d?.groupValues?.get(2)?.toDoubleOrNull())
                    }
                }
            }
        }
        return out
    }

    private class Hail(val posh: Int, val poh: Int, val size: String, val sizeIn: Double?)

    /** POSH, POH and maximum expected size per storm, from the hail product's table. */
    private fun hailTable(lines: List<String>): Map<String, Hail> {
        val out = HashMap<String, Hail>()
        val row = Regex("^\\S?\\s*([A-Z]\\d)\\s+(\\d+)\\s+(\\d+)\\s+(<?[\\d.]+|\\S+)\\s*$")
        for (l in lines) {
            val m = row.find(l) ?: continue
            val (id, posh, poh, size) = m.destructured
            out[id] = Hail(posh.toInt(), poh.toInt(), size, size.removePrefix("<").toDoubleOrNull()?.takeIf { !size.startsWith("<") })
        }
        return out
    }

    /** Strength rank and storm ID per circulation ID, from the mesocyclone product's table. */
    private fun mdaTable(lines: List<String>): Map<String, Pair<Int, String?>> {
        val out = HashMap<String, Pair<Int, String?>>()
        val row = Regex("^\\S?\\s*(\\d{1,4})\\s+\\d+/\\s*\\d+\\s+(\\d+)\\s+(\\S+)\\s")
        for (l in lines) {
            val m = row.find(l) ?: continue
            val sid = m.groupValues[3].takeIf { ID.matches(it) }
            out[m.groupValues[1]] = m.groupValues[2].toInt() to sid
        }
        return out
    }

    private val ID = Regex("[A-Z]\\d")

    private fun dest(lat: Double, lon: Double, brgDeg: Double, km: Double): LatLon2 {
        val p1 = Math.toRadians(lat); val dr = km / 6371.0; val br = Math.toRadians(brgDeg)
        val p2 = asin(sin(p1) * cos(dr) + cos(p1) * sin(dr) * cos(br))
        val l2 = Math.toRadians(lon) + atan2(sin(br) * sin(dr) * cos(p1), cos(dr) - sin(p1) * sin(p2))
        return Math.toDegrees(p2) to Math.toDegrees(l2)
    }
}
