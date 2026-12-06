package dev.squall.map

import android.content.Context
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan

/** Web Mercator in normalised world units: x, y in [0, 1], y down. */
object Merc {
    fun x(lon: Double) = (lon + 180.0) / 360.0
    fun y(lat: Double): Double {
        val l = Math.toRadians(lat.coerceIn(-85.0, 85.0))
        return (1.0 - ln(tan(l) + 1.0 / cos(l)) / PI) / 2.0
    }
    fun lon(x: Double) = (x - floor(x)) * 360.0 - 180.0
    fun lat(y: Double) = Math.toDegrees(atan(sinh(PI * (1.0 - 2.0 * y))))
}

object Earth {
    const val R = 6371.0

    fun distanceKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1); val p2 = Math.toRadians(lat2)
        val dp = p2 - p1; val dl = Math.toRadians(lon2 - lon1)
        val a = sin(dp / 2).pow(2) + cos(p1) * cos(p2) * sin(dl / 2).pow(2)
        return 2 * R * asin(min(1.0, sqrt(a)))
    }

    fun bearingDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1); val p2 = Math.toRadians(lat2)
        val dl = Math.toRadians(lon2 - lon1)
        val b = atan2(sin(dl) * cos(p2), cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl))
        return (Math.toDegrees(b) + 360.0) % 360.0
    }

    /** Beam centre height above the radar [km] at slant range [km], 4/3 earth model. */
    fun beamHeightKm(rangeKm: Double, elevDeg: Double): Double {
        val ka = R * 4.0 / 3.0
        val e = Math.toRadians(elevDeg)
        return sqrt(rangeKm * rangeKm + ka * ka + 2 * rangeKm * ka * sin(e)) - ka
    }
}

/** Immutable camera snapshot shared between UI and renderer. */
data class Cam(
    val cx: Double, val cy: Double, val zoom: Double,
    val width: Int, val height: Int, val density: Float,
) {
    val scale: Double get() = 256.0 * density * 2.0.pow(zoom)
    /** Screen x of the copy of [wx] nearest the centre: the world repeats east and west. */
    fun toScreenX(wx: Double): Float {
        var dx = wx - cx
        dx -= floor(dx + 0.5)
        return (dx * scale + width / 2.0).toFloat()
    }
    /** Screen x without wrapping, for drawing one particular copy of the world. */
    fun toScreenXRaw(wx: Double) = ((wx - cx) * scale + width / 2.0).toFloat()
    fun toScreenY(wy: Double) = ((wy - cy) * scale + height / 2.0).toFloat()
    fun toWorldX(sx: Float) = cx + (sx - width / 2.0) / scale
    fun toWorldY(sy: Float) = cy + (sy - height / 2.0) / scale
    val lat get() = Merc.lat(cy)
    val lon get() = Merc.lon(cx)
}

class LineLayer(val verts: FloatArray) // GL_LINES pairs, world coords
class FillLayer(val verts: FloatArray) // triangles, world coords

class City(val name: String, val lat: Double, val lon: Double, val pop: Int) {
    val wx = Merc.x(lon); val wy = Merc.y(lat)
}

class Site(val icao: String, val name: String, val state: String, val lat: Double, val lon: Double, val elevFt: Double, val tz: String? = null) {
    val id3 get() = icao.substring(1)
    val wx = Merc.x(lon); val wy = Merc.y(lat)
    /** FAA Terminal Doppler Weather Radar: short range, fast updates, reflectivity and velocity only. */
    val tdwr get() = icao.startsWith("T") && icao != "TJUA"
    val label get() = (if (state.isNotEmpty()) "$name, $state" else name) + if (tdwr) " · TDWR" else ""
}

class BaseMap(
    val land: FillLayer, val lakes: FillLayer,
    val coast: LineLayer, val countries: LineLayer, val states: LineLayer,
    val counties: LineLayer, val roads: LineLayer,
    val cities: List<City>, val sites: List<Site>,
) {
    companion object {
        @Volatile private var cached: BaseMap? = null

        fun load(ctx: Context): BaseMap = cached ?: synchronized(this) {
            cached ?: build(ctx).also { cached = it }
        }

        private fun bytes(ctx: Context, n: String) =
            ByteBuffer.wrap(ctx.assets.open(n).use { it.readBytes() }).order(ByteOrder.LITTLE_ENDIAN)

        private fun lines(ctx: Context, n: String): LineLayer {
            val b = bytes(ctx, n)
            val count = b.int
            var segs = 0
            // First pass sizes the segment array.
            val start = b.position()
            repeat(count) { val np = b.int; segs += np - 1; b.position(b.position() + np * 8) }
            b.position(start)
            val v = FloatArray(segs * 4)
            var k = 0
            repeat(count) {
                val np = b.int
                var px = b.float; var py = b.float
                for (i in 1 until np) {
                    val x = b.float; val y = b.float
                    v[k++] = px; v[k++] = py; v[k++] = x; v[k++] = y
                    px = x; py = y
                }
            }
            return LineLayer(v)
        }

        private fun fill(ctx: Context, n: String): FillLayer {
            val b = bytes(ctx, n)
            val nv = b.int
            val v = FloatArray(nv * 2)
            b.asFloatBuffer().get(v)
            return FillLayer(v)
        }

        private fun build(ctx: Context): BaseMap {
            val cities = ctx.assets.open("cities.csv").bufferedReader().readLines().mapNotNull {
                val p = it.split(',')
                if (p.size < 4) null else City(p[0], p[1].toDouble(), p[2].toDouble(), p[3].toDouble().toInt())
            }
            val sites = ctx.assets.open("sites.csv").bufferedReader().readLines().mapNotNull {
                val p = it.split(',')
                if (p.size < 6) null else Site(p[0], p[1], p[2], p[3].toDouble(), p[4].toDouble(), p[5].toDouble(), p.getOrNull(6)?.takeIf { it.isNotBlank() })
            }.sortedBy { it.icao }
            return BaseMap(
                fill(ctx, "land.bin"), fill(ctx, "lakes.bin"),
                lines(ctx, "coast.bin"), lines(ctx, "countries.bin"), lines(ctx, "states.bin"),
                lines(ctx, "counties.bin"), lines(ctx, "roads.bin"),
                cities, sites,
            )
        }
    }
}
