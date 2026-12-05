package dev.squall.data

import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt

/** One radial of one moment from a Level 2 Message 31, already in our 8-bit encoding. */
class L2Radial(
    val elevNum: Int,
    val elevAngle: Float,
    val az: Float,
    val halfDeg: Boolean,
    val timeMs: Long,
    val lat: Double,
    val lon: Double,
    val heightFt: Int,
    val vcp: Int,
    val firstGateM: Int,
    val gateM: Int,
    val codes: ByteArray,
)

/**
 * Decoder for NEXRAD Level 2 real-time chunks (Archive II, Message 31).
 *
 * The 8-bit target encoding per moment is identical to the Level 3 super-resolution products
 * (REF 2/66, VEL 2/129 m/s, RHO 300/−60.5, ZDR 16/128), so live radials and Level 3 frames
 * share one value table and colour palette.
 */
object Level2 {
    class Enc(val name: String, val scale: Float, val offset: Float)

    fun encodingFor(kind: ProductKind): Enc? = when (kind) {
        ProductKind.REF -> Enc("REF", 2f, 66f)
        ProductKind.VEL -> Enc("VEL", 2f, 129f)
        ProductKind.CC -> Enc("RHO", 300f, -60.5f)
        ProductKind.ZDR -> Enc("ZDR", 16f, 128f)
        else -> null
    }

    /** Parses a chunk and returns radials that carry [enc]'s moment. */
    fun parseChunk(bytes: ByteArray, enc: Enc): List<L2Radial> {
        val out = ArrayList<L2Radial>()
        var p = if (bytes.size >= 8 && bytes[0] == 'A'.code.toByte() && bytes[1] == 'R'.code.toByte()) 24 else 0
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        while (p + 4 <= bytes.size) {
            val n = abs(bb.getInt(p)); p += 4
            if (n <= 0 || p + n > bytes.size) break
            val rec = BZip2CompressorInputStream(ByteArrayInputStream(bytes, p, n)).use { it.readBytes() }
            p += n
            parseRecord(rec, enc, out)
        }
        return out
    }

    private fun parseRecord(r: ByteArray, enc: Enc, out: MutableList<L2Radial>) {
        val b = ByteBuffer.wrap(r).order(ByteOrder.BIG_ENDIAN)
        var p = 0
        while (p + 28 <= r.size) {
            val size = b.getShort(p + 12).toInt() and 0xFFFF
            val type = r[p + 15].toInt() and 0xFF
            if (size == 0) break
            if (type == 31) {
                val m = p + 28
                runCatching { parse31(r, b, m, enc)?.let(out::add) }
                p += 12 + size * 2
            } else p += 2432
        }
    }

    private fun parse31(r: ByteArray, b: ByteBuffer, m: Int, enc: Enc): L2Radial? {
        val ms = b.getInt(m + 4).toLong() and 0xFFFFFFFFL
        val jdate = b.getShort(m + 8).toInt() and 0xFFFF
        val az = b.getFloat(m + 12)
        val res = r[m + 20].toInt()
        val elevNum = r[m + 22].toInt() and 0xFF
        val elev = b.getFloat(m + 24)
        val nBlocks = b.getShort(m + 30).toInt() and 0xFFFF
        var lat = 0.0; var lon = 0.0; var hgt = 0; var vcp = 0
        var mom = -1
        for (i in 0 until minOf(nBlocks, 12)) {
            val q = m + b.getInt(m + 32 + i * 4)
            if (q + 4 > r.size) continue
            val t = r[q].toInt().toChar()
            val name = String(r, q + 1, 3, Charsets.ISO_8859_1)
            if (t == 'R' && name == "VOL") {
                lat = b.getFloat(q + 8).toDouble(); lon = b.getFloat(q + 12).toDouble()
                hgt = (b.getShort(q + 16) + (b.getShort(q + 18).toInt() and 0xFFFF)) .let { (it * 3.28084).roundToInt() }
                vcp = b.getShort(q + 40).toInt() and 0xFFFF
            } else if (t == 'D' && name == enc.name) mom = q
        }
        if (mom < 0) return null
        val nGates = b.getShort(mom + 8).toInt() and 0xFFFF
        val first = b.getShort(mom + 10).toInt() and 0xFFFF
        val spacing = b.getShort(mom + 12).toInt() and 0xFFFF
        val word = r[mom + 19].toInt() and 0xFF
        val scale = b.getFloat(mom + 20)
        val offset = b.getFloat(mom + 24)
        val d = mom + 28
        val codes = ByteArray(nGates)
        val same = word == 8 && scale == enc.scale && offset == enc.offset
        for (g in 0 until nGates) {
            val raw = if (word == 16) b.getShort(d + 2 * g).toInt() and 0xFFFF else r[d + g].toInt() and 0xFF
            codes[g] = when {
                raw < 2 -> raw.toByte()
                same -> raw.toByte()
                else -> {
                    val v = (raw - offset) / scale
                    (v * enc.scale + enc.offset).roundToInt().coerceIn(2, 255).toByte()
                }
            }
        }
        val timeMs = (jdate - 1).toLong() * 86_400_000L + ms
        return L2Radial(elevNum, elev, az, res == 1, timeMs, lat, lon, hgt, vcp, first, spacing, codes)
    }
}

/**
 * A continuously updated sweep at one elevation. Rows are 0.5° of azimuth; each row keeps
 * the newest radial seen for it, so new data paints over the previous scan as the antenna turns.
 */
class LiveSweep(val product: Product, val targetElev: Float) {
    private val rows = 720
    var nBins = if (product.kind == ProductKind.REF) 1832 else 1192
        private set
    private var data = ByteArray(rows * nBins)
    private val rowTime = LongArray(rows)
    private val elevSum = HashMap<Int, Pair<Double, Int>>()
    var lat = 0.0; var lon = 0.0; var heightFt = 0; var vcp = 0
    var lastAz = -1f; var lastTime = 0L; var liveRadials = 0
    private var version = 0

    /** Gates per Level 2 bin are 250 m starting 2 km out; Level 3 bins start at 0. */
    private val l3Offset = 8

    /** Fills rows that are older than [f] from a Level 3 frame of the same product and tilt. */
    fun seed(f: RadarFrame) {
        if (lat == 0.0) { lat = f.lat; lon = f.lon; heightFt = f.heightFt; vcp = f.vcp }
        for (row in 0 until rows) {
            if (rowTime[row] != 0L && rowTime[row] >= f.timeMs) continue
            val az = row * 0.5 + 0.25
            var a = (az * 10).toInt(); if (a >= 3600) a -= 3600
            val src = f.azIndex[a].toInt()
            if (src < 0) continue
            val n = minOf(nBins, f.nBins - l3Offset)
            System.arraycopy(f.data, src * f.nBins + l3Offset, data, row * nBins, n)
            rowTime[row] = f.timeMs
        }
        if (lastTime < f.timeMs) lastTime = f.timeMs
        version++
    }

    /** Adds radials that belong to this elevation; returns true if anything changed. */
    fun add(rad: List<L2Radial>): Boolean {
        var changed = false
        for (r in rad) {
            val (s, n) = elevSum[r.elevNum] ?: (0.0 to 0)
            elevSum[r.elevNum] = (s + r.elevAngle) to (n + 1)
            val nominal = (s + r.elevAngle) / (n + 1)
            if (abs(nominal - targetElev) > 0.2) continue
            // A split cut repeats some moments at shorter range; keep the long-range one.
            if (product.kind == ProductKind.REF && r.codes.size < 1500) continue
            if (r.codes.size > nBins) grow(r.codes.size)
            lat = r.lat; lon = r.lon; heightFt = r.heightFt; vcp = r.vcp
            val firstBin = (r.firstGateM - r.gateM / 2) / 250 - 8
            val rowsHit = if (r.halfDeg) intArrayOf(((r.az / 0.5f).toInt() % rows + rows) % rows)
            else { val r0 = (((r.az - 0.5f) / 0.5f).toInt() % rows + rows) % rows; intArrayOf(r0, (r0 + 1) % rows) }
            for (row in rowsHit) {
                val base = row * nBins
                java.util.Arrays.fill(data, base, base + nBins, 0)
                val n = minOf(r.codes.size, nBins - maxOf(0, firstBin))
                if (n > 0) System.arraycopy(r.codes, 0, data, base + maxOf(0, firstBin), n)
                rowTime[row] = r.timeMs
            }
            lastAz = r.az; lastTime = maxOf(lastTime, r.timeMs); liveRadials++
            changed = true
        }
        if (changed) version++
        // Keep the running elevation averages from drifting across volumes.
        if (elevSum.size > 40) elevSum.clear()
        return changed
    }

    fun newVolume() = elevSum.clear()

    private fun grow(n: Int) {
        val nd = ByteArray(rows * n)
        for (row in 0 until rows) System.arraycopy(data, row * nBins, nd, row * n, nBins)
        data = nd; nBins = n
    }

    fun filledFraction() = rowTime.count { it > 0 } / rows.toFloat()

    fun toFrame(values: FloatArray, folded: BooleanArray, palette: IntArray): RadarFrame {
        val az = ShortArray(3600) { (it / 5).toShort() }
        return RadarFrame(
            "live-${product.short}-$targetElev-$version", product, lastTime, lat, lon, heightFt, targetElev, vcp,
            rows, nBins, 0.25f, 2.0f, data.copyOf(), az, values, folded, palette,
        )
    }
}
