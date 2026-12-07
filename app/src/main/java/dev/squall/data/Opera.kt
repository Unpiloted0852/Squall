package dev.squall.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.max
import kotlin.math.min

/**
 * EUMETNET OPERA's pan-European composite: maximum reflectivity from about 150 radars on a
 * 1 km grid in Lambert equal-area, every five minutes, from the open radar cache at ECMWF
 * (CC BY 4.0, no key). Each file is ODIM HDF5 whose grid is stored in compressed chunks; only
 * the chunks around the view are unpacked.
 */
object Opera : CompositeSource(
    "opera", "Europe", "OPERA composite of European radars", 3800, 4400,
    // Grid corner (0, 0) after the false origin is the top-left corner of the first cell.
    GridGeo(Laea(55.0, 10.0), -1_950_000.0 + 500.0, 2_100_000.0 - 500.0, 1000.0, 1000.0),
) {
    private const val BASE = "https://object-store.os-api.cci1.ecmwf.int/openradar-24h-backup/"
    private const val DATA = "dataset1/data1/data"
    private val hourFmt = SimpleDateFormat("yyyy/MM/dd/'OPERA/COMP/OPERA@'yyyyMMdd'T'HH", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    private val stampFmt = SimpleDateFormat("yyyyMMdd'T'HHmm", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }

    /** Open files: whole when a view needs most of the grid, else read in ranges, chunk by chunk. */
    private val files = object : LinkedHashMap<String, Hdf5>(32, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Hdf5>) = size > 30
    }

    private fun timeOf(key: String): Long? = runCatching {
        if (!key.endsWith("@DBZH.h5")) return null
        synchronized(stampFmt) { stampFmt.parse(key.substringAfter("OPERA@").substringBefore('@'))!!.time }
    }.getOrNull()

    private suspend fun hour(ms: Long): List<FrameRef> =
        Net.s3List("", synchronized(hourFmt) { hourFmt.format(ms) }, base = BASE)
            .mapNotNull { k -> timeOf(k)?.let { FrameRef(k, it) } }

    override suspend fun latest(count: Int): List<FrameRef> = kotlinx.coroutines.coroutineScope {
        val now = System.currentTimeMillis()
        // Twelve an hour; the hours the loop needs, plus one in case this hour has only just begun.
        // Listed together: each listing is a slow round trip to the server.
        val hours = (0..(count + 11) / 12 + 1).map { back -> async { runCatching { hour(now - back * 3_600_000L) }.getOrDefault(emptyList()) } }
        hours.flatMap { it.await() }.distinctBy { it.key }.sortedBy { it.timeMs }.takeLast(count)
    }

    override suspend fun since(after: FrameRef?): List<FrameRef> {
        val now = System.currentTimeMillis()
        val refs = kotlinx.coroutines.coroutineScope {
            val prev = async { hour(now - 3_600_000L) }; val cur = async { hour(now) }
            prev.await() + cur.await()
        }
        return refs.filter { after == null || it.timeMs > after.timeMs }.sortedBy { it.timeMs }
    }

    /** Where whole files are kept between runs (the app's cache), so reopening the composite is quick. */
    @Volatile var diskDir: java.io.File? = null
    private const val DISK_FILES = 14

    private fun diskFile(key: String) = diskDir?.let { java.io.File(it, key.substringAfterLast('/')) }

    private suspend fun file(ref: FrameRef, crop: Crop): Hdf5 {
        synchronized(files) { files[ref.key] }?.let { return it }
        val saved = diskFile(ref.key)?.takeIf { it.isFile }
        val part = (crop.c1 - crop.c0).toDouble() * (crop.r1 - crop.r0) / (cols.toDouble() * rows)
        val h = when {
            saved != null -> withContext(Dispatchers.IO) { Hdf5(ArraySource(saved.readBytes())) }
            // A small part of the grid: fetch only its chunks.
            part < 0.35 -> withContext(Dispatchers.IO) { Hdf5(RangeSource(Net.http, BASE + ref.key)) }
            else -> Net.bytesInParallel(BASE + ref.key).let { b ->
                withContext(Dispatchers.IO) { keep(ref.key, b) }
                withContext(Dispatchers.Default) { Hdf5(ArraySource(b)) }
            }
        }
        synchronized(files) { files[ref.key] = h }
        return h
    }

    private val dayFmt = SimpleDateFormat("yyyy/MM/dd/'OPERA/COMP/'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }

    override fun saved(count: Int): List<FrameRef> {
        val names = diskDir?.listFiles { x -> x.name.endsWith("@DBZH.h5") }?.map { it.name } ?: return emptyList()
        // The same keys the server lists, so a frame shown from here isn't loaded twice.
        return names.mapNotNull { n -> timeOf(n)?.let { t -> FrameRef(synchronized(dayFmt) { dayFmt.format(t) } + n, t) } }
            .sortedBy { it.timeMs }.takeLast(count)
    }

    /** Saves a downloaded file and drops the oldest beyond [DISK_FILES]. */
    private fun keep(key: String, b: ByteArray) {
        val f = diskFile(key) ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val tmp = java.io.File(f.parentFile, f.name + ".part")
            tmp.writeBytes(b)
            tmp.renameTo(f)
            // Names start with the time, so they sort oldest first.
            f.parentFile?.listFiles { x -> x.name.endsWith(".h5") }?.sortedBy { it.name }?.dropLast(DISK_FILES)?.forEach { it.delete() }
        }
    }

    override suspend fun load(ref: FrameRef, crop: Crop): RadarFrame {
        val h = file(ref, crop)
        return withContext(Dispatchers.IO) { unpack(h, ref, crop) }
    }

    internal fun unpack(file: ByteArray, ref: FrameRef, crop: Crop) = unpack(Hdf5(ArraySource(file)), ref, crop)

    private fun unpack(h: Hdf5, ref: FrameRef, crop: Crop): RadarFrame {
        val what = h.attrs("dataset1/data1/what")
        val gain = (what["gain"] as? Double) ?: 1.0; val offset = (what["offset"] as? Double) ?: 0.0
        val nodata = what["nodata"] as? Double; val undetect = what["undetect"] as? Double
        val (dims, type) = h.shape(DATA)
        require(dims[0].toInt() == rows && dims[1].toInt() == cols) { "unexpected OPERA grid" }
        require(type.cls == 1 || type.cls == 0) { "unexpected OPERA data type" }

        val s = crop.step
        val c0 = crop.c0.coerceIn(0, cols); val c1 = crop.c1.coerceIn(c0, cols)
        val r0 = crop.r0.coerceIn(0, rows); val r1 = crop.r1.coerceIn(r0, rows)
        val cw = max(1, (c1 - c0 + s - 1) / s); val ch = max(1, (r1 - r0 + s - 1) / s)
        // Strongest raw value in each output cell; NaN where nothing was seen.
        val acc = DoubleArray(cw * ch) { Double.NaN }
        val es = type.size
        val order = if (type.bigEndian) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN

        h.eachChunk(DATA, { cr, cc, nr, nc -> cr < r1 && cr + nr > r0 && cc < c1 && cc + nc > c0 }) { cr, cc, cd, bytes ->
            val bb = ByteBuffer.wrap(bytes).order(order)
            val ra = max(r0.toLong(), cr).toInt(); val rb = min(r1.toLong(), cr + cd[0]).toInt()
            val ca = max(c0.toLong(), cc).toInt(); val cb = min(c1.toLong(), cc + cd[1]).toInt()
            for (r in ra until rb) {
                val orow = (r - r0) / s * cw
                val base = ((r - cr).toInt() * cd[1] - cc.toInt())
                for (c in ca until cb) {
                    val i = (base + c) * es
                    if (i + es > bytes.size) continue
                    val v = when {
                        type.cls == 1 && es == 8 -> bb.getDouble(i)
                        type.cls == 1 -> bb.getFloat(i).toDouble()
                        es == 1 -> (bytes[i].toInt() and 0xFF).toDouble()
                        es == 2 -> (bb.getShort(i).toInt() and 0xFFFF).toDouble()
                        else -> type.number(bytes, i)
                    }
                    if (v == nodata || v == undetect || v.isNaN()) continue
                    val o = orow + (c - c0) / s
                    val cur = acc[o]
                    if (cur.isNaN() || v > cur) acc[o] = v
                }
            }
        }
        val out = ByteArray(cw * ch) { i -> acc[i].let { if (it.isNaN()) 0 else level(it * gain + offset) } }
        return frame("${crop.id}|${ref.key}", ref.timeMs, out, cw, ch, cropGeo(crop))
    }
}
