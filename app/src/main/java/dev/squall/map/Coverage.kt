package dev.squall.map

import dev.squall.data.Network
import dev.squall.data.network
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Where the app has radar: a disc around every radar it can show, at about the reach of its
 * data. Outside them the map gets a faint hatch, so "no echoes" and "no radar" look different.
 */
object Coverage {
    /** Reach of each network's data: NEXRAD Level 3 reflectivity, Canada's mosaic, European volumes. */
    fun reachKm(s: Site): Double = when (s.network) {
        Network.NEXRAD -> 460.0
        Network.TDWR -> 90.0
        Network.ECCC -> 240.0
        else -> 250.0
    }

    private const val STEPS = 72

    /** Each disc as triangles (x, y in world units, fanned from the radar), ready for the stencil. */
    fun triangles(sites: List<Site>): FloatArray {
        val out = FloatArray(sites.size * STEPS * 6)
        var k = 0
        val rx = DoubleArray(STEPS + 1); val ry = DoubleArray(STEPS + 1)
        for (s in sites) {
            val d = reachKm(s) / Earth.R
            val p1 = Math.toRadians(s.lat); val l1 = Math.toRadians(s.lon)
            for (i in 0..STEPS) {
                val b = 2 * Math.PI * i / STEPS
                val p2 = asin(sin(p1) * cos(d) + cos(p1) * sin(d) * cos(b))
                val l2 = l1 + atan2(sin(b) * sin(d) * cos(p1), cos(d) - sin(p1) * sin(p2))
                // Kept on the radar's side of the date line, so a disc there isn't torn across the map.
                rx[i] = s.wx + (Merc.x(Math.toDegrees(l2)) - s.wx).let { it - kotlin.math.floor(it + 0.5) }
                ry[i] = Merc.y(Math.toDegrees(p2).coerceIn(-85.0, 85.0))
            }
            for (i in 0 until STEPS) {
                out[k++] = s.wx.toFloat(); out[k++] = s.wy.toFloat()
                out[k++] = rx[i].toFloat(); out[k++] = ry[i].toFloat()
                out[k++] = rx[i + 1].toFloat(); out[k++] = ry[i + 1].toFloat()
            }
        }
        return out
    }

    /** Whether any radar reaches this point. */
    fun covered(sites: List<Site>, lat: Double, lon: Double): Boolean =
        sites.any { Earth.distanceKm(lat, lon, it.lat, it.lon) < reachKm(it) }
}
