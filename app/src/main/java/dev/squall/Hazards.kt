package dev.squall

import dev.squall.data.Alert
import dev.squall.data.MapArea

/** One warning, watch or outlook category in force at a point. */
class Hazard(val name: String, val color: Int, val detail: String?, val untilMs: Long, val rank: Int, val ref: Any)

/** Whether (lat, lon) is inside [r], a closed ring of (lat, lon). */
fun insideRing(r: List<Pair<Double, Double>>, lat: Double, lon: Double): Boolean {
    var c = false
    var j = r.size - 1
    for (i in r.indices) {
        val (yi, xi) = r[i]; val (yj, xj) = r[j]
        if ((yi > lat) != (yj > lat) && lon < (xj - xi) * (lat - yi) / (yj - yi) + xi) c = !c
        j = i
    }
    return c
}

/** Even-odd test over several rings, so holes count. */
fun insideRings(rings: List<List<Pair<Double, Double>>>, lat: Double, lon: Double) = rings.count { insideRing(it, lat, lon) } % 2 == 1

/** Even-odd over each warning's rings: DWD areas carry holes; NWS polygons never overlap, so for them it's the same as any. */
fun alertsAt(alerts: List<Alert>, lat: Double, lon: Double) = alerts.filter { a -> insideRings(a.rings, lat, lon) }

fun watchesAt(watches: List<MapArea>, lat: Double, lon: Double, now: Long = System.currentTimeMillis()) =
    watches.filter { a -> (a.endsMs == 0L || a.endsMs > now) && insideRings(a.rings, lat, lon) }

fun outlookAt(outlook: List<MapArea>, lat: Double, lon: Double) = outlook.lastOrNull { a -> insideRings(a.rings, lat, lon) }

/** Warnings, then watches, then the outlook category, each most severe first. */
fun hazardsAt(
    alerts: List<Alert>, watches: List<MapArea>?, outlook: List<MapArea>?, lat: Double, lon: Double,
): List<Hazard> {
    val out = ArrayList<Hazard>()
    for (a in alertsAt(alerts, lat, lon)) {
        val r = if (a.level > 0) 60 + 8 * a.level else when (a.event) {
            "Tornado Warning" -> 100; "Extreme Wind Warning" -> 95; "Severe Thunderstorm Warning" -> 90
            "Snow Squall Warning" -> 85; "Flash Flood Warning" -> 80; else -> 75
        }
        // A higher damage threat, or a tornado that has been observed, ranks above the plain warning.
        val boost = (if (a.tags.any { it.contains("catastrophic") }) 8 else if (a.tags.any { it.contains("considerable") || it.contains("destructive") }) 4 else 0) +
            (if (a.tags.any { it == "Tornado: observed" }) 2 else 0)
        out += Hazard(a.event, a.argb, a.tags.take(2).joinToString(" · ").ifBlank { null }, a.expiresMs, r + boost, a)
    }
    if (watches != null) for (w in watchesAt(watches, lat, lon)) out += Hazard(w.name, w.fill, null, w.endsMs, 60 + w.rank, w)
    if (outlook != null) outlookAt(outlook, lat, lon)?.let { o ->
        val level = when (o.rank) { 3 -> 1; 4 -> 2; 5 -> 3; 6 -> 4; 8 -> 5; else -> 0 }
        out += Hazard(o.name, o.fill, if (level > 0) "$level/5" else null, o.endsMs, 10 + o.rank, o)
    }
    return out.sortedWith(compareByDescending<Hazard> { it.rank }.thenBy { it.untilMs })
}
