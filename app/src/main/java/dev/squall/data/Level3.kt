package dev.squall.data

import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp

/**
 * One decoded radar sweep: raw 8-bit data levels laid out [radial][bin], plus a lookup
 * from data level to physical value (display units). Level 0 is "no data".
 */
class RadarFrame(
    val key: String,
    val product: Product,
    val timeMs: Long,
    val lat: Double,
    val lon: Double,
    val heightFt: Int,
    val elevation: Float,
    val vcp: Int,
    val nRadials: Int,
    val nBins: Int,
    val binKm: Float,
    val firstKm: Float,
    val data: ByteArray,
    /** Index of the radial covering each 0.1° of azimuth, or -1. */
    val azIndex: ShortArray,
    /** Physical value per data level (NaN = no data). */
    val values: FloatArray,
    /** True for levels meaning "range folded". */
    val folded: BooleanArray,
    /** ARGB colour per data level. */
    val palette: IntArray,
    /**
     * Set for a latitude/longitude grid (a multi-radar composite) instead of a sweep: then
     * [data] holds [nRadials] rows (north to south) of [nBins] columns (west to east).
     */
    val grid: GridGeo? = null,
) {
    val maxRangeKm get() = firstKm + nBins * binKm

    /** Data level of a grid frame at a place, or -1 outside it. */
    fun levelAtLatLon(lat: Double, lon: Double): Int {
        val g = grid ?: return -1
        val col = Math.floor((lon - g.lon0) / g.dLon + 0.5).toInt()
        val row = Math.floor((g.lat0 - lat) / g.dLat + 0.5).toInt()
        if (col !in 0 until nBins || row !in 0 until nRadials) return -1
        return data[row * nBins + col].toInt() and 0xFF
    }

    /** Data level at slant range [km] and azimuth [deg], or -1 outside the sweep. */
    fun levelAt(rangeKm: Double, azDeg: Double): Int {
        val bin = ((rangeKm - firstKm) / binKm).toInt()
        if (bin < 0 || bin >= nBins || rangeKm < firstKm) return -1
        var a = ((azDeg % 360.0 + 360.0) % 360.0 * 10.0).toInt()
        if (a >= 3600) a = 0
        val row = azIndex[a].toInt()
        if (row < 0) return -1
        return data[row * nBins + bin].toInt() and 0xFF
    }
}

object Level3 {
    private val known = setOf(153, 154, 159, 161, 163, 165, 134, 135, 180, 182, 186)

    /** Bin spacing per product code. */
    private fun binKm(code: Int) = when (code) {
        134, 135 -> 1.0f
        180, 182 -> 0.15f // TDWR
        186 -> 0.3f
        else -> 0.25f
    }

    fun decode(bytes: ByteArray, key: String, product: Product, timeMs: Long): RadarFrame {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        // The message starts after the text WMO/AWIPS header; find it by structure.
        var p = -1
        for (i in 0 until minOf(200, bytes.size - 140)) {
            val c = bb.getShort(i).toInt()
            if (c in known && bb.getShort(i + 18).toInt() == -1) { p = i; break }
        }
        require(p >= 0) { "Not a Level 3 product" }
        fun hw(n: Int) = bb.getShort(p + (n - 1) * 2).toInt()
        fun uhw(n: Int) = hw(n) and 0xFFFF
        fun fl(n: Int) = Float.fromBits((uhw(n) shl 16) or uhw(n + 1))

        val code = hw(16)
        val lat = bb.getInt(p + 20) / 1000.0
        val lon = bb.getInt(p + 24) / 1000.0
        val height = hw(15)
        val vcp = hw(18)
        val elev = if (code == 134 || code == 135) 0f else hw(30) / 10f
        val compressed = hw(51) == 1

        val body: ByteArray = if (compressed) {
            BZip2CompressorInputStream(ByteArrayInputStream(bytes, p + 120, bytes.size - p - 120)).use { it.readBytes() }
        } else bytes.copyOfRange(p + 120, bytes.size)
        val sb = ByteBuffer.wrap(body).order(ByteOrder.BIG_ENDIAN)
        require(sb.getShort(0).toInt() == -1) { "Bad symbology block" }
        val packet = sb.getShort(16).toInt() and 0xFFFF
        require(packet == 16) { "Unsupported packet $packet" }
        val firstBin = sb.getShort(18).toInt()
        val nBins = sb.getShort(20).toInt()
        val nRad = sb.getShort(28).toInt()

        val data = ByteArray(nRad * nBins)
        val start = FloatArray(nRad)
        val width = FloatArray(nRad)
        var q = 30
        for (r in 0 until nRad) {
            val n = sb.getShort(q).toInt()
            start[r] = sb.getShort(q + 2) / 10f
            width[r] = sb.getShort(q + 4) / 10f
            System.arraycopy(body, q + 6, data, r * nBins, minOf(n, nBins))
            q += 6 + n + (n and 1)
        }

        // Azimuth lookup at 0.1° resolution.
        val az = ShortArray(3600) { -1 }
        for (r in 0 until nRad) {
            val s = Math.round(start[r] * 10f)
            val w = maxOf(1, Math.round(width[r] * 10f))
            for (k in 0 until w) az[((s + k) % 3600 + 3600) % 3600] = r.toShort()
        }
        // Fill tiny gaps between radials.
        for (i in 0 until 3600) if (az[i] < 0) {
            val prev = az[(i + 3599) % 3600]
            if (prev >= 0) az[i] = prev
        }

        val values = FloatArray(256) { Float.NaN }
        val folded = BooleanArray(256)
        when (code) {
            153, 154, 180, 182, 186 -> {
                val min = hw(31) / 10f
                val inc = hw(32) / 10f
                val ms2kt = 1.943844f
                for (c in 2..255) {
                    val v = min + (c - 2) * inc
                    values[c] = if (code == 154 || code == 182) v * ms2kt else v
                }
                if (code == 154 || code == 182) folded[1] = true
            }
            159, 161, 163 -> {
                val scale = fl(31)
                val offset = fl(33)
                for (c in 2..255) values[c] = (c - offset) / scale
            }
            165 -> for (c in 1..255) if (Products.hcClasses.containsKey(c)) values[c] = c.toFloat()
            134 -> {
                val linScale = f16(uhw(31)); val linOff = f16(uhw(32))
                val logStart = hw(33); val logScale = f16(uhw(34)); val logOff = f16(uhw(35))
                for (c in 2..254) values[c] = if (c < logStart) (c - linOff) / linScale else exp((c - logOff) / logScale)
            }
            135 -> {
                val mask = hw(31); val scale = hw(32).toFloat(); val off = hw(33).toFloat()
                for (c in 2..255) values[c] = ((c and mask) - off) / scale
            }
        }
        val palette = IntArray(256) { c ->
            when {
                folded[c] -> Products.RF_COLOR
                values[c].isNaN() -> 0
                else -> Products.color(product.kind, values[c])
            }
        }
        return RadarFrame(
            key, product, timeMs, lat, lon, height, elev, vcp, nRad, nBins, binKm(code),
            firstBin * binKm(code), data, az, values, folded, palette,
        )
    }

    /** NEXRAD ICD 16-bit float: sign, 5-bit exponent, 10-bit fraction. */
    private fun f16(h: Int): Float {
        val s = if (h and 0x8000 != 0) -1f else 1f
        val e = (h shr 10) and 0x1F
        val f = (h and 0x3FF) / 1024f
        return if (e == 0) s * 2f * f else s * Math.pow(2.0, (e - 16).toDouble()).toFloat() * (1f + f)
    }
}
