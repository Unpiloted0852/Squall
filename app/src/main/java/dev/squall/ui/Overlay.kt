package dev.squall.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import dev.squall.gl.MapMarks
import dev.squall.gl.PlacedSprite
import dev.squall.gl.Sprite
import dev.squall.map.BaseMap
import dev.squall.map.Cam
import dev.squall.map.LabelKind
import dev.squall.map.Merc
import dev.squall.map.Site
import dev.squall.map.TileLabel
import kotlin.math.ceil
import kotlin.math.floor

/** Screen rectangles of drawn site markers, for tap hit-testing. */
class SiteHits { val list = ArrayList<Pair<RectF, Site>>() }

private val spriteCache = LruCache<String, Sprite>(800)

/**
 * Lays out labels and markers (with collision handling) for the current camera and hands them to
 * the GL renderer, which draws them pinned to the map in the same frame as the map itself.
 * Only the inspector crosshair, which belongs to the screen rather than the map, is drawn here.
 */
@Composable
fun MapOverlay(
    base: BaseMap,
    cam: Cam,
    selected: Site?,
    myLoc: Pair<Double, Double>?,
    showCities: Boolean,
    /** 0 hidden, 1 selected radar only, 2 all. */
    siteMode: Int,
    inspect: Offset?,
    hits: SiteHits,
    modifier: Modifier = Modifier,
    /** Live sweep: radar (lat, lon), azimuth of the newest radial, range in km. */
    sweep: Triple<Pair<Double, Double>, Float, Float>? = null,
    /** Place, airport and route labels from the vector tiles, best first. */
    tileLabels: List<TileLabel> = emptyList(),
    showTdwr: Boolean = true,
    /** Screen position of the radar, to draw a tail from the crosshair pointing at it (velocity). */
    radarAt: Offset? = null,
    /** Radial velocity under the crosshair in knots (negative toward the radar); null when there's none. */
    radarSpeed: Float? = null,
    /** Opacity for route shields, matching the road layer. */
    roadAlpha: Float = 1f,
    publish: (MapMarks) -> Unit,
) {
    val d = cam.density
    val paints = remember(d) { OverlayPaints(d) }
    val marks = remember(cam, selected, myLoc, showCities, siteMode, sweep, tileLabels, showTdwr, roadAlpha) {
        buildMarks(base, cam, paints, hits, selected, myLoc, showCities, siteMode, sweep, tileLabels, showTdwr, roadAlpha)
    }
    SideEffect { publish(marks) }

    if (inspect != null) androidx.compose.foundation.Canvas(modifier) {
        drawIntoCanvas { cv ->
            val c = cv.nativeCanvas
            val x = inspect.x; val y = inspect.y
            c.drawCircle(x, y, 14 * d, paints.crossHalo)
            c.drawCircle(x, y, 14 * d, paints.cross)
            c.drawLine(x - 24 * d, y, x - 6 * d, y, paints.cross)
            c.drawLine(x + 6 * d, y, x + 24 * d, y, paints.cross)
            c.drawLine(x, y - 24 * d, x, y - 6 * d, paints.cross)
            c.drawLine(x, y + 6 * d, x, y + 24 * d, paints.cross)
            // Tail toward the radar: velocity is measured along this line (toward/away from it).
            radarAt?.let { r ->
                val dx = r.x - x; val dy = r.y - y
                val len = kotlin.math.hypot(dx, dy)
                if (len > 16 * d) {
                    val ux = dx / len; val uy = dy / len
                    // Always points at the radar; its length grows with the speed, and its colour says
                    // which way: green coming toward the radar, red going away (as on the colour scale).
                    val kt = radarSpeed?.takeIf { !it.isNaN() }
                    val end = minOf(len, (14 + 18 + kotlin.math.abs(kt ?: 0f) * 0.9f).coerceAtMost(124f) * d)
                    val (line, head) = when {
                        kt == null || kotlin.math.abs(kt) < 1f -> paints.tail to paints.tailHead
                        kt < 0 -> paints.tailIn to paints.tailInHead
                        else -> paints.tailOut to paints.tailOutHead
                    }
                    val x0 = x + ux * 14 * d; val y0 = y + uy * 14 * d
                    val x1 = x + ux * end; val y1 = y + uy * end
                    // Arrowhead at the far end, pointing at the radar.
                    val a = 8 * d
                    val px = -uy; val py = ux
                    val path = android.graphics.Path().apply {
                        moveTo(x1 + ux * a, y1 + uy * a)
                        lineTo(x1 - ux * a * 0.2f + px * a * 0.7f, y1 - uy * a * 0.2f + py * a * 0.7f)
                        lineTo(x1 - ux * a * 0.2f - px * a * 0.7f, y1 - uy * a * 0.2f - py * a * 0.7f)
                        close()
                    }
                    // Dark outline under the shaft and the head alike, so both stand out on any echo.
                    c.drawLine(x0, y0, x1, y1, paints.tailHalo)
                    c.drawPath(path, paints.tailHeadHalo)
                    c.drawLine(x0, y0, x1, y1, line)
                    c.drawPath(path, head)
                }
            }
        }
    }
}

/** Lays out the labels and markers for one camera, outside Compose (the car screen uses this too). */
fun buildMarks(
    base: BaseMap, cam: Cam, paints: OverlayPaints, hits: SiteHits, selected: Site?, myLoc: Pair<Double, Double>?,
    showCities: Boolean, siteMode: Int, sweep: Triple<Pair<Double, Double>, Float, Float>?,
    tileLabels: List<TileLabel>, showTdwr: Boolean, roadAlpha: Float,
    /** Extra margin, in dp, around each radar marker that still counts as a tap on it (the car's screen). */
    hitPad: Float = 6f,
): MapMarks = Layout(cam, paints, hits, roadAlpha, hitPad).run {
    build(base, selected, myLoc, showCities, siteMode, tileLabels, showTdwr)
    MapMarks(out, sweep?.let { sweepLine(it) })
}

/** World-coordinate segment from the radar along the newest radial. */
private fun sweepLine(s: Triple<Pair<Double, Double>, Float, Float>): FloatArray {
    val (site, az, rk) = s
    val (la, lo) = site
    val br = Math.toRadians(az.toDouble()); val dr = rk / 6371.0
    val p1 = Math.toRadians(la)
    val p2 = Math.asin(Math.sin(p1) * Math.cos(dr) + Math.cos(p1) * Math.sin(dr) * Math.cos(br))
    val l2 = Math.toRadians(lo) + Math.atan2(Math.sin(br) * Math.sin(dr) * Math.cos(p1), Math.cos(dr) - Math.sin(p1) * Math.sin(p2))
    return floatArrayOf(Merc.x(lo).toFloat(), Merc.y(la).toFloat(), Merc.x(Math.toDegrees(l2)).toFloat(), Merc.y(Math.toDegrees(p2)).toFloat())
}

private class Layout(val cam: Cam, val paints: OverlayPaints, val hits: SiteHits, val roadAlpha: Float, val hitPad: Float = 6f) {
    val d = cam.density
    val w = cam.width.toFloat(); val h = cam.height.toFloat()
    val placed = ArrayList<RectF>()
    val out = ArrayList<PlacedSprite>()

    /**
     * Places one item. [rel] is its box relative to the anchor; [draw] paints it with the anchor
     * at the origin. Bitmaps are cached by [key], which must capture everything that affects pixels.
     */
    fun put(key: String, wx: Double, wy: Double, rel: RectF, collide: Boolean = true, alpha: Float = 1f, draw: (Canvas) -> Unit): RectF? {
        val x = cam.toScreenX(wx); val y = cam.toScreenY(wy)
        val r = RectF(rel).apply { offset(x, y) }
        if (collide && placed.any { RectF.intersects(it, r) }) return null
        val k = "$key|$d"
        val s = spriteCache.get(k) ?: run {
            val pad = 4 * d
            val ox = floor(rel.left - pad).toInt(); val oy = floor(rel.top - pad).toInt()
            val bw = ceil(rel.right + pad).toInt() - ox; val bh = ceil(rel.bottom + pad).toInt() - oy
            val bmp = Bitmap.createBitmap(bw.coerceAtLeast(1), bh.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            c.translate(-ox.toFloat(), -oy.toFloat())
            draw(c)
            Sprite(bmp, ox, oy).also { spriteCache.put(k, it) }
        }
        out += PlacedSprite(wx, wy, s, alpha)
        return r
    }

    fun onScreen(wx: Double, wy: Double, m: Float): Boolean {
        val x = cam.toScreenX(wx); val y = cam.toScreenY(wy)
        return x >= -m && y >= -m && x <= w + m && y <= h + m
    }

    fun build(
        base: BaseMap, selected: Site?, myLoc: Pair<Double, Double>?, showCities: Boolean, siteMode: Int,
        tileLabels: List<TileLabel>, showTdwr: Boolean,
    ) {
        // My location.
        myLoc?.let { (la, lo) ->
            val wx = Merc.x(lo); val wy = Merc.y(la)
            if (onScreen(wx, wy, 20f)) {
                put("loc", wx, wy, RectF(-9 * d, -9 * d, 9 * d, 9 * d), collide = false) { c ->
                    c.drawCircle(0f, 0f, 9 * d, paints.locHalo)
                    c.drawCircle(0f, 0f, 6 * d, paints.white)
                    c.drawCircle(0f, 0f, 4.5f * d, paints.locDot)
                }?.let { placed += it }
            }
        }

        // Radar sites: selected first so it always gets its label; others give way on overlap.
        hits.list.clear()
        if (siteMode > 0) {
            val labelled = cam.zoom >= 4.6
            val ordered = base.sites.filter { if (siteMode == 1) it.icao == selected?.icao else showTdwr || !it.tdwr || it.icao == selected?.icao }
                .sortedWith(compareByDescending<Site> { it.icao == selected?.icao }.thenBy { it.tdwr })
            for (s in ordered) {
                if (!onScreen(s.wx, s.wy, 40f)) continue
                val x = cam.toScreenX(s.wx); val y = cam.toScreenY(s.wy)
                val sel = s.icao == selected?.icao
                val k = paints.siteScale
                val tw = paints.site.measureText(s.icao)
                val rel = RectF(-tw / 2 - 5 * d * k, -9 * d * k, tw / 2 + 5 * d * k, 9 * d * k)
                val r = if (sel || labelled) put("site|${s.icao}|$sel|$k", s.wx, s.wy, rel, collide = !sel) { c ->
                    c.drawRoundRect(rel, 4 * d * k, 4 * d * k, if (sel) paints.siteSelBg else paints.siteBg)
                    c.drawRoundRect(rel, 4 * d * k, 4 * d * k, if (sel) paints.siteSelStroke else if (s.tdwr) paints.tdwrStroke else paints.siteStroke)
                    c.drawText(s.icao, 0f, 4 * d * k, if (sel) paints.siteSelText else if (s.tdwr) paints.tdwrText else paints.site)
                } else null
                val pad = hitPad * d
                if (r != null) {
                    placed += r
                    hits.list += RectF(r.left - pad, r.top - pad, r.right + pad, r.bottom + pad) to s
                } else {
                    val dot = 3.2f * d * k
                    put("sitedot|${s.tdwr}|$k", s.wx, s.wy, RectF(-dot, -dot, dot, dot), collide = false) { c ->
                        c.drawCircle(0f, 0f, dot, if (s.tdwr) paints.tdwrDot else paints.siteDot)
                    }
                    val reach = maxOf(16 * d, dot + pad)
                    hits.list += RectF(x - reach, y - reach, x + reach, y + reach) to s
                }
            }
        }

        val tiledPlaces = tileLabels.any { it.kind != LabelKind.AIRPORT && it.kind != LabelKind.SHIELD }
        if (tileLabels.isNotEmpty()) tileLabels(tileLabels)

        // Bundled city labels (offline fallback), largest first.
        if (showCities && !tiledPlaces) {
            val minPop = when {
                cam.zoom < 4.0 -> 3_000_000
                cam.zoom < 5.0 -> 800_000
                cam.zoom < 6.0 -> 200_000
                cam.zoom < 7.0 -> 60_000
                cam.zoom < 8.0 -> 15_000
                else -> 0
            }
            var n = 0
            for (city in base.cities) {
                if (city.pop < minPop) break
                if (!onScreen(city.wx, city.wy, 0f)) continue
                val p = if (city.pop >= 1_000_000) paints.cityBig else paints.city
                val tw = p.measureText(city.name)
                val rel = RectF(-tw / 2 - 3 * d, -16 * d, tw / 2 + 3 * d, 3 * d)
                val r = put("city|${city.name}|${p === paints.cityBig}", city.wx, city.wy, rel) { c ->
                    c.drawCircle(0f, 0f, 2.2f * d, paints.cityDot)
                    c.drawText(city.name, 0f, -5 * d, paints.halo(p))
                    c.drawText(city.name, 0f, -5 * d, p)
                } ?: continue
                placed += r
                if (++n > 70) break
            }
        }
    }

    fun tileLabels(labels: List<TileLabel>) {
        val shields = HashMap<String, MutableList<Pair<Float, Float>>>()
        var n = 0
        for (l in labels) {
            if (n > 90) break
            if (!onScreen(l.wx, l.wy, 0f)) continue
            val x = cam.toScreenX(l.wx); val y = cam.toScreenY(l.wy)
            when (l.kind) {
                LabelKind.SHIELD -> {
                    // One shield per route every ~180 dp; the tiles repeat refs on every segment.
                    val near = shields[l.text]?.any { (px, py) -> (px - x) * (px - x) + (py - y) * (py - y) < (180 * d) * (180 * d) } == true
                    if (near) continue
                    val (bg, fg) = paints.shield(l.network)
                    val tw = fg.measureText(l.text)
                    val rel = RectF(-tw / 2 - 4 * d, -7 * d, tw / 2 + 4 * d, 7 * d)
                    val r = put("shield|${l.text}|${l.network}", l.wx, l.wy, rel, alpha = roadAlpha) { c ->
                        c.drawRoundRect(rel, 3 * d, 3 * d, bg)
                        c.drawRoundRect(rel, 3 * d, 3 * d, paints.shieldStroke)
                        c.drawText(l.text, 0f, 3.5f * d, fg)
                    } ?: continue
                    placed += r
                    shields.getOrPut(l.text) { ArrayList() } += x to y
                }
                LabelKind.AIRPORT -> {
                    val p = paints.airport
                    val sub = if (cam.zoom >= 10.5) l.sub else null
                    val tw = maxOf(p.measureText(l.text), sub?.let { paints.airportSub.measureText(it) } ?: 0f)
                    val rel = RectF(-tw / 2 - 3 * d, -8 * d, tw / 2 + 3 * d, (if (sub != null) 26 else 15) * d)
                    val r = put("apt|${l.text}|$sub", l.wx, l.wy, rel) { c ->
                        c.drawText("✈", 0f, 4 * d, paints.halo(paints.airportIcon)); c.drawText("✈", 0f, 4 * d, paints.airportIcon)
                        c.drawText(l.text, 0f, 15 * d, paints.halo(p)); c.drawText(l.text, 0f, 15 * d, p)
                        if (sub != null) {
                            c.drawText(sub, 0f, 26 * d, paints.halo(paints.airportSub)); c.drawText(sub, 0f, 26 * d, paints.airportSub)
                        }
                    } ?: continue
                    placed += r
                }
                else -> {
                    val p = when (l.kind) {
                        LabelKind.CITY -> if (l.priority <= 3 || cam.zoom >= 8) paints.cityBig else paints.city
                        LabelKind.TOWN -> paints.city
                        LabelKind.SUBURB -> paints.suburb
                        else -> paints.village
                    }
                    val dot = l.kind != LabelKind.SUBURB && cam.zoom < 11.5
                    val tw = p.measureText(l.text)
                    val ty = if (dot) -5 * d else 4 * d
                    val rel = RectF(-tw / 2 - 3 * d, ty - p.textSize, tw / 2 + 3 * d, if (dot) 3 * d else ty + 3 * d)
                    val r = put("place|${l.text}|${l.kind}|${p.textSize}|${p.color}|$dot", l.wx, l.wy, rel) { c ->
                        if (dot) c.drawCircle(0f, 0f, 2.2f * d, paints.cityDot)
                        c.drawText(l.text, 0f, ty, paints.halo(p))
                        c.drawText(l.text, 0f, ty, p)
                    } ?: continue
                    placed += r
                }
            }
            n++
        }
    }
}

/** [siteScale] enlarges the radar markers (the car's screen, where they're tapped at arm's length). */
class OverlayPaints(private val d: Float, val siteScale: Float = 1f) {
    private fun p(color: Long, size: Float = 0f, bold: Boolean = false, style: Paint.Style = Paint.Style.FILL, stroke: Float = 0f) =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color.toInt(); textSize = size * d; this.style = style; strokeWidth = stroke * d
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-medium", if (bold) Typeface.BOLD else Typeface.NORMAL)
        }

    val white = p(0xFFFFFFFF)
    val locDot = p(0xFF2E8BFF)
    val locHalo = p(0x552E8BFF)
    val site = p(0xFFD0D6DE, 10.5f * siteScale, bold = true).apply { typeface = Typeface.MONOSPACE; isFakeBoldText = true }
    val siteSelText = p(0xFF0B0F14, 10.5f * siteScale, bold = true).apply { typeface = Typeface.MONOSPACE; isFakeBoldText = true }
    val siteBg = p(0xC0121820)
    val siteSelBg = p(0xFF2DD4BF)
    val siteStroke = p(0x80A0AAB8, style = Paint.Style.STROKE, stroke = 1f * siteScale)
    val siteSelStroke = p(0xFFFFFFFF, style = Paint.Style.STROKE, stroke = 1.2f * siteScale)
    val siteDot = p(0xB0A0AAB8)
    val tdwrText = p(0xFFB9A6E8, 10.5f * siteScale, bold = true).apply { typeface = Typeface.MONOSPACE; isFakeBoldText = true }
    val tdwrStroke = p(0x80A08AD8, style = Paint.Style.STROKE, stroke = 1f * siteScale)
    val tdwrDot = p(0xB0A08AD8)
    val city = p(0xFFC4CAD2, 11.5f)
    val cityBig = p(0xFFE6EAF0, 13f, bold = true)
    val cityDot = p(0xFFB0B8C4)
    val village = p(0xFFAEB5BE, 10.5f)
    val suburb = p(0xFF8D96A1, 10.5f).apply { letterSpacing = 0.06f }
    val airport = p(0xFF9CC8FF, 10.5f, bold = true)
    val airportSub = p(0xFF7FA6D0, 9.5f)
    val airportIcon = p(0xFF9CC8FF, 12f)
    val shieldStroke = p(0x60000000, style = Paint.Style.STROKE, stroke = 1f)
    private val shieldText = p(0xFFFFFFFF, 9.5f, bold = true)
    private val shieldDark = p(0xFF111111, 9.5f, bold = true)
    private val interstate = p(0xFF2F57A8)
    private val usHwy = p(0xFFE4E6EA)
    private val stateHwy = p(0xFF3C4550)
    /** Background and text paint for a route shield, by OpenMapTiles network. */
    fun shield(network: String): Pair<Paint, Paint> = when {
        network == "us-interstate" -> interstate to shieldText
        network == "us-highway" -> usHwy to shieldDark
        else -> stateHwy to shieldText
    }
    val cross = p(0xFFFFFFFF, style = Paint.Style.STROKE, stroke = 1.6f)
    val crossHalo = p(0x66000000, style = Paint.Style.STROKE, stroke = 4f)
    val tail = p(0xFF2DD4BF, style = Paint.Style.STROKE, stroke = 2f).apply { strokeCap = Paint.Cap.ROUND }
    val tailHalo = p(0x80000000, style = Paint.Style.STROKE, stroke = 4.5f).apply { strokeCap = Paint.Cap.ROUND }
    val tailHeadHalo = p(0x80000000, style = Paint.Style.FILL_AND_STROKE, stroke = 2.5f).apply { strokeJoin = Paint.Join.ROUND }
    val tailHead = p(0xFF2DD4BF)
    val tailIn = p(0xFF22C55E, style = Paint.Style.STROKE, stroke = 2.5f).apply { strokeCap = Paint.Cap.ROUND }
    val tailInHead = p(0xFF22C55E)
    val tailOut = p(0xFFEF4444, style = Paint.Style.STROKE, stroke = 2.5f).apply { strokeCap = Paint.Cap.ROUND }
    val tailOutHead = p(0xFFEF4444)
    private val halos = HashMap<Paint, Paint>()
    fun halo(src: Paint) = halos.getOrPut(src) {
        Paint(src).apply { style = Paint.Style.STROKE; strokeWidth = 3f * d; color = 0xD00B0F14.toInt(); strokeJoin = Paint.Join.ROUND }
    }
}
