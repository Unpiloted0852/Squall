package dev.squall.data

import dev.squall.map.Merc
import dev.squall.map.Site
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin

/**
 * Canadian radar from Environment and Climate Change Canada's GeoMet map service (open
 * licence, no key). ECCC doesn't publish raw volume scans, so this reads its 1 km
 * precipitation-rate mosaic around each radar and turns the colours back into values.
 * The mosaic is updated every 6 minutes and keeps 3 hours.
 */
object Eccc {
    private const val WMS = "https://geo.weather.gc.ca/geomet"
    private const val LAYER = "RADAR_1KM_RRAI"
    private const val STYLE = "RADARURPPRECIPR-LINEAR"
    const val RANGE_KM = 300
    private const val PX = 640
    private const val STEP_MS = 6 * 60_000L

    // The style's colour ramp, read from its legend: colour -> rain rate (mm/h).
    private val RGB = intArrayOf(0x98CBFE,0x92CAFD,0x8CC8FD,0x85C6FC,0x7FC4FB,0x79C3FB,0x72C1FA,0x6CBFF9,0x66BEF9,0x5FBCF8,0x59BAF7,0x53B8F7,0x4CB7F6,0x46B5F5,0x40B3F5,0x39B2F4,0x33B0F3,0x2CAEF3,0x26ADF2,0x20ABF1,0x19A9F1,0x13A7F0,0x0DA6EF,0x06A4EF,0x00A2EE,0x00A6E8,0x00A9E1,0x00ADDB,0x00B0D4,0x00B4CE,0x00B7C7,0x00BAC1,0x00BEBB,0x00C1B4,0x00C5AE,0x00C8A7,0x00CCA1,0x00CF9A,0x00D394,0x00D68E,0x00D987,0x00DD81,0x00E07A,0x00E474,0x00E76D,0x00EB67,0x00EE61,0x00F25A,0x00F554,0x00F350,0x00F14D,0x00EF49,0x00ED46,0x00EB42,0x00E93F,0x00E73B,0x00E438,0x00E234,0x00E031,0x00DE2D,0x00DC2A,0x00DA26,0x00D823,0x00D61F,0x00D41C,0x00D218,0x00D015,0x00CE11,0x00CC0E,0x00C90A,0x00C707,0x00C503,0x00C300,0x00C100,0x00BF00,0x00BC00,0x00BA00,0x00B800,0x00B500,0x00B300,0x00B100,0x00AE00,0x00AC00,0x00AA00,0x00A700,0x00A500,0x00A300,0x00A000,0x009E00,0x009C00,0x009900,0x009700,0x009500,0x009200,0x009000,0x008E00,0x008B00,0x048C01,0x078D01,0x0B8D02,0x0F8E03,0x128F04,0x168F04,0x1A9005,0x1E9006,0x219106,0x259207,0x299208,0x2C9308,0x309409,0x34940A,0x37950B,0x3B950B,0x3F960C,0x42970D,0x46970D,0x4A980E,0x4E990F,0x519910,0x559A10,0x599A11,0x609E11,0x66A112,0x6DA412,0x74A713,0x7BAA13,0x82AE14,0x89B114,0x90B415,0x97B715,0x9EBA15,0xA4BE16,0xABC116,0xB2C417,0xB9C717,0xC0CA18,0xC7CE18,0xCED119,0xD5D419,0xDCD71A,0xE2DA1A,0xE9DE1B,0xF0E11B,0xF7E41B,0xFEE71C,0xFEE51B,0xFEE21A,0xFEE018,0xFEDE17,0xFEDB16,0xFED915,0xFED714,0xFED413,0xFED211,0xFECF10,0xFECD0F,0xFECB0E,0xFEC80D,0xFEC60C,0xFEC40A,0xFEC109,0xFEBF08,0xFEBD07,0xFEBA06,0xFEB805,0xFEB503,0xFEB302,0xFEB101,0xFEAE00,0xFEAC00,0xFEAA00,0xFEA700,0xFEA500,0xFEA300,0xFEA000,0xFE9E00,0xFE9C00,0xFE9900,0xFE9700,0xFE9500,0xFE9200,0xFE9000,0xFE8E00,0xFE8B00,0xFE8900,0xFE8700,0xFE8400,0xFE8200,0xFE8000,0xFE7E00,0xFE7B00,0xFE7900,0xFE7700,0xFE7300,0xFE6F00,0xFE6B00,0xFE6700,0xFE6300,0xFE5F00,0xFE5B00,0xFE5700,0xFE5300,0xFE5000,0xFE4C00,0xFE4800,0xFE4400,0xFE4000,0xFE3C00,0xFE3800,0xFE3400,0xFE3000,0xFE2C00,0xFE2900,0xFE2500,0xFE2100,0xFE1D00,0xFE1900,0xFE1805,0xFE170B,0xFE1610,0xFE1515,0xFE141B,0xFE1320,0xFE1225,0xFE112B,0xFE1030,0xFE0F36,0xFE0E3B,0xFE0D40,0xFE0C46,0xFE0B4B,0xFE0A50,0xFE0956,0xFE085B,0xFE0760,0xFE0666,0xFE056B,0xFE0470,0xFE0376,0xFE027B,0xFE0180,0xFA0383,0xF70486,0xF30689,0xF0088B,0xEC0A8E,0xE90B91,0xE50D94,0xE20F96,0xDE1099,0xDB129C,0xD7149F,0xD415A1,0xD017A4,0xCD19A7,0xC91BAA,0xC61CAC,0xC21EAF,0xBF20B2,0xBB21B5,0xB723B7,0xB425BA,0xB026BD,0xAD28BF,0xA92AC2,0xA728C1,0xA427BF,0xA125BE,0x9F24BC,0x9C22BB,0x9A21B9,0x971FB7,0x941EB6,0x921CB4,0x8F1AB3,0x8D19B1,0x8A17B0,0x8716AE,0x8514AD,0x8213AB,0x8011AA,0x7D10A8,0x7A0EA7,0x780DA5,0x750BA4,0x720AA2,0x7008A0,0x6D079F,0x6B059D,0x6A059D,0x6A049D,0x6A049C,0x69049C,0x69039C,0x69039B,0x68039B,0x68029B,0x68029A,0x67029A,0x67019A,0x670199,0x660199,0x660099,0x660098)
    private val MMH = floatArrayOf(0.148f,0.18f,0.212f,0.244f,0.277f,0.309f,0.341f,0.373f,0.437f,0.469f,0.501f,0.533f,0.565f,0.598f,0.63f,0.662f,0.726f,0.758f,0.79f,0.822f,0.854f,0.886f,0.919f,0.951f,1.02f,1.09f,1.12f,1.16f,1.19f,1.23f,1.27f,1.34f,1.37f,1.41f,1.44f,1.48f,1.52f,1.55f,1.59f,1.66f,1.69f,1.73f,1.77f,1.8f,1.84f,1.87f,1.91f,1.98f,2.03f,2.17f,2.24f,2.32f,2.39f,2.46f,2.6f,2.67f,2.74f,2.81f,2.89f,2.96f,3.03f,3.1f,3.24f,3.31f,3.39f,3.46f,3.53f,3.6f,3.67f,3.74f,3.88f,3.96f,4.05f,4.34f,4.48f,4.63f,4.77f,5.05f,5.2f,5.34f,5.48f,5.62f,5.77f,5.91f,6.05f,6.34f,6.48f,6.62f,6.77f,6.91f,7.05f,7.19f,7.34f,7.62f,7.76f,7.91f,8.05f,8.33f,8.48f,8.62f,8.91f,9.05f,9.19f,9.33f,9.48f,9.62f,9.76f,9.9f,10.2f,10.3f,10.5f,10.6f,10.8f,10.9f,11f,11.2f,11.5f,11.6f,11.8f,11.9f,12f,12.3f,12.5f,12.8f,12.9f,13f,13.2f,13.3f,13.5f,13.6f,13.8f,14f,14.2f,14.3f,14.5f,14.6f,14.8f,14.9f,15f,15.3f,15.5f,15.6f,15.8f,15.9f,16.1f,16.6f,17.2f,17.5f,17.8f,18.1f,18.4f,18.6f,18.9f,19.2f,19.8f,20.1f,20.4f,20.6f,20.9f,21.2f,21.5f,21.8f,22.4f,22.6f,22.9f,23.2f,23.5f,23.8f,24.1f,24.9f,25.2f,25.5f,25.8f,26.1f,26.3f,26.6f,26.9f,27.5f,27.8f,28.1f,28.3f,28.6f,28.9f,29.2f,29.5f,30.1f,30.3f,30.6f,30.9f,31.2f,31.5f,31.8f,32.1f,34f,34.7f,35.3f,36f,36.6f,37.3f,37.9f,39.2f,39.8f,40.5f,41.1f,41.8f,42.4f,43f,43.7f,45f,45.6f,46.2f,46.9f,47.5f,48.2f,48.8f,49.5f,50.6f,51.6f,52.1f,52.6f,53.1f,53.6f,54.1f,55.1f,55.6f,56.1f,56.6f,57.1f,57.6f,58.1f,58.6f,59.6f,60.1f,60.6f,61.1f,61.6f,62.1f,62.6f,63.1f,64.1f,65.4f,68f,69.3f,70.6f,71.9f,73.1f,75.7f,77f,78.3f,79.6f,80.8f,82.1f,83.4f,84.7f,87.3f,88.5f,89.8f,91.1f,92.4f,93.7f,95f,96.2f,98.8f,100f,102f,105f,107f,109f,111f,114f,116f,118f,120f,122f,123f,125f,127f,130f,132f,134f,136f,138f,139f,141f,143f,147f,148f,150f,152f,155f,159f,164f,166f,170f,173f,175f,179f,182f,184f,188f,191f,195f,198f,202f)
    private val lookup = HashMap<Int, Float>()

    private val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    @Volatile private var latestAt = 0L
    @Volatile private var latest = 0L

    /** Rain rate for an opaque pixel colour, matched to the nearest ramp colour. */
    fun mmh(rgb: Int): Float {
        val c = rgb and 0xFFFFFF
        synchronized(lookup) { lookup[c] }?.let { return it }
        val r = c shr 16 and 0xFF; val g = c shr 8 and 0xFF; val b = c and 0xFF
        var best = 0; var bestD = Int.MAX_VALUE
        for (i in RGB.indices) {
            val q = RGB[i]
            val dr = (q shr 16 and 0xFF) - r; val dg = (q shr 8 and 0xFF) - g; val db = (q and 0xFF) - b
            val d = dr * dr + dg * dg + db * db
            if (d < bestD) { bestD = d; best = i }
        }
        val v = MMH[best]
        synchronized(lookup) { lookup[c] = v }
        return v
    }

    /** ECCC's own rate-to-reflectivity pairing (Marshall-Palmer, Z = 200 R^1.6), as on its radar images. */
    fun dbz(mmh: Float) = (10 * log10(200.0 * mmh.toDouble().pow(1.6))).toFloat()

    /** Times of the frames on offer, newest last. The newest is read from the service at most once a minute. */
    suspend fun times(count: Int): List<Long> {
        val now = System.currentTimeMillis()
        if (now - latestAt > 60_000 || latest == 0L) {
            val xml = Net.text("$WMS?service=WMS&version=1.3.0&request=GetCapabilities&layer=$LAYER")
            val dim = Regex("<Dimension name=\"time\"[^>]*>([^<]+)</Dimension>").find(xml)?.groupValues?.get(1) ?: error("No times")
            val end = dim.split('/').getOrNull(1) ?: dim.split(',').last()
            latest = synchronized(iso) { iso.parse(end.trim())!!.time }
            latestAt = now
        }
        return (count - 1 downTo 0).map { latest - it * STEP_MS }
    }

    /** World-unit bounds; y runs down, so [top] is the north edge. */
    private class Box(val minX: Double, val top: Double, val maxX: Double, val bottom: Double)

    private fun box(s: Site): Box {
        val dLat = RANGE_KM / 111.2 * 1.02
        val north = Math.toRadians(minOf(s.lat + dLat, 85.0))
        val dLon = RANGE_KM / (111.2 * cos(north)) * 1.02
        return Box(Merc.x(s.lon - dLon), Merc.y(s.lat + dLat), Merc.x(s.lon + dLon), Merc.y(s.lat - dLat))
    }

    private const val EARTH = 6378137.0
    private fun m(world: Double) = (world - 0.5) * 2 * Math.PI * EARTH
    private fun my(world: Double) = (0.5 - world) * 2 * Math.PI * EARTH

    fun mapUrl(s: Site, timeMs: Long): String {
        val b = box(s)
        val t = synchronized(iso) { iso.format(timeMs) }
        // Merc gives 0..1 world units (y down); WMS wants EPSG:3857 metres.
        return "$WMS?service=WMS&version=1.3.0&request=GetMap&layers=$LAYER&styles=$STYLE&crs=EPSG:3857" +
            "&bbox=%.1f,%.1f,%.1f,%.1f".format(Locale.US, m(b.minX), my(b.bottom), m(b.maxX), my(b.top)) +
            "&width=$PX&height=$PX&format=image/png&transparent=true&time=$t"
    }

    private const val RAYS = 720
    private val geometry = HashMap<String, IntArray>()

    /** Pixel index for each (ray, 1 km bin) around the radar. */
    private fun geometry(s: Site): IntArray = synchronized(geometry) {
        geometry.getOrPut(s.icao) {
            val b = box(s)
            val out = IntArray(RAYS * RANGE_KM)
            val p1 = Math.toRadians(s.lat); val l1 = Math.toRadians(s.lon)
            for (r in 0 until RAYS) {
                val brg = Math.toRadians((r + 0.5) * 360.0 / RAYS)
                for (k in 0 until RANGE_KM) {
                    val d = (k + 0.5) / 6371.0
                    val p2 = asin(sin(p1) * cos(d) + cos(p1) * sin(d) * cos(brg))
                    val l2 = l1 + atan2(sin(brg) * sin(d) * cos(p1), cos(d) - sin(p1) * sin(p2))
                    val x = ((Merc.x(Math.toDegrees(l2)) - b.minX) / (b.maxX - b.minX) * PX).toInt()
                    val y = ((Merc.y(Math.toDegrees(p2)) - b.top) / (b.bottom - b.top) * PX).toInt()
                    out[r * RANGE_KM + k] = if (x in 0 until PX && y in 0 until PX) y * PX + x else -1
                }
            }
            out
        }
    }

    /** Builds a reflectivity frame from the map image's ARGB pixels ([PX] square). */
    fun frame(key: String, s: Site, timeMs: Long, argb: IntArray, product: Product): RadarFrame {
        require(argb.size == PX * PX) { "Unexpected image size" }
        val geo = geometry(s)
        val (lo, hi) = Odim.range(ProductKind.REF)
        val inc = (hi - lo) / 253f
        val levels = ByteArray(RAYS * RANGE_KM)
        for (i in levels.indices) {
            val p = geo[i]
            if (p < 0) continue
            val c = argb[p]
            if ((c ushr 24) < 128) continue
            val v = dbz(mmh(c))
            levels[i] = (2 + Math.round((v.coerceIn(lo, hi) - lo) / inc)).coerceIn(2, 255).toByte()
        }
        val az = ShortArray(3600) { ((it * RAYS) / 3600).coerceAtMost(RAYS - 1).toShort() }
        val values = FloatArray(256) { Float.NaN }
        for (c in 2..255) values[c] = lo + (c - 2) * inc
        val palette = IntArray(256) { c -> if (values[c].isNaN()) 0 else Products.color(product.kind, values[c]) }
        return RadarFrame(
            key, product, timeMs, s.lat, s.lon, s.elevFt.toInt(), 0f, 0, RAYS, RANGE_KM, 1f, 0f,
            levels, az, values, BooleanArray(256), palette,
        )
    }

    const val SIZE = PX
}
