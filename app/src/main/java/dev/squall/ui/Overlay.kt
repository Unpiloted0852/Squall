package dev.squall.ui

import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import dev.squall.map.BaseMap
import dev.squall.map.Cam
import dev.squall.map.Merc
import dev.squall.map.Site

/** Screen rectangles of drawn site markers, for tap hit-testing. */
class SiteHits { val list = ArrayList<Pair<RectF, Site>>() }

@Composable
fun MapOverlay(
    base: BaseMap,
    cam: Cam,
    selected: Site?,
    myLoc: Pair<Double, Double>?,
    showCities: Boolean,
    showSites: Boolean,
    inspect: Offset?,
    hits: SiteHits,
    modifier: Modifier = Modifier,
    /** Live sweep: radar (lat, lon), azimuth of the newest radial, range in km. */
    sweep: Triple<Pair<Double, Double>, Float, Float>? = null,
) {
    val d = cam.density
    val paints = remember(d) { OverlayPaints(d) }
    Canvas(modifier) {
        drawIntoCanvas { cv ->
            val c = cv.nativeCanvas
            val w = size.width; val h = size.height
            val placed = ArrayList<RectF>()

            // Live sweep line from the radar along the newest radial.
            sweep?.let { (site, az, rk) ->
                val (la, lo) = site
                val x0 = cam.toScreenX(Merc.x(lo)); val y0 = cam.toScreenY(Merc.y(la))
                val br = Math.toRadians(az.toDouble()); val dr = rk / 6371.0
                val p1 = Math.toRadians(la)
                val p2 = Math.asin(Math.sin(p1) * Math.cos(dr) + Math.cos(p1) * Math.sin(dr) * Math.cos(br))
                val l2 = Math.toRadians(lo) + Math.atan2(Math.sin(br) * Math.sin(dr) * Math.cos(p1), Math.cos(dr) - Math.sin(p1) * Math.sin(p2))
                val x1 = cam.toScreenX(Merc.x(Math.toDegrees(l2))); val y1 = cam.toScreenY(Merc.y(Math.toDegrees(p2)))
                c.drawLine(x0, y0, x1, y1, paints.sweep)
            }

            // My location.
            myLoc?.let { (la, lo) ->
                val x = cam.toScreenX(Merc.x(lo)); val y = cam.toScreenY(Merc.y(la))
                if (x in -20f..w + 20 && y in -20f..h + 20) {
                    c.drawCircle(x, y, 9 * d, paints.locHalo)
                    c.drawCircle(x, y, 6 * d, paints.white)
                    c.drawCircle(x, y, 4.5f * d, paints.locDot)
                    placed += RectF(x - 8 * d, y - 8 * d, x + 8 * d, y + 8 * d)
                }
            }

            // Radar sites.
            hits.list.clear()
            if (showSites) {
                val labelled = cam.zoom >= 4.6
                // Selected radar first so it always gets its label; others give way on overlap.
                val ordered = base.sites.sortedByDescending { it.icao == selected?.icao }
                for (s in ordered) {
                    val x = cam.toScreenX(s.wx); val y = cam.toScreenY(s.wy)
                    if (x < -40 || y < -20 || x > w + 40 || y > h + 20) continue
                    val sel = s.icao == selected?.icao
                    val tw = paints.site.measureText(s.icao)
                    val r = RectF(x - tw / 2 - 5 * d, y - 9 * d, x + tw / 2 + 5 * d, y + 9 * d)
                    if (sel || (labelled && placed.none { RectF.intersects(it, r) })) {
                        c.drawRoundRect(r, 4 * d, 4 * d, if (sel) paints.siteSelBg else paints.siteBg)
                        c.drawRoundRect(r, 4 * d, 4 * d, if (sel) paints.siteSelStroke else paints.siteStroke)
                        c.drawText(s.icao, x, y + 4 * d, if (sel) paints.siteSelText else paints.site)
                        placed += r
                        hits.list += RectF(r.left - 6 * d, r.top - 6 * d, r.right + 6 * d, r.bottom + 6 * d) to s
                    } else {
                        c.drawCircle(x, y, 3.2f * d, paints.siteDot)
                        hits.list += RectF(x - 16 * d, y - 16 * d, x + 16 * d, y + 16 * d) to s
                    }
                }
            }

            // City labels, largest first, skipping collisions.
            if (showCities) {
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
                    val x = cam.toScreenX(city.wx); val y = cam.toScreenY(city.wy)
                    if (x < 0 || y < 0 || x > w || y > h) continue
                    val big = city.pop >= 1_000_000
                    val p = if (big) paints.cityBig else paints.city
                    val tw = p.measureText(city.name)
                    val r = RectF(x - tw / 2 - 3 * d, y - 16 * d, x + tw / 2 + 3 * d, y + 3 * d)
                    if (placed.any { RectF.intersects(it, r) }) continue
                    placed += r
                    c.drawCircle(x, y, 2.2f * d, paints.cityDot)
                    c.drawText(city.name, x, y - 5 * d, paints.halo(p))
                    c.drawText(city.name, x, y - 5 * d, p)
                    if (++n > 70) break
                }
            }

            // Inspector crosshair.
            inspect?.let { o ->
                val x = o.x; val y = o.y
                c.drawCircle(x, y, 14 * d, paints.crossHalo)
                c.drawCircle(x, y, 14 * d, paints.cross)
                c.drawLine(x - 24 * d, y, x - 6 * d, y, paints.cross)
                c.drawLine(x + 6 * d, y, x + 24 * d, y, paints.cross)
                c.drawLine(x, y - 24 * d, x, y - 6 * d, paints.cross)
                c.drawLine(x, y + 6 * d, x, y + 24 * d, paints.cross)
            }
        }
    }
}

private class OverlayPaints(private val d: Float) {
    private fun p(color: Long, size: Float = 0f, bold: Boolean = false, style: Paint.Style = Paint.Style.FILL, stroke: Float = 0f) =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color.toInt(); textSize = size * d; this.style = style; strokeWidth = stroke * d
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-medium", if (bold) Typeface.BOLD else Typeface.NORMAL)
        }

    val white = p(0xFFFFFFFF)
    val locDot = p(0xFF2E8BFF)
    val locHalo = p(0x552E8BFF)
    val site = p(0xFFD0D6DE, 10.5f, bold = true).apply { typeface = Typeface.MONOSPACE; isFakeBoldText = true }
    val siteSelText = p(0xFF0B0F14, 10.5f, bold = true).apply { typeface = Typeface.MONOSPACE; isFakeBoldText = true }
    val siteBg = p(0xC0121820)
    val siteSelBg = p(0xFF2DD4BF)
    val siteStroke = p(0x80A0AAB8, style = Paint.Style.STROKE, stroke = 1f)
    val siteSelStroke = p(0xFFFFFFFF, style = Paint.Style.STROKE, stroke = 1.2f)
    val siteDot = p(0xB0A0AAB8)
    val city = p(0xFFC4CAD2, 11.5f)
    val cityBig = p(0xFFE6EAF0, 13f, bold = true)
    val cityDot = p(0xFFB0B8C4)
    val cross = p(0xFFFFFFFF, style = Paint.Style.STROKE, stroke = 1.6f)
    val sweep = p(0x70FFFFFF, style = Paint.Style.STROKE, stroke = 1.2f)
    val crossHalo = p(0x66000000, style = Paint.Style.STROKE, stroke = 4f)
    private val halos = HashMap<Paint, Paint>()
    fun halo(src: Paint) = halos.getOrPut(src) {
        Paint(src).apply { style = Paint.Style.STROKE; strokeWidth = 3f * d; color = 0xD00B0F14.toInt(); strokeJoin = Paint.Join.ROUND }
    }
}
