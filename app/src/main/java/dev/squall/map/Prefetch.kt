package dev.squall.map

/**
 * The area worth loading ahead of the user: what's on screen plus a margin all round, so
 * lightning and warnings are already there when the map is panned. Boxes are
 * south, north, west, east in degrees.
 */
object Prefetch {
    /** [view] grown on every side by its own size, but at least [minDeg]; clamped to the map. */
    fun expand(view: DoubleArray, minDeg: Double = 8.0): DoubleArray {
        val (s, n, w, e) = view.toList()
        val dy = maxOf(n - s, minDeg); val dx = maxOf(e - w, minDeg)
        val w2 = w - dx; val e2 = e + dx
        // Past the date line, just take the whole width.
        return if (w2 < -180 || e2 > 180) doubleArrayOf((s - dy).coerceAtLeast(-85.0), (n + dy).coerceAtMost(85.0), -180.0, 180.0)
        else doubleArrayOf((s - dy).coerceAtLeast(-85.0), (n + dy).coerceAtMost(85.0), w2, e2)
    }

    fun intersects(box: DoubleArray, s: Double, n: Double, w: Double, e: Double): Boolean =
        box[0] <= n && box[1] >= s && box[2] <= e && box[3] >= w

    /** Distance in degrees (roughly) from the box's centre to a point, for picking the nearest first. */
    fun fromCentre(box: DoubleArray, lat: Double, lon: Double): Double {
        val cLat = (box[0] + box[1]) / 2; val cLon = (box[2] + box[3]) / 2
        return Math.hypot(lat - cLat, (lon - cLon) * Math.cos(Math.toRadians(cLat)))
    }
}
