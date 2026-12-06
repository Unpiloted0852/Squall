package dev.squall.data

import dev.squall.map.Cam
import dev.squall.map.Merc
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Where a frame's data sits on the map when it is a latitude/longitude grid rather than a sweep. */
class GridGeo(
    /** Centre of the first (northernmost) row and first (westernmost) column, in degrees. */
    val lat0: Double, val lon0: Double,
    /** Size of one cell of the frame, in degrees. */
    val dLat: Double, val dLon: Double,
)

/**
 * NOAA's MRMS (Multi-Radar Multi-Sensor) mosaic of every US radar: quality-controlled base
 * reflectivity on a 0.01° grid (about 1 km), every two minutes, from NOAA's open-data bucket.
 *
 * Each file is a GRIB2 message whose 7000 × 3500 grid of 16-bit values is packed as a PNG.
 * A whole grid is too big to keep for every loop frame, so the compressed data is kept and only
 * the part around the view is unpacked, at a resolution to suit the zoom.
 */
object Mrms {
    private const val BUCKET = "noaa-mrms-pds"
    private const val PRODUCT = "MergedBaseReflectivityQC_00.50"
    private val dayFmt = SimpleDateFormat("yyyyMMdd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    private val stampFmt = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }

    /** The largest piece unpacked at once, per side; also keeps within every phone's texture limit. */
    private const val MAX_SIDE = 2048

    /** One mosaic, still compressed: the PNG's zlib stream plus how to turn its numbers into dBZ. */
    class Raw(
        val timeMs: Long, val cols: Int, val rows: Int,
        val lat0: Double, val lon0: Double, val dLat: Double, val dLon: Double,
        val ref: Float, val binScale: Int, val decScale: Int, val zlib: ByteArray,
    )

    /** A part of the grid to unpack: columns [c0, c1) and rows [r0, r1), every [step]th cell (max of each block). */
    data class Crop(val c0: Int, val r0: Int, val c1: Int, val r1: Int, val step: Int, val view: IntArray) {
        val id get() = "$c0,$r0,$c1,$r1,$step"
        /** Whether this piece still serves the view [w] was made for, at a fitting resolution. */
        fun serves(w: Crop): Boolean =
            c0 <= w.view[0] && r0 <= w.view[1] && c1 >= w.view[2] && r1 >= w.view[3] &&
                step < 2 * w.step && w.step < 3 * step
        override fun equals(other: Any?) = other is Crop && other.id == id
        override fun hashCode() = id.hashCode()
    }

    // Grid of the CONUS mosaic, for choosing crops before any file has been read.
    private const val COLS = 7000; private const val ROWS = 3500
    private const val LAT0 = 54.995; private const val LON0 = -129.995; private const val STEP = 0.01

    /** The piece of the grid to unpack for the view [c], or null when the view is outside the mosaic. */
    fun cropFor(c: Cam): Crop? {
        val west = Merc.lon(c.toWorldX(0f)); val east = west + (c.width / c.scale) * 360.0
        val north = Merc.lat(c.toWorldY(0f)); val south = Merc.lat(c.toWorldY(c.height.toFloat()))
        fun col(lon: Double) = floor((lon - LON0) / STEP + 0.5)
        fun row(lat: Double) = floor((LAT0 - lat) / STEP + 0.5)
        val vc0 = col(west); val vc1 = col(east); val vr0 = row(north); val vr1 = row(south)
        if (vc1 < 0 || vc0 >= COLS || vr1 < 0 || vr0 >= ROWS) return null
        // Unpack a view's width beyond each side, so panning a little doesn't need another pass.
        val w = vc1 - vc0; val h = vr1 - vr0
        val c0 = (vc0 - w).coerceIn(0.0, COLS.toDouble()).toInt(); val c1 = (vc1 + w).coerceIn(0.0, COLS.toDouble()).toInt()
        val r0 = (vr0 - h).coerceIn(0.0, ROWS.toDouble()).toInt(); val r1 = (vr1 + h).coerceIn(0.0, ROWS.toDouble()).toInt()
        // About one grid cell per screen pixel, and never more than MAX_SIDE cells a side.
        val perPx = w / c.width
        val step = max(max(1, floor(perPx).toInt()), ceil(max(c1 - c0, r1 - r0) / MAX_SIDE.toDouble()).toInt())
        val view = intArrayOf(
            vc0.coerceIn(0.0, COLS.toDouble()).toInt(), vr0.coerceIn(0.0, ROWS.toDouble()).toInt(),
            vc1.coerceIn(0.0, COLS.toDouble()).toInt(), vr1.coerceIn(0.0, ROWS.toDouble()).toInt(),
        )
        return Crop(c0, r0, c1, r1, step, view)
    }

    private fun timeOf(key: String): Long? = runCatching {
        synchronized(stampFmt) { stampFmt.parse(key.substringAfterLast('_').substringBefore(".grib2"))!!.time }
    }.getOrNull()

    private fun prefix(dayMs: Long) = "CONUS/$PRODUCT/${synchronized(dayFmt) { dayFmt.format(dayMs) }}/"

    /** The newest [count] mosaics, oldest first. */
    suspend fun latest(count: Int): List<FrameRef> {
        val now = System.currentTimeMillis()
        val out = ArrayList<FrameRef>()
        for (back in 0..1) {
            val keys = Net.s3List(BUCKET, prefix(now - back * 86_400_000L))
            out.addAll(0, keys.mapNotNull { k -> timeOf(k)?.let { FrameRef(k, it) } })
            if (out.size >= count) break
        }
        return out.sortedBy { it.timeMs }.takeLast(count)
    }

    /** Mosaics newer than [after]. */
    suspend fun since(after: FrameRef?): List<FrameRef> {
        val keys = Net.s3List(BUCKET, prefix(System.currentTimeMillis()), startAfter = after?.key)
        return keys.mapNotNull { k -> timeOf(k)?.let { FrameRef(k, it) } }.filter { after == null || it.timeMs > after.timeMs }
    }

    private val raws = object : LinkedHashMap<String, Raw>(32, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Raw>) = size > 40
    }

    /** The mosaic for [ref], downloaded once and kept compressed. */
    suspend fun raw(ref: FrameRef): Raw {
        synchronized(raws) { raws[ref.key] }?.let { return it }
        val gz = Net.bytes("https://$BUCKET.s3.amazonaws.com/${ref.key}")
        val r = withContext(Dispatchers.Default) { parse(GZIPInputStream(gz.inputStream()).readBytes(), ref.timeMs) }
        synchronized(raws) { raws[ref.key] = r }
        return r
    }

    /** The frame for [ref], unpacked for [crop]. */
    suspend fun load(ref: FrameRef, crop: Crop): RadarFrame {
        val r = raw(ref)
        return withContext(Dispatchers.Default) { frame(r, ref.key, crop) }
    }

    // ---- GRIB2 ----

    private fun u4(b: ByteArray, o: Int) =
        ((b[o].toLong() and 0xFF) shl 24) or ((b[o + 1].toLong() and 0xFF) shl 16) or ((b[o + 2].toLong() and 0xFF) shl 8) or (b[o + 3].toLong() and 0xFF)
    private fun u2(b: ByteArray, o: Int) = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)
    /** GRIB2 signed numbers use a sign bit, not two's complement. */
    private fun s2(b: ByteArray, o: Int): Int { val v = u2(b, o); return if (v and 0x8000 != 0) -(v and 0x7FFF) else v }
    private fun s4(b: ByteArray, o: Int): Long { val v = u4(b, o); return if (v and 0x80000000L != 0L) -(v and 0x7FFFFFFFL) else v }

    private fun parse(g: ByteArray, timeMs: Long): Raw {
        require(g.size > 16 && String(g, 0, 4) == "GRIB") { "not GRIB2" }
        var i = 16
        var s3 = -1; var s5 = -1; var s7 = -1; var s7len = 0
        while (i + 5 <= g.size && String(g, i, 4) != "7777") {
            val n = u4(g, i).toInt(); val num = g[i + 4].toInt()
            when (num) { 3 -> s3 = i; 5 -> s5 = i; 7 -> { s7 = i; s7len = n } }
            i += n
        }
        require(s3 >= 0 && s5 >= 0 && s7 >= 0) { "incomplete GRIB2" }
        // Section 3, template 3.0: octets are 1-based in the spec.
        val cols = u4(g, s3 + 30).toInt(); val rows = u4(g, s3 + 34).toInt()
        val la1 = s4(g, s3 + 46) / 1e6; var lo1 = s4(g, s3 + 50) / 1e6
        val di = u4(g, s3 + 63) / 1e6; val dj = u4(g, s3 + 67) / 1e6
        if (lo1 > 180) lo1 -= 360.0
        require(u2(g, s5 + 9) == 41) { "unexpected packing" }
        val ref = java.lang.Float.intBitsToFloat(u4(g, s5 + 11).toInt())
        val e = s2(g, s5 + 15); val d = s2(g, s5 + 17)
        // Section 7 holds a PNG; gather its IDAT chunks into one zlib stream.
        val png = s7 + 5
        val zl = ByteArrayOutputStream(s7len)
        var j = png + 8
        while (j + 8 <= s7 + s7len) {
            val n = u4(g, j).toInt(); val type = String(g, j + 4, 4)
            if (type == "IHDR") require(u4(g, j + 8).toInt() == cols && g[j + 16].toInt() == 16) { "unexpected PNG" }
            if (type == "IDAT") zl.write(g, j + 8, n)
            if (type == "IEND") break
            j += 12 + n
        }
        return Raw(timeMs, cols, rows, la1, lo1, dj, di, ref, e, d, zl.toByteArray())
    }

    // ---- Unpacking ----

    /** Turns [crop] of [r] into a frame of reflectivity levels, keeping the strongest echo in each block. */
    private fun frame(r: Raw, key: String, crop: Crop): RadarFrame {
        val s = crop.step
        val c0 = crop.c0.coerceIn(0, r.cols); val c1 = crop.c1.coerceIn(c0, r.cols)
        val r0 = crop.r0.coerceIn(0, r.rows); val r1 = crop.r1.coerceIn(r0, r.rows)
        val cw = max(1, (c1 - c0 + s - 1) / s); val ch = max(1, (r1 - r0 + s - 1) / s)

        // Value lookup: stored number -> data level (2 + half-dB steps from -32 dBZ; 0 = nothing).
        val lut = ByteArray(65536)
        val mul = Math.pow(2.0, r.binScale.toDouble()); val div = Math.pow(10.0, r.decScale.toDouble())
        for (x in 0 until 65536) {
            val v = (r.ref + x * mul) / div
            lut[x] = if (v < -30.0) 0 else (2 + Math.round((v.coerceAtMost(94.5) + 32.0) / 0.5)).toInt().coerceIn(2, 255).toByte()
        }

        val out = ByteArray(cw * ch)
        val rowBytes = r.cols * 2
        var prev = ByteArray(rowBytes); var cur = ByteArray(rowBytes)
        val line = ByteArray(rowBytes + 1)
        val acc = IntArray(cw)
        val inf = Inflater()
        inf.setInput(r.zlib)
        try {
            for (y in 0 until r1) {
                var got = 0
                while (got < line.size) {
                    val n = inf.inflate(line, got, line.size - got)
                    if (n == 0 && (inf.finished() || inf.needsInput())) error("PNG data ended early")
                    got += n
                }
                unfilter(line, cur, prev)
                if (y >= r0) {
                    for (oc in 0 until cw) {
                        var m = acc[oc]
                        val cs = c0 + oc * s; val ce = min(cs + s, c1)
                        var cc = cs
                        while (cc < ce) {
                            val x = ((cur[2 * cc].toInt() and 0xFF) shl 8) or (cur[2 * cc + 1].toInt() and 0xFF)
                            if (x > m) m = x
                            cc++
                        }
                        acc[oc] = m
                    }
                    if ((y - r0) % s == s - 1 || y == r1 - 1) {
                        val orow = (y - r0) / s
                        for (oc in 0 until cw) { out[orow * cw + oc] = lut[acc[oc]]; acc[oc] = 0 }
                    }
                }
                val t = prev; prev = cur; cur = t
            }
        } finally { inf.end() }

        val values = FloatArray(256) { Float.NaN }
        for (c in 2..255) values[c] = -32f + (c - 2) * 0.5f
        val palette = IntArray(256) { c -> if (values[c].isNaN()) 0 else Products.color(ProductKind.REF, values[c]) }
        val geo = GridGeo(
            r.lat0 - (r0 + (s - 1) / 2.0) * r.dLat, r.lon0 + (c0 + (s - 1) / 2.0) * r.dLon,
            r.dLat * s, r.dLon * s,
        )
        val midLat = geo.lat0 - geo.dLat * ch / 2; val midLon = geo.lon0 + geo.dLon * cw / 2
        return RadarFrame(
            "mrms|${crop.id}|$key", Products.REF, r.timeMs, midLat, midLon, 0, 0f, 0,
            ch, cw, 0f, 0f, out, ShortArray(3600) { -1 }, values, BooleanArray(256), palette, geo,
        )
    }

    /** PNG row filters, two bytes per pixel. [line] starts with the filter type. */
    private fun unfilter(line: ByteArray, cur: ByteArray, prev: ByteArray) {
        val n = cur.size
        when (line[0].toInt()) {
            0 -> System.arraycopy(line, 1, cur, 0, n)
            1 -> for (i in 0 until n) cur[i] = (line[i + 1] + (if (i >= 2) cur[i - 2] else 0)).toByte()
            2 -> for (i in 0 until n) cur[i] = (line[i + 1] + prev[i]).toByte()
            3 -> for (i in 0 until n) {
                val a = if (i >= 2) cur[i - 2].toInt() and 0xFF else 0
                cur[i] = (line[i + 1] + ((a + (prev[i].toInt() and 0xFF)) shr 1)).toByte()
            }
            4 -> for (i in 0 until n) {
                val a = if (i >= 2) cur[i - 2].toInt() and 0xFF else 0
                val b = prev[i].toInt() and 0xFF
                val c = if (i >= 2) prev[i - 2].toInt() and 0xFF else 0
                val p = a + b - c
                val pa = kotlin.math.abs(p - a); val pb = kotlin.math.abs(p - b); val pc = kotlin.math.abs(p - c)
                val pr = if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
                cur[i] = (line[i + 1] + pr).toByte()
            }
            else -> error("bad PNG filter")
        }
    }
}
