package dev.squall

import dev.squall.data.Alert
import dev.squall.data.MapArea
import dev.squall.data.StormSet
import dev.squall.gl.AlertShape
import dev.squall.gl.AreaShape
import dev.squall.map.Merc

/** Warning outlines in world coordinates. */
fun alertShapesOf(list: List<Alert>): List<AlertShape> = list.map { a ->
    val pts = ArrayList<Float>()
    for (r in a.rings) for (i in 1 until r.size) {
        pts += Merc.x(r[i - 1].second).toFloat(); pts += Merc.y(r[i - 1].first).toFloat()
        pts += Merc.x(r[i].second).toFloat(); pts += Merc.y(r[i].first).toFloat()
    }
    AlertShape(pts.toFloatArray(), a.argb)
}

/** Storm tracks with a forecast: past in grey, forecast in white. */
fun stormLinesOf(set: StormSet?): List<AlertShape> {
    val past = ArrayList<Float>(); val fcst = ArrayList<Float>()
    fun seg(out: ArrayList<Float>, a: Pair<Double, Double>, b: Pair<Double, Double>) {
        out += Merc.x(a.second).toFloat(); out += Merc.y(a.first).toFloat(); out += Merc.x(b.second).toFloat(); out += Merc.y(b.first).toFloat()
    }
    for (c in set?.cells.orEmpty()) {
        if (c.forecast.isEmpty()) continue
        var prev = c.pos
        for (p in c.past) { seg(past, prev, p); prev = p }
        prev = c.pos
        for (p in c.forecast) { seg(fcst, prev, p); prev = p }
    }
    return listOf(AlertShape(past.toFloatArray(), 0xFF8A949F.toInt()), AlertShape(fcst.toFloatArray(), 0xFFFFFFFF.toInt()))
}

/** Outlook categories (outlined) under watches, as filled shapes; expired watches left out. */
fun areaShapesOf(outlook: List<MapArea>, watches: List<MapArea>, now: Long = System.currentTimeMillis()): List<AreaShape> =
    outlook.map { areaShape(it, 0x2E, true) } + watches.filter { it.endsMs == 0L || it.endsMs > now }.map { areaShape(it, 0x40, false) }

/**
 * A light wash of colour inside warnings that cover whole regions (DWD), least severe first; the
 * outline itself comes from [alertShapesOf]. Yellow (level 1) often covers half the country, so it stays
 * faintest. NWS storm-based polygons stay outlines only.
 */
fun alertFillsOf(list: List<Alert>): List<AreaShape> =
    list.filter { it.level > 0 }.sortedBy { it.level }.map { a ->
        areaShape(a.rings, ((when (a.level) { 1 -> 0x14; 2 -> 0x26; else -> 0x36 }) shl 24) or (a.argb and 0xFFFFFF), null)
    }

fun areaShape(a: MapArea, alpha: Int, outline: Boolean): AreaShape =
    areaShape(a.rings, (alpha shl 24) or (a.fill and 0xFFFFFF), if (outline) (0xD0 shl 24) or (a.stroke and 0xFFFFFF) else null)

/** Filled [rings] (even-odd, so holes stay clear), outlined when [stroke] is given. */
fun areaShape(rings: List<List<Pair<Double, Double>>>, fill: Int, stroke: Int?): AreaShape {
    val outline = stroke != null
    val fans = ArrayList<Float>(); val lines = ArrayList<Float>()
    var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
    for (r in rings) {
        val xs = FloatArray(r.size) { Merc.x(r[it].second).toFloat() }; val ys = FloatArray(r.size) { Merc.y(r[it].first).toFloat() }
        for (i in 1 until r.size - 1) { fans += xs[0]; fans += ys[0]; fans += xs[i]; fans += ys[i]; fans += xs[i + 1]; fans += ys[i + 1] }
        if (outline) for (i in 1 until r.size) { lines += xs[i - 1]; lines += ys[i - 1]; lines += xs[i]; lines += ys[i] }
        for (i in xs.indices) { x0 = minOf(x0, xs[i]); x1 = maxOf(x1, xs[i]); y0 = minOf(y0, ys[i]); y1 = maxOf(y1, ys[i]) }
    }
    val quad = floatArrayOf(x0, y0, x1, y0, x0, y1, x1, y0, x1, y1, x0, y1)
    return AreaShape(fans.toFloatArray(), quad, fill, lines.toFloatArray(), stroke ?: 0)
}
