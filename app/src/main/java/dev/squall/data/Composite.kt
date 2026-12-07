package dev.squall.data

import dev.squall.map.Cam
import dev.squall.map.Merc
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** A map projection a composite's grid is laid out in. Positions are (lat, lon) in degrees. */
sealed interface Proj {
    /** Projected (x, y) of a position. */
    fun fwd(lat: Double, lon: Double): DoubleArray
    /** Position (lat, lon) of projected (x, y). */
    fun inv(x: Double, y: Double): DoubleArray
}

/** Plain latitude/longitude: x is longitude, y latitude. */
object LatLon : Proj {
    override fun fwd(lat: Double, lon: Double) = doubleArrayOf(lon, lat)
    override fun inv(x: Double, y: Double) = doubleArrayOf(y, x)
}

/** Lambert azimuthal equal-area on the WGS84 ellipsoid (Snyder, Map Projections, §24), in metres. */
class Laea(lat0: Double, lon0: Double) : Proj {
    val lon0 = Math.toRadians(lon0)
    val qp = q(Math.PI / 2)
    val rq = A * sqrt(qp / 2)
    private val b1 = asin(q(Math.toRadians(lat0)) / qp)
    val sinB1 = sin(b1); val cosB1 = cos(b1)
    val d = A * (cos(Math.toRadians(lat0)) / sqrt(1 - E2 * sin(Math.toRadians(lat0)).let { it * it })) / (rq * cosB1)

    override fun fwd(lat: Double, lon: Double): DoubleArray {
        val l = Math.toRadians(lon) - lon0
        val b = asin((q(Math.toRadians(lat)) / qp).coerceIn(-1.0, 1.0))
        val bb = rq * sqrt(2 / (1 + sinB1 * sin(b) + cosB1 * cos(b) * cos(l)))
        return doubleArrayOf(bb * d * cos(b) * sin(l), (bb / d) * (cosB1 * sin(b) - sinB1 * cos(b) * cos(l)))
    }

    override fun inv(x: Double, y: Double): DoubleArray {
        val rho = sqrt((x / d) * (x / d) + (d * y) * (d * y))
        if (rho < 1e-9) return doubleArrayOf(authalicToLat(asin(sinB1)), Math.toDegrees(lon0))
        val ce = 2 * asin((rho / (2 * rq)).coerceAtMost(1.0))
        val b = asin(cos(ce) * sinB1 + d * y * sin(ce) * cosB1 / rho)
        val l = lon0 + atan2(x * sin(ce), d * rho * cosB1 * cos(ce) - d * d * y * sinB1 * sin(ce))
        return doubleArrayOf(authalicToLat(b), Math.toDegrees(l))
    }

    private fun authalicToLat(b: Double): Double {
        val e4 = E2 * E2; val e6 = e4 * E2
        return Math.toDegrees(
            b + (E2 / 3 + 31 * e4 / 180 + 517 * e6 / 5040) * sin(2 * b) +
                (23 * e4 / 360 + 251 * e6 / 3780) * sin(4 * b) + (761 * e6 / 45360) * sin(6 * b),
        )
    }

    companion object {
        const val A = 6378137.0
        const val F = 1 / 298.257223563
        const val E2 = F * (2 - F)
        val E = sqrt(E2)
        fun q(p: Double): Double {
            val s = sin(p)
            return (1 - E2) * (s / (1 - E2 * s * s) - 1 / (2 * E) * ln((1 - E * s) / (1 + E * s)))
        }
    }
}

/**
 * Where a frame's data sits on the map when it is a grid rather than a sweep. Rows run south,
 * columns east, both in the grid's projection.
 */
class GridGeo(
    val proj: Proj,
    /** Projected position of the centre of the first (top) row and first (left) column. */
    val x0: Double, val y0: Double,
    /** Size of one cell of the frame, in projected units. */
    val dx: Double, val dy: Double,
) {
    /** Fractional column and row of a position; cell centres fall on whole numbers. */
    fun cell(lat: Double, lon: Double): DoubleArray {
        val p = proj.fwd(lat, lon)
        return doubleArrayOf((p[0] - x0) / dx, (y0 - p[1]) / dy)
    }

    /** A box in degrees (south, west, north, east) around [cols] × [rows] cells. */
    fun bounds(cols: Int, rows: Int): DoubleArray {
        if (proj is LatLon) {
            return doubleArrayOf(y0 - (rows - 0.5) * dy, x0 - dx / 2, y0 + dy / 2, x0 + (cols - 0.5) * dx)
        }
        var s = 90.0; var w = 180.0; var n = -90.0; var e = -180.0
        val k = 24
        for (i in 0..k) for (edge in 0..3) {
            val t = i / k.toDouble()
            val (c, r) = when (edge) {
                0 -> t * cols to 0.0
                1 -> t * cols to rows.toDouble()
                2 -> 0.0 to t * rows
                else -> cols.toDouble() to t * rows
            }
            val ll = proj.inv(x0 + (c - 0.5) * dx, y0 - (r - 0.5) * dy)
            s = min(s, ll[0]); n = max(n, ll[0]); w = min(w, ll[1]); e = max(e, ll[1])
        }
        return doubleArrayOf(s, w, n, e)
    }
}

/** A part of a composite's grid to unpack: columns [c0, c1) and rows [r0, r1), every [step]th cell (max of each block). */
data class Crop(val c0: Int, val r0: Int, val c1: Int, val r1: Int, val step: Int, val view: IntArray) {
    val id get() = "$c0,$r0,$c1,$r1,$step"
    /** Whether this piece still serves the view [w] was made for, at a fitting resolution. */
    fun serves(w: Crop): Boolean =
        c0 <= w.view[0] && r0 <= w.view[1] && c1 >= w.view[2] && r1 >= w.view[3] &&
            step < 2 * w.step && w.step < 3 * step
    override fun equals(other: Any?) = other is Crop && other.id == id
    override fun hashCode() = id.hashCode()
}

/** A multi-radar composite from one network: where its grid lies and how to fetch its frames. */
abstract class CompositeSource(
    val id: String,
    /** Short region name for the status bar. */
    val region: String,
    /** Where the data comes from, for the inspector. */
    val credit: String,
    val cols: Int, val rows: Int,
    /** The whole grid, at full resolution. */
    val geo: GridGeo,
) {
    abstract suspend fun latest(count: Int): List<FrameRef>
    /** Frames already on this device, oldest first, to show while [latest] asks the server. */
    open fun saved(count: Int): List<FrameRef> = emptyList()
    abstract suspend fun since(after: FrameRef?): List<FrameRef>
    abstract suspend fun load(ref: FrameRef, crop: Crop): RadarFrame
    /** Whether the grid has data at all at this cell (outside the network's reach is still "in" the grid). */
    open fun covers(col: Double, row: Double) = col >= 0 && row >= 0 && col < cols && row < rows

    /** The piece of the grid to unpack for the view [c], or null when the view misses the grid. */
    fun cropFor(c: Cam): Crop? {
        val west = Merc.lon(c.toWorldX(0f)); val east = west + (c.width / c.scale) * 360.0
        val north = Merc.lat(c.toWorldY(0f)); val south = Merc.lat(c.toWorldY(c.height.toFloat()))
        // The view's cells: sample its edges, since a projected grid doesn't line up with them.
        var vc0 = Double.MAX_VALUE; var vc1 = -Double.MAX_VALUE; var vr0 = Double.MAX_VALUE; var vr1 = -Double.MAX_VALUE
        val k = 8
        for (i in 0..k) {
            val t = i / k.toDouble()
            for ((la, lo) in listOf(north to west + t * (east - west), south to west + t * (east - west), north + t * (south - north) to west, north + t * (south - north) to east)) {
                val p = geo.cell(la, lo)
                vc0 = min(vc0, p[0]); vc1 = max(vc1, p[0]); vr0 = min(vr0, p[1]); vr1 = max(vr1, p[1])
            }
        }
        vc0 = floor(vc0 + 0.5); vc1 = floor(vc1 + 0.5) + 1; vr0 = floor(vr0 + 0.5); vr1 = floor(vr1 + 0.5) + 1
        if (vc1 < 0 || vc0 >= cols || vr1 < 0 || vr0 >= rows) return null
        // Unpack a third of a view beyond each side, so panning a little doesn't need another pass;
        // more would mean downloading far more than is on screen.
        val w = vc1 - vc0; val h = vr1 - vr0
        val mw = w * MARGIN; val mh = h * MARGIN
        val c0 = (vc0 - mw).coerceIn(0.0, cols.toDouble()).toInt(); val c1 = (vc1 + mw).coerceIn(0.0, cols.toDouble()).toInt()
        val r0 = (vr0 - mh).coerceIn(0.0, rows.toDouble()).toInt(); val r1 = (vr1 + mh).coerceIn(0.0, rows.toDouble()).toInt()
        // About one grid cell per screen pixel, and never more than MAX_SIDE cells a side.
        val perPx = max(w / c.width, h / c.height)
        val step = max(max(1, floor(perPx).toInt()), ceil(max(c1 - c0, r1 - r0) / MAX_SIDE.toDouble()).toInt())
        val view = intArrayOf(
            vc0.coerceIn(0.0, cols.toDouble()).toInt(), vr0.coerceIn(0.0, rows.toDouble()).toInt(),
            vc1.coerceIn(0.0, cols.toDouble()).toInt(), vr1.coerceIn(0.0, rows.toDouble()).toInt(),
        )
        return Crop(c0, r0, c1, r1, step, view)
    }

    /** The geometry of [crop] of a grid whose first cell centre is at ([x0], [y0]). */
    protected fun cropGeo(crop: Crop, x0: Double = geo.x0, y0: Double = geo.y0, dx: Double = geo.dx, dy: Double = geo.dy): GridGeo {
        val s = crop.step
        return GridGeo(geo.proj, x0 + (crop.c0 + (s - 1) / 2.0) * dx, y0 - (crop.r0 + (s - 1) / 2.0) * dy, dx * s, dy * s)
    }

    /** A reflectivity frame from [cw] × [ch] levels (2 + half-dB steps from -32 dBZ; 0 = nothing). */
    protected fun frame(key: String, timeMs: Long, levels: ByteArray, cw: Int, ch: Int, g: GridGeo): RadarFrame {
        val b = g.bounds(cw, ch)
        return RadarFrame(
            "$id|$key", Products.REF, timeMs, (b[0] + b[2]) / 2, (b[1] + b[3]) / 2, 0, 0f, 0,
            ch, cw, 0f, 0f, levels, ShortArray(3600) { -1 }, VALUES, BooleanArray(256), PALETTE, g,
        )
    }

    companion object {
        /** The largest piece unpacked at once, per side; also keeps within every phone's texture limit. */
        const val MAX_SIDE = 2048
        /** How much beyond the view, as a fraction of its size on each side, is unpacked. */
        const val MARGIN = 0.35

        val VALUES = FloatArray(256) { c -> if (c < 2) Float.NaN else -32f + (c - 2) * 0.5f }
        val PALETTE = IntArray(256) { c -> if (VALUES[c].isNaN()) 0 else Products.color(ProductKind.REF, VALUES[c]) }

        /** dBZ to a data level (0 for nothing worth showing). */
        fun level(dbz: Double): Byte =
            if (dbz.isNaN() || dbz < -30.0) 0 else (2 + Math.round((dbz.coerceAtMost(94.5) + 32.0) / 0.5)).toInt().coerceIn(2, 255).toByte()

        /** The frame key's source id and file key. */
        fun parseKey(frameKey: String): Pair<String, String> {
            val id = frameKey.substringBefore('|')
            return id to frameKey.substringAfter('|').substringAfter('|')
        }
    }
}

/** Every composite the app knows, most important first. */
object Composites {
    val all: List<CompositeSource> by lazy {
        listOf(Mrms.CONUS, Opera, Mrms.ALASKA, Mrms.HAWAII, Mrms.CARIB, Mrms.GUAM)
    }

    fun byId(id: String?) = all.firstOrNull { it.id == id }

    /** The composite for the view [c]: the one under its centre, else any it overlaps. */
    fun pick(c: Cam, current: CompositeSource? = null): CompositeSource? {
        val centre = all.firstOrNull { s -> s.geo.cell(c.lat, c.lon).let { s.covers(it[0], it[1]) } }
        if (centre != null) return centre
        if (current != null && current.cropFor(c) != null) return current
        return all.firstOrNull { it.cropFor(c) != null }
    }
}
