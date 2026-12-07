package dev.squall.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import kotlin.math.max
import kotlin.math.min

/**
 * NOAA's MRMS (Multi-Radar Multi-Sensor) mosaic of every US radar: quality-controlled base
 * reflectivity on a 0.01° grid (about 1 km), every two minutes, from NOAA's open-data bucket.
 *
 * Each file is a GRIB2 message whose 7000 × 3500 grid of 16-bit values is packed as a PNG.
 * A whole grid is too big to keep for every loop frame, so the compressed data is kept and only
 * the part around the view is unpacked, at a resolution to suit the zoom.
 */
class Mrms private constructor(
    /** The domain's folder in the bucket. */
    private val domain: String, region: String, credit: String,
    cols: Int, rows: Int, lat0: Double, lon0: Double, step: Double,
) : CompositeSource("mrms-${domain.lowercase()}", region, credit, cols, rows, GridGeo(LatLon, lon0, lat0, step, step)) {

    companion object {
        private const val BUCKET = "noaa-mrms-pds"
        private const val PRODUCT = "MergedBaseReflectivityQC_00.50"
        private val dayFmt = SimpleDateFormat("yyyyMMdd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        private val stampFmt = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }

        // Each domain's grid, for choosing crops before any file has been read.
        val CONUS = Mrms("CONUS", "US", "Composite of all US radars", 7000, 3500, 54.995, -129.995, 0.01)
        val ALASKA = Mrms("ALASKA", "Alaska", "Composite of Alaska's radars", 5000, 2200, 71.995, -175.995, 0.01)
        val HAWAII = Mrms("HAWAII", "Hawaii", "Composite of Hawaii's radars", 2600, 2200, 25.9975, -163.9975, 0.005)
        val CARIB = Mrms("CARIB", "Caribbean", "Composite of Caribbean radars", 3000, 1500, 24.995, -89.995, 0.01)
        val GUAM = Mrms("GUAM", "Guam", "Composite of Guam's radar", 2000, 1800, 17.9975, 140.0025, 0.005)

        /** Where unpacked-ready mosaics are kept between runs; set by the app. */
        @Volatile var diskDir: java.io.File? = null
        private const val DISK_FILES = 14

        private val raws = object : LinkedHashMap<String, Raw>(32, 0.75f, true) {
            override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Raw>) = size > 40
        }
    }

    /** One mosaic, still compressed: the PNG's zlib stream plus how to turn its numbers into dBZ. */
    class Raw(
        val timeMs: Long, val cols: Int, val rows: Int,
        val lat0: Double, val lon0: Double, val dLat: Double, val dLon: Double,
        val ref: Float, val binScale: Int, val decScale: Int, val zlib: ByteArray,
    )

    /** The size of the last file fetched (first guess from the grid), so its pieces can all start at once. */
    @Volatile private var lastSize = cols.toLong() * rows / 16

    private fun timeOf(key: String): Long? = runCatching {
        synchronized(stampFmt) { stampFmt.parse(key.substringAfterLast('_').substringBefore(".grib2"))!!.time }
    }.getOrNull()

    private fun keyAt(ms: Long) = prefix(ms) + "MRMS_${PRODUCT}_${synchronized(stampFmt) { stampFmt.format(ms) }}.grib2.gz"

    private fun prefix(dayMs: Long) = "$domain/$PRODUCT/${synchronized(dayFmt) { dayFmt.format(dayMs) }}/"

    /** The newest [count] mosaics, oldest first. */
    override suspend fun latest(count: Int): List<FrameRef> {
        val now = System.currentTimeMillis()
        // Mosaics come every two minutes: list only the last stretch of today rather than the whole day.
        val from = now - (count * 2 + 20) * 60_000L
        if (synchronized(dayFmt) { dayFmt.format(from) == dayFmt.format(now) }) {
            val keys = Net.s3List(BUCKET, prefix(now), startAfter = keyAt(from))
            val refs = keys.mapNotNull { k -> timeOf(k)?.let { FrameRef(k, it) } }
            if (refs.size >= count) return refs.sortedBy { it.timeMs }.takeLast(count)
        }
        val out = ArrayList<FrameRef>()
        for (back in 0..1) {
            val keys = Net.s3List(BUCKET, prefix(now - back * 86_400_000L))
            out.addAll(0, keys.mapNotNull { k -> timeOf(k)?.let { FrameRef(k, it) } })
            if (out.size >= count) break
        }
        return out.sortedBy { it.timeMs }.takeLast(count)
    }

    /** Mosaics newer than [after]. */
    override suspend fun since(after: FrameRef?): List<FrameRef> {
        val keys = Net.s3List(BUCKET, prefix(System.currentTimeMillis()), startAfter = after?.key)
        return keys.mapNotNull { k -> timeOf(k)?.let { FrameRef(k, it) } }.filter { after == null || it.timeMs > after.timeMs }
    }

    /** The mosaic for [ref], downloaded once and kept compressed. */
    suspend fun raw(ref: FrameRef): Raw {
        synchronized(raws) { raws[ref.key] }?.let { return it }
        val r = withContext(Dispatchers.IO) { readSaved(ref) } ?: run {
            // One connection to the bucket is slow on a phone; several side by side are not.
            val gz = Net.bytesInParallel("https://$BUCKET.s3.amazonaws.com/${ref.key}", 256 * 1024, lastSize)
            lastSize = gz.size.toLong()
            withContext(Dispatchers.Default) { parse(GZIPInputStream(gz.inputStream()).readBytes(), ref.timeMs) }
                .also { withContext(Dispatchers.IO) { keep(ref, it) } }
        }
        synchronized(raws) { raws[ref.key] = r }
        return r
    }

    // ---- Saved on the device ----

    private fun diskFile(key: String) =
        diskDir?.let { java.io.File(java.io.File(it, domain), key.substringAfterLast('_').substringBefore(".grib2") + ".mrms") }

    override fun saved(count: Int): List<FrameRef> {
        val dir = diskDir?.let { java.io.File(it, domain) } ?: return emptyList()
        val names = dir.listFiles { x -> x.name.endsWith(".mrms") }?.map { it.name.removeSuffix(".mrms") } ?: return emptyList()
        // The same keys the bucket lists, so a frame shown from here isn't loaded twice.
        return names.mapNotNull { n -> timeOf("_$n.grib2")?.let { t -> FrameRef(keyAt(t), t) } }
            .sortedBy { it.timeMs }.takeLast(count)
    }

    private fun readSaved(ref: FrameRef): Raw? = runCatching {
        val f = diskFile(ref.key)?.takeIf { it.isFile } ?: return null
        java.io.DataInputStream(f.inputStream().buffered()).use { d ->
            require(d.readInt() == 0x4D524D31)
            val cols = d.readInt(); val rows = d.readInt()
            val lat0 = d.readDouble(); val lon0 = d.readDouble(); val dLat = d.readDouble(); val dLon = d.readDouble()
            val refV = d.readFloat(); val bs = d.readInt(); val ds = d.readInt()
            val z = ByteArray(d.readInt()); d.readFully(z)
            Raw(ref.timeMs, cols, rows, lat0, lon0, dLat, dLon, refV, bs, ds, z)
        }
    }.getOrNull()

    /** Saves a mosaic's compressed grid and drops the oldest beyond [DISK_FILES]. */
    private fun keep(ref: FrameRef, r: Raw) {
        val f = diskFile(ref.key) ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val tmp = java.io.File(f.parentFile, f.name + ".part")
            java.io.DataOutputStream(tmp.outputStream().buffered()).use { d ->
                d.writeInt(0x4D524D31); d.writeInt(r.cols); d.writeInt(r.rows)
                d.writeDouble(r.lat0); d.writeDouble(r.lon0); d.writeDouble(r.dLat); d.writeDouble(r.dLon)
                d.writeFloat(r.ref); d.writeInt(r.binScale); d.writeInt(r.decScale)
                d.writeInt(r.zlib.size); d.write(r.zlib)
            }
            tmp.renameTo(f)
            // Names are the time, so they sort oldest first.
            f.parentFile?.listFiles { x -> x.name.endsWith(".mrms") }?.sortedBy { it.name }?.dropLast(DISK_FILES)?.forEach { it.delete() }
        }
    }

    /** The frame for [ref], unpacked for [crop]. */
    override suspend fun load(ref: FrameRef, crop: Crop): RadarFrame {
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

        // Value lookup: stored number -> data level.
        val lut = ByteArray(65536)
        val mul = Math.pow(2.0, r.binScale.toDouble()); val div = Math.pow(10.0, r.decScale.toDouble())
        for (x in 0 until 65536) lut[x] = level((r.ref + x * mul) / div)

        val out = ByteArray(cw * ch)
        val rowBytes = r.cols * 2
        // Columns right of the crop are never needed: PNG filters only look left and up.
        val used = c1 * 2
        var prev = ByteArray(rowBytes); var cur = ByteArray(rowBytes)
        var line = ByteArray(rowBytes + 1)
        val acc = IntArray(cw)
        // Rows above the crop are unfiltered only from the last one that doesn't depend on the row before it;
        // until then their filtered bytes wait here.
        val waiting = ArrayList<ByteArray>(); val spare = ArrayList<ByteArray>()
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
                if (y < r0) {
                    val f = line[0].toInt()
                    if (f == 0 || f == 1) { spare.addAll(waiting); waiting.clear() }
                    waiting.add(line)
                    line = if (spare.isEmpty()) ByteArray(rowBytes + 1) else spare.removeAt(spare.size - 1)
                    continue
                }
                if (waiting.isNotEmpty()) {
                    for (w in waiting) { unfilter(w, cur, prev, used); val t = prev; prev = cur; cur = t }
                    waiting.clear(); spare.clear()
                }
                unfilter(line, cur, prev, used)
                run {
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

        val g = cropGeo(crop, r.lon0, r.lat0, r.dLon, r.dLat)
        return frame("${crop.id}|$key", r.timeMs, out, cw, ch, g)
    }

    /** PNG row filters, two bytes per pixel. [line] starts with the filter type. */
    private fun unfilter(line: ByteArray, cur: ByteArray, prev: ByteArray, n: Int) {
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
