package dev.squall.gl

import android.opengl.GLES30.*
import android.opengl.GLSurfaceView
import android.util.Log
import dev.squall.data.RadarFrame
import dev.squall.map.BaseMap
import dev.squall.map.Cam
import dev.squall.map.FillKind
import dev.squall.map.LineKind
import dev.squall.map.Merc
import dev.squall.map.TileData
import dev.squall.map.TileId
import dev.squall.map.TileManager
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

data class Layers(
    val counties: Boolean = true,
    /** 0 off, 1 highways and main roads, 2 every street. */
    val roadLevel: Int = 0,
    /** Opacity of roads and route shields, so they can sit quietly under the radar. */
    val roadOpacity: Float = 0.5f,
    val water: Boolean = true,
    val parks: Boolean = false,
    val urban: Boolean = false,
    val airports: Boolean = true,
    val rail: Boolean = false,
    val buildings: Boolean = false,
    /** Pure black land for OLED screens instead of dark slate. */
    val oled: Boolean = true,
    val cities: Boolean = true,
    /** Radar site markers: 0 hidden, 1 selected radar only, 2 all. */
    val siteMode: Int = 2,
    val tdwr: Boolean = true,
    val lightning: Boolean = true,
    val warnings: Boolean = true,
    val rings: Boolean = false,
    /** A faint hatch over the map where none of the app's radars reach. */
    val coverage: Boolean = true,
    val radarOpacity: Float = 1f,
    val lightningMinutes: Int = 15,
    /** Storm cell tracks from the selected radar: past positions and 15-minute forecasts. */
    val stormTracks: Boolean = true,
    /** Hail, mesocyclone and tornado vortex signature markers from the selected radar. */
    val stormMarkers: Boolean = true,
    /** Tornado and severe thunderstorm watches. */
    val watches: Boolean = true,
    /** SPC day 1 convective outlook. */
    val outlook: Boolean = false,
    /** SPC preliminary storm reports for today. */
    val reports: Boolean = true,
)

/** A pre-rendered label bitmap; its top-left sits at (ox, oy) whole pixels from the anchor. */
class Sprite(val bmp: android.graphics.Bitmap, val ox: Int, val oy: Int)

/** A sprite pinned to a world position. */
class PlacedSprite(val wx: Double, val wy: Double, val sprite: Sprite, val alpha: Float = 1f)

/** Everything drawn on top of the map: labels and markers, plus the live sweep line (world coords). */
class MapMarks(val sprites: List<PlacedSprite>, val sweep: FloatArray?)

/** Lightning flashes packed for the GPU: x, y (world), t and show time (seconds since [baseMs]). */
class FlashBuf(val xyt: FloatArray, val count: Int, val baseMs: Long)

/** One warning polygon outline (GL_LINES pairs in world coords) and its colour. */
class AlertShape(val lines: FloatArray, val argb: Int)

/**
 * A shaded area (watch or outlook category) in world coords: triangle fans for every ring as
 * GL_TRIANGLES (filled with the stencil, even-odd, so holes work), a quad covering it, and an
 * optional outline as GL_LINES pairs.
 */
/** An area picked out on the map: its triangles (for the stencil) and its ring edges as line pairs. */
class Highlight(val fans: FloatArray, val lines: FloatArray, val argb: Int)

class AreaShape(val fans: FloatArray, val quad: FloatArray, val fill: Int, val lines: FloatArray, val stroke: Int)

class MapRenderer(private val base: BaseMap, private val tiles: TileManager?) : GLSurfaceView.Renderer {
    @Volatile var cam: Cam = Cam(0.25, 0.4, 4.0, 1, 1, 1f)
    @Volatile var frame: RadarFrame? = null
    /** Split view: the frame drawn right of the divider, [frame] left of it; null for one product. */
    @Volatile var frame2: RadarFrame? = null
    /** The divider's place as a fraction of the screen's width from the left. */
    @Volatile var splitAt = 0.5f
    @Volatile var keepKeys: Set<String> = emptySet()
    @Volatile var layers = Layers()
    @Volatile var flashes: FlashBuf? = null
    /** Show lightning as of this time (a past radar frame), or null for live. */
    @Volatile var flashTimeMs: Long? = null
    @Volatile var alerts: List<AlertShape> = emptyList()
    /** Watches and outlook areas, drawn under the radar, lowest first. */
    @Volatile var areas: List<AreaShape> = emptyList()
    /** Storm tracks: past and forecast lines, over the radar. */
    @Volatile var stormLines: List<AlertShape> = emptyList()
    /** The warning, watch or outlook area being shown in a sheet. */
    @Volatile var highlight: Highlight? = null
    @Volatile var ringCenter: Pair<Double, Double>? = null
    /** Range ring spacing in km: 50 of the user's distance unit. */
    @Volatile var ringStepKm = 50.0
    private var ringStepSrc = 0.0
    /** Radar (lat, lon) and the range its data reaches, in km. */
    @Volatile var rangeCircle: Triple<Double, Double, Double>? = null
    @Volatile var marks: MapMarks? = null
    /**
     * Map rotation in degrees: the compass direction that points up the screen (track-up in the
     * car). Labels stay upright; only their positions turn with the map.
     */
    @Volatile var bearingDeg = 0.0
    /** Rotation angle the shaders apply, in screen space. */
    private var ang = 0f
    /** Measuring: start point (lat, lon); the end is always the screen centre. */
    @Volatile var measureFrom: Pair<Double, Double>? = null
    private var measureVbo = 0

    private var spriteProg = 0
    private val spriteTex = object : LinkedHashMap<Sprite, Int>(256, 0.75f, true) {}
    private var sweepVbo = 0

    private var tileProg = 0; private var unitQuad = 0; private var stencil = false
    private var hatchProg = 0; private lateinit var coverDiscs: Vbo; private var coverRect = 0
    private class GpuTile(val vbo: Int, val fills: Map<FillKind, IntArray>, val lines: Map<LineKind, IntArray>)
    private val gpuTiles = object : LinkedHashMap<TileId, GpuTile>(64, 0.75f, true) {}
    private var gpuTileSrc = HashMap<TileId, TileData>()

    private var mapProg = 0; private var radarProg = 0; private var gridProg = 0; private var pointProg = 0; private var thunderProg = 0
    private var quadVbo = 0
    private var maxLine = 1f

    private class Vbo(val id: Int, val count: Int)
    private lateinit var land: Vbo; private lateinit var lakes: Vbo
    private lateinit var coast: Vbo; private lateinit var countries: Vbo; private lateinit var states: Vbo
    private lateinit var counties: Vbo; private lateinit var roads: Vbo
    private var radarQuad = 0
    private var flashVbo = 0; private var flashCount = 0; private var flashSrc: FlashBuf? = null
    private var alertVbo = 0; private var alertSrc: List<AlertShape>? = null
    private var areaVbo = 0; private var areaSrc: List<AreaShape>? = null
    private class AreaRange(val fan: Int, val fanN: Int, val quad: Int, val fill: Int, val line: Int, val lineN: Int, val stroke: Int)
    private var areaRanges = listOf<AreaRange>()
    private var trackVbo = 0; private var trackSrc: List<AlertShape>? = null
    private var hiVbo = 0; private var hiSrc: Highlight? = null
    private var trackRanges = listOf<Triple<Int, Int, Int>>()
    private var alertRanges = listOf<Triple<Int, Int, Int>>() // first, count, argb
    private var ringVbo = 0; private var ringCount = 0; private var ringSrc: Pair<Double, Double>? = null
    private var rangeVbo = 0; private var rangeCount = 0; private var rangeSrc: Triple<Double, Double, Double>? = null

    private class GpuFrame(val data: Int, val idx: Int, val pal: Int)
    private val gpuFrames = HashMap<String, GpuFrame>()

    private var w = 1; private var h = 1

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        mapProg = program(MAP_VS, SOLID_FS)
        radarProg = program(RADAR_VS, RADAR_FS)
        gridProg = program(GRID_VS, GRID_FS)
        pointProg = program(POINT_VS, POINT_FS)
        thunderProg = program(THUNDER_VS, THUNDER_FS)
        tileProg = program(TILE_VS, TILE_FS)
        spriteProg = program(SPRITE_VS, SPRITE_FS)
        hatchProg = program(MAP_VS, HATCH_FS)
        coverDiscs = vbo(dev.squall.map.Coverage.triangles(base.sites), 2)
        // A rectangle well past every edge of one world copy, for painting what the discs miss.
        coverRect = vbo(floatArrayOf(-1f, -1f, 2f, -1f, -1f, 2f, 2f, -1f, 2f, 2f, -1f, 2f), 2).id
        spriteTex.clear()
        sweepVbo = IntArray(1).also { glGenBuffers(1, it, 0) }[0]
        measureVbo = IntArray(1).also { glGenBuffers(1, it, 0) }[0]
        unitQuad = vbo(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 0f, 1f, 1f, 0f, 1f), 2).id
        val sb = IntArray(1); glGetIntegerv(GL_STENCIL_BITS, sb, 0); stencil = sb[0] > 0
        gpuTiles.clear(); gpuTileSrc.clear()
        quadVbo = vbo(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f), 2).id
        val r = FloatArray(2); glGetFloatv(GL_ALIASED_LINE_WIDTH_RANGE, r, 0); maxLine = max(1f, r[1])
        land = vbo(base.land.verts, 2); lakes = vbo(base.lakes.verts, 2)
        coast = vbo(base.coast.verts, 2); countries = vbo(base.countries.verts, 2); states = vbo(base.states.verts, 2)
        counties = vbo(base.counties.verts, 2); roads = vbo(base.roads.verts, 2)
        val ids = IntArray(7); glGenBuffers(7, ids, 0)
        radarQuad = ids[0]; flashVbo = ids[1]; alertVbo = ids[2]; ringVbo = ids[3]; rangeVbo = ids[4]; areaVbo = ids[5]; trackVbo = ids[6]
        gpuFrames.clear(); flashSrc = null; alertSrc = null; ringSrc = null; rangeSrc = null; areaSrc = null; trackSrc = null
        // Made on first use; a new context has none of the old buffers.
        hiVbo = 0; hiSrc = null
        glEnable(GL_BLEND)
        glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        w = width; h = height
        glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        val c = cam
        ang = (-Math.toRadians(bearingDeg)).toFloat()
        val pal = if (layers.oled) OLED else SLATE
        glClearColor(((pal.water shr 16) and 0xFF) / 255f, ((pal.water shr 8) and 0xFF) / 255f, (pal.water and 0xFF) / 255f, 1f)
        glClearStencil(0)
        glClear(GL_COLOR_BUFFER_BIT or GL_STENCIL_BUFFER_BIT)
        // The world repeats east and west: draw each copy that reaches the screen.
        val cc = cullCam(c)
        val left = kotlin.math.floor(cc.toWorldX(0f)).toInt()
        val right = kotlin.math.floor(cc.toWorldX(cc.width.toFloat())).toInt()
        for (k in left..right) drawWorld(c.copy(cx = c.cx - k))
        measureFrom?.let { drawMeasure(c, it) }
        marks?.let { drawMarks(c, it) }
    }

    /** While rotated, the area to fetch and draw is the square that covers the turned screen. */
    private fun cullCam(c: Cam): Cam {
        if (ang == 0f) return c
        val d = kotlin.math.ceil(kotlin.math.hypot(c.width.toDouble(), c.height.toDouble())).toInt()
        return c.copy(width = d, height = d)
    }

    /** One copy of the map, with [c] shifted so this copy lands in the right place. */
    private fun drawWorld(c: Cam) {
        val ly = layers
        val pal = if (ly.oled) OLED else SLATE
        val d = c.density

        // Base map fills.
        glUseProgram(mapProg)
        setCam(mapProg, c)
        drawArr(land, GL_TRIANGLES, pal.land)
        if (ly.water) drawArr(lakes, GL_TRIANGLES, pal.water)

        // Detailed map from vector tiles, under the radar.
        val slots = tiles?.cover(cullCam(c)).orEmpty()
        val tiled = slots.isNotEmpty()
        if (tiled) {
            for (s in slots) uploadTile(s.data)
            trimTiles()
            drawTileFills(c, slots, ly, pal)
            if (ly.water && c.zoom >= 7.5) {
                drawTileLines(c, slots, LineKind.RIVER, wz(c.zoom, 7.5, 0.8, 13.0, 2.6), argb(0xFF, 0x1E, 0x34, 0x4A))
                if (c.zoom >= 10) drawTileLines(c, slots, LineKind.STREAM, wz(c.zoom, 10.0, 0.6, 14.0, 1.4), argb(0xFF, 0x1A, 0x2D, 0x40))
            }
        }

        // Watches and outlooks, shaded under the radar so echoes stay true to colour.
        drawAreaFills(c)

        // Radar sweep.
        val f2 = frame2
        if (f2 == null) frame?.let { drawRadar(it, c, ly.radarOpacity) }
        else {
            // Split view: each product clipped to its side of the divider. The divider is a screen
            // line, so a scissor box holds whichever way the map is turned.
            val px = (splitAt.coerceIn(0f, 1f) * w).toInt()
            glEnable(GL_SCISSOR_TEST)
            frame?.let { glScissor(0, 0, px, h); drawRadar(it, c, ly.radarOpacity) }
            glScissor(px, 0, w - px, h); drawRadar(f2, c, ly.radarOpacity)
            glDisable(GL_SCISSOR_TEST)
        }
        trimFrames()
        if (ly.coverage) drawCoverage(c)

        // Boundaries, over the radar like a chart overlay.
        glUseProgram(mapProg)
        setCam(mapProg, c)
        if (ly.counties && c.zoom >= 5.6) {
            val a = ((c.zoom - 5.6) / 0.8).coerceIn(0.0, 1.0)
            line(1f * d * 0.6f)
            drawArr(counties, GL_LINES, argb((0x70 * a).toInt(), 0x5A, 0x66, 0x75))
        }
        if (tiled) {
            drawTileRoads(c, slots, ly)
            glUseProgram(mapProg); setCam(mapProg, c)
        } else if (ly.roadLevel > 0 && c.zoom >= 5.0) {
            // Offline fallback: bundled major highways.
            val a = ((c.zoom - 5.0) / 0.8).coerceIn(0.0, 1.0)
            line(1.2f * d * 0.7f)
            drawArr(roads, GL_LINES, argb((0x90 * a * ly.roadOpacity).toInt(), 0x8C, 0x7A, 0x5E))
        }
        // The bundled coastline is coarse; once tiles draw real shorelines, fade it out.
        val coastA = if (tiled && ly.water) (1.0 - (c.zoom - 7.0) / 1.5).coerceIn(0.0, 1.0) else 1.0
        line(1.1f * d * 0.7f); drawArr(coast, GL_LINES, argb((0xFF * coastA).toInt(), 0x5A, 0x66, 0x75))
        line(1.4f * d * 0.7f); drawArr(states, GL_LINES, 0xFF8D97A6.toInt())
        line(1.8f * d * 0.7f); drawArr(countries, GL_LINES, 0xFFB0B8C4.toInt())

        if (ly.rings) drawRings(c)
        drawRange(c)
        drawAreaLines(c)
        if (ly.warnings) drawAlerts(c)
        drawStormLines(c)
        drawHighlight(c)
        if (ly.lightning) drawFlashes(c, ly.lightningMinutes)
    }

    /** A line from the start to the screen centre and a circle of that radius around the start. */
    private fun drawMeasure(c: Cam, from: Pair<Double, Double>) {
        val (la, lo) = from
        val endLat = c.lat; val endLon = c.lon
        val rKm = dev.squall.map.Earth.distanceKm(la, lo, endLat, endLon)
        val pts = FloatArray(4 + 181 * 4)
        // Use the copy of the start point nearest the centre.
        val shift = kotlin.math.floor(c.cx - Merc.x(lo) + 0.5).toFloat()
        pts[0] = Merc.x(lo).toFloat() + shift; pts[1] = Merc.y(la).toFloat(); pts[2] = c.cx.toFloat(); pts[3] = c.cy.toFloat()
        var k = 4
        val p1 = Math.toRadians(la); val dr = rKm / dev.squall.map.Earth.R
        var px = 0f; var py = 0f
        for (i in 0..180) {
            val br = Math.toRadians(i * 2.0)
            val p2 = Math.asin(Math.sin(p1) * Math.cos(dr) + Math.cos(p1) * Math.sin(dr) * Math.cos(br))
            val l2 = Math.toRadians(lo) + Math.atan2(Math.sin(br) * Math.sin(dr) * Math.cos(p1), Math.cos(dr) - Math.sin(p1) * Math.sin(p2))
            val x = Merc.x(Math.toDegrees(l2)).toFloat() + shift; val y = Merc.y(Math.toDegrees(p2)).toFloat()
            if (i > 0) { pts[k++] = px; pts[k++] = py; pts[k++] = x; pts[k++] = y }
            px = x; py = y
        }
        glUseProgram(mapProg); setCam(mapProg, c)
        glBindBuffer(GL_ARRAY_BUFFER, measureVbo)
        glBufferData(GL_ARRAY_BUFFER, k * 4, fb(pts, k), GL_DYNAMIC_DRAW)
        line(3.5f * c.density); drawArr(Vbo(measureVbo, k / 2), GL_LINES, 0x99000000.toInt())
        line(1.8f * c.density); drawArr(Vbo(measureVbo, k / 2), GL_LINES, 0xFFFFD54A.toInt())
    }

    // ---- Labels and markers ----

    /**
     * Labels are laid out by the UI as bitmaps pinned to world positions and drawn here, in the
     * same frame as the map, so they never slide against it while panning. Anchors snap to whole
     * pixels to keep text crisp.
     */
    private fun drawMarks(c: Cam, m: MapMarks) {
        m.sweep?.let { s ->
            glUseProgram(mapProg); setCam(mapProg, c)
            glBindBuffer(GL_ARRAY_BUFFER, sweepVbo)
            glBufferData(GL_ARRAY_BUFFER, 16, fb(s), GL_DYNAMIC_DRAW)
            line(1.2f * c.density)
            drawArr(Vbo(sweepVbo, 2), GL_LINES, 0x70FFFFFF)
        }
        if (m.sprites.isEmpty()) return
        glUseProgram(spriteProg)
        val p = spriteProg
        glUniform1f(glGetUniformLocation(p, "u_scale"), c.scale.toFloat())
        glUniform2f(glGetUniformLocation(p, "u_half"), w / 2f, h / 2f)
        glUniform1f(glGetUniformLocation(p, "u_ang"), ang)
        glUniform1i(glGetUniformLocation(p, "u_tex"), 0)
        val locAnchor = glGetUniformLocation(p, "u_anchor")
        val locOff = glGetUniformLocation(p, "u_off")
        val locSize = glGetUniformLocation(p, "u_size")
        val locAlpha = glGetUniformLocation(p, "u_alpha")
        glActiveTexture(GL_TEXTURE0)
        glBindBuffer(GL_ARRAY_BUFFER, unitQuad)
        glEnableVertexAttribArray(0)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 8, 0)
        glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA) // bitmaps are premultiplied
        for (ps in m.sprites) {
            val s = ps.sprite
            val tex = spriteTex[s] ?: uploadSprite(s)
            glBindTexture(GL_TEXTURE_2D, tex)
            val dx = (ps.wx - c.cx).let { it - kotlin.math.floor(it + 0.5) }
            glUniform2f(locAnchor, dx.toFloat(), (ps.wy - c.cy).toFloat())
            glUniform2f(locOff, s.ox.toFloat(), s.oy.toFloat())
            glUniform2f(locSize, s.bmp.width.toFloat(), s.bmp.height.toFloat())
            glUniform1f(locAlpha, ps.alpha)
            glDrawArrays(GL_TRIANGLES, 0, 6)
        }
        glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA)
        while (spriteTex.size > 500) {
            val e = spriteTex.entries.first()
            glDeleteTextures(1, intArrayOf(e.value), 0)
            spriteTex.remove(e.key)
        }
    }

    private fun uploadSprite(s: Sprite): Int {
        val t = IntArray(1); glGenTextures(1, t, 0)
        glBindTexture(GL_TEXTURE_2D, t[0])
        nearest()
        android.opengl.GLUtils.texImage2D(GL_TEXTURE_2D, 0, s.bmp, 0)
        spriteTex[s] = t[0]
        return t[0]
    }

    // ---- Vector tiles ----

    private fun uploadTile(t: TileData) {
        if (gpuTileSrc[t.id] === t && gpuTiles.containsKey(t.id)) { gpuTiles[t.id]; return }
        gpuTiles.remove(t.id)?.let { glDeleteBuffers(1, intArrayOf(it.vbo), 0) }
        val total = t.fills.values.sumOf { it.size } + t.lines.values.sumOf { it.size }
        val all = FloatArray(max(2, total))
        var o = 0
        val fr = HashMap<FillKind, IntArray>(); val lr = HashMap<LineKind, IntArray>()
        for ((k, v) in t.fills) { System.arraycopy(v, 0, all, o, v.size); fr[k] = intArrayOf(o / 2, v.size / 2); o += v.size }
        for ((k, v) in t.lines) { System.arraycopy(v, 0, all, o, v.size); lr[k] = intArrayOf(o / 2, v.size / 2); o += v.size }
        val id = IntArray(1); glGenBuffers(1, id, 0)
        glBindBuffer(GL_ARRAY_BUFFER, id[0])
        glBufferData(GL_ARRAY_BUFFER, all.size * 4, fb(all), GL_STATIC_DRAW)
        gpuTiles[t.id] = GpuTile(id[0], fr, lr)
        gpuTileSrc[t.id] = t
    }

    private fun trimTiles() {
        while (gpuTiles.size > 96) {
            val e = gpuTiles.entries.first()
            glDeleteBuffers(1, intArrayOf(e.value.vbo), 0)
            gpuTiles.remove(e.key); gpuTileSrc.remove(e.key)
        }
    }

    /** Positions a tile's [0,1] coordinates; when an ancestor stands in for [slot], scissors to the slot. */
    private fun bindTile(c: Cam, slot: TileManager.Slot): GpuTile? {
        val g = gpuTiles[slot.data.id] ?: return null
        val t = slot.data.id
        glUniform2f(glGetUniformLocation(tileProg, "u_off"), (t.wx - c.cx).toFloat(), (t.wy - c.cy).toFloat())
        glUniform1f(glGetUniformLocation(tileProg, "u_size"), t.size.toFloat())
        // A scissor box can't turn with the map; while rotated, let a stand-in tile draw whole.
        if (t != slot.id && ang == 0f) {
            glEnable(GL_SCISSOR_TEST)
            val x0 = c.toScreenXRaw(slot.id.wx); val x1 = c.toScreenXRaw(slot.id.wx + slot.id.size)
            val y0 = c.toScreenY(slot.id.wy); val y1 = c.toScreenY(slot.id.wy + slot.id.size)
            val sx = floor(x0).toInt(); val sy = floor(h - y1).toInt()
            glScissor(sx, sy, ceil(x1).toInt() - sx, ceil(h - y0).toInt() - sy)
        } else glDisable(GL_SCISSOR_TEST)
        glBindBuffer(GL_ARRAY_BUFFER, g.vbo)
        glEnableVertexAttribArray(0)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 8, 0)
        return g
    }

    private fun useTileProg(c: Cam) {
        glUseProgram(tileProg)
        glUniform1f(glGetUniformLocation(tileProg, "u_pad"), 0f)
        glUniform1f(glGetUniformLocation(tileProg, "u_clip"), 0f)
        glUniform1f(glGetUniformLocation(tileProg, "u_scale"), c.scale.toFloat())
        glUniform2f(glGetUniformLocation(tileProg, "u_half"), w / 2f, h / 2f)
        glUniform1f(glGetUniformLocation(tileProg, "u_ang"), ang)
    }

    /**
     * Polygons arrive untriangulated, so each is filled with the stencil trick: a triangle fan
     * per ring counts winding in the stencil (handling concave shapes and holes), then one quad
     * over the tile paints wherever the count is non-zero and clears it again.
     */
    private fun drawTileFills(c: Cam, slots: List<TileManager.Slot>, ly: Layers, pal: Palette) {
        if (!stencil) return
        val kinds = buildList {
            if (ly.urban) add(FillKind.URBAN to pal.urban)
            if (ly.parks) { add(FillKind.WOOD to pal.wood); add(FillKind.PARK to pal.park) }
            if (ly.airports) add(FillKind.AIRPORT to pal.airport)
            if (ly.water) add(FillKind.WATER to pal.water)
            if (ly.buildings && c.zoom >= 12.4) {
                val b = pal.building
                add(FillKind.BUILDING to argb((0xFF * ((c.zoom - 12.4) / 0.6).coerceIn(0.0, 1.0)).toInt(), (b shr 16) and 0xFF, (b shr 8) and 0xFF, b and 0xFF))
            }
        }
        if (kinds.isEmpty()) return
        useTileProg(c)
        glEnable(GL_STENCIL_TEST)
        for ((kind, col) in kinds) {
            for (s in slots) {
                val g = bindTile(c, s) ?: continue
                val r = g.fills[kind] ?: continue
                glColorMask(false, false, false, false)
                glStencilFunc(GL_ALWAYS, 0, 0xFF)
                // Non-zero winding: overlapping pieces of one area add up instead of cancelling
                // (OpenMapTiles splits large forests and parks into overlapping squares), while
                // holes, wound the other way, still subtract.
                glStencilOpSeparate(GL_FRONT, GL_KEEP, GL_KEEP, GL_INCR_WRAP)
                glStencilOpSeparate(GL_BACK, GL_KEEP, GL_KEEP, GL_DECR_WRAP)
                glDrawArrays(GL_TRIANGLES, r[0], r[1])
                glColorMask(true, true, true, true)
                glStencilFunc(GL_NOTEQUAL, 0, 0xFF)
                glStencilOp(GL_ZERO, GL_ZERO, GL_ZERO)
                glUniform1f(glGetUniformLocation(tileProg, "u_clip"), 0f)
                color(tileProg, col)
                // Grow the cover quad ~2 px past the tile edge: neighbouring tiles then overlap
                // (both carry the same buffered polygons there) instead of leaving hairline gaps.
                glUniform1f(glGetUniformLocation(tileProg, "u_pad"), (2.0 * c.density / (s.data.id.size * c.scale)).toFloat())
                glBindBuffer(GL_ARRAY_BUFFER, unitQuad)
                glVertexAttribPointer(0, 2, GL_FLOAT, false, 8, 0)
                glDrawArrays(GL_TRIANGLES, 0, 6)
                glUniform1f(glGetUniformLocation(tileProg, "u_pad"), 0f)
            }
        }
        glDisable(GL_STENCIL_TEST)
        glDisable(GL_SCISSOR_TEST)
    }

    private fun drawTileLines(c: Cam, slots: List<TileManager.Slot>, kind: LineKind, dp: Float, col: Int) {
        if ((col ushr 24) == 0) return
        useTileProg(c)
        line(dp * c.density)
        color(tileProg, col)
        // Lines repeat in each tile's buffer zone; clip to the tile so they don't draw twice.
        glUniform1f(glGetUniformLocation(tileProg, "u_clip"), 1f)
        for (s in slots) {
            val g = bindTile(c, s) ?: continue
            val r = g.lines[kind] ?: continue
            glDrawArrays(GL_LINES, r[0], r[1])
        }
        glDisable(GL_SCISSOR_TEST)
    }

    /** Roads, rail and runways over the radar, thin and translucent so echoes stay readable. */
    private fun drawTileRoads(c: Cam, slots: List<TileManager.Slot>, ly: Layers) {
        val z = c.zoom
        fun fade(z0: Double) = ((z - z0) / 0.7).coerceIn(0.0, 1.0)
        fun col(a: Double, rgb: Int) = argb((a * 0xFF).toInt().coerceIn(0, 255), (rgb shr 16) and 0xFF, (rgb shr 8) and 0xFF, rgb and 0xFF)
        fun rcol(a: Double, rgb: Int) = col(a * ly.roadOpacity, rgb)
        if (ly.airports && z >= 9) {
            drawTileLines(c, slots, LineKind.TAXIWAY, wz(z, 11.0, 0.6, 14.0, 1.6), col(0.6 * fade(11.0), 0x5C6672))
            drawTileLines(c, slots, LineKind.RUNWAY, wz(z, 9.0, 1.2, 14.0, 5.0), col(0.85 * fade(9.0), 0x8A94A2))
        }
        if (ly.rail && z >= 8) drawTileLines(c, slots, LineKind.RAIL, wz(z, 8.0, 0.6, 14.0, 1.4), col(0.7 * fade(8.0), 0x6E6478))
        if (ly.roadLevel == 0) return
        if (ly.roadLevel >= 2) {
            if (z >= 12.3) drawTileLines(c, slots, LineKind.PATH, 0.7f, rcol(0.45 * fade(12.3), 0x4A525C))
            if (z >= 10.8) drawTileLines(c, slots, LineKind.MINOR, wz(z, 10.8, 0.6, 14.0, 1.8), rcol(0.6 * fade(10.8), 0x59616B))
            if (z >= 9.5) drawTileLines(c, slots, LineKind.TERTIARY, wz(z, 9.5, 0.7, 14.0, 2.2), rcol(0.7 * fade(9.5), 0x6A717A))
        }
        if (z >= 11.0) drawTileLines(c, slots, LineKind.RAMP, wz(z, 11.0, 0.6, 14.0, 1.3), rcol(0.4 * fade(11.0), 0x6A6F76))
        if (z >= 8.0) drawTileLines(c, slots, LineKind.SECONDARY, wz(z, 8.0, 0.7, 14.0, 2.6), rcol(0.75 * fade(8.0), 0x7A7F86))
        if (z >= 6.5) drawTileLines(c, slots, LineKind.PRIMARY, wz(z, 6.5, 0.7, 14.0, 3.0), rcol(0.8 * fade(6.5), 0x7A766E))
        drawTileLines(c, slots, LineKind.TRUNK, wz(z, 5.0, 0.8, 14.0, 3.4), rcol(0.85 * fade(4.6), 0x80735F))
        drawTileLines(c, slots, LineKind.MOTORWAY, wz(z, 4.0, 0.9, 14.0, 4.0), rcol(0.9 * fade(3.8), 0x8C7A5E))
    }

    /** Line width in dp, interpolated linearly in zoom between (z0, w0) and (z1, w1). */
    private fun wz(z: Double, z0: Double, w0: Double, z1: Double, w1: Double) =
        (w0 + (w1 - w0) * ((z - z0) / (z1 - z0)).coerceIn(0.0, 1.0)).toFloat()

    private fun line(px: Float) = glLineWidth(min(maxLine, max(1f, px)))

    private fun argb(a: Int, r: Int, g: Int, b: Int) = (a shl 24) or (r shl 16) or (g shl 8) or b

    private fun setCam(p: Int, c: Cam) {
        glUniform2f(glGetUniformLocation(p, "u_center"), c.cx.toFloat(), c.cy.toFloat())
        glUniform1f(glGetUniformLocation(p, "u_scale"), c.scale.toFloat())
        glUniform2f(glGetUniformLocation(p, "u_half"), w / 2f, h / 2f)
        glUniform1f(glGetUniformLocation(p, "u_ang"), ang)
    }

    private fun color(p: Int, argb: Int) {
        glUniform4f(glGetUniformLocation(p, "u_color"),
            ((argb shr 16) and 0xFF) / 255f, ((argb shr 8) and 0xFF) / 255f, (argb and 0xFF) / 255f, ((argb ushr 24) and 0xFF) / 255f)
    }

    private fun drawArr(v: Vbo, mode: Int, argb: Int) {
        if (v.count == 0 || (argb ushr 24) == 0) return
        color(mapProg, argb)
        glBindBuffer(GL_ARRAY_BUFFER, v.id)
        glEnableVertexAttribArray(0)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 8, 0)
        glDrawArrays(mode, 0, v.count)
    }

    // ---- Radar ----

    private fun upload(f: RadarFrame): GpuFrame {
        gpuFrames[f.key]?.let { return it }
        val t = IntArray(3); glGenTextures(3, t, 0)
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1)
        glBindTexture(GL_TEXTURE_2D, t[0])
        nearest()
        glTexImage2D(GL_TEXTURE_2D, 0, GL_R8UI, f.nBins, f.nRadials, 0, GL_RED_INTEGER, GL_UNSIGNED_BYTE, ByteBuffer.wrap(f.data))
        glBindTexture(GL_TEXTURE_2D, t[1])
        nearest()
        val ib = ByteBuffer.allocateDirect(3600 * 2).order(ByteOrder.nativeOrder())
        ib.asShortBuffer().put(f.azIndex)
        glTexImage2D(GL_TEXTURE_2D, 0, GL_R16UI, 3600, 1, 0, GL_RED_INTEGER, GL_UNSIGNED_SHORT, ib)
        glBindTexture(GL_TEXTURE_2D, t[2])
        nearest()
        val pb = ByteBuffer.allocateDirect(256 * 4)
        for (c in f.palette) { pb.put((c shr 16).toByte()); pb.put((c shr 8).toByte()); pb.put(c.toByte()); pb.put((c ushr 24).toByte()) }
        pb.flip()
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, 256, 1, 0, GL_RGBA, GL_UNSIGNED_BYTE, pb)
        return GpuFrame(t[0], t[1], t[2]).also { gpuFrames[f.key] = it }
    }

    private fun nearest() {
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
    }

    private fun trimFrames() {
        if (gpuFrames.size <= 2) return
        val keep = keepKeys
        val cur = frame?.key; val cur2 = frame2?.key
        val it = gpuFrames.entries.iterator()
        while (it.hasNext()) {
            val (k, g) = it.next()
            if (k != cur && k != cur2 && k !in keep) {
                glDeleteTextures(3, intArrayOf(g.data, g.idx, g.pal), 0)
                it.remove()
            }
        }
    }

    private val gridBounds = HashMap<String, DoubleArray>()

    private fun drawRadar(f: RadarFrame, c: Cam, opacity: Float) {
        if (f.grid != null) return drawGrid(f, f.grid, c, opacity)
        val g = upload(f)
        val sx = Merc.x(f.lon); val sy = Merc.y(f.lat)
        val rk = f.maxRangeKm * 1.03
        val dLat = rk / 111.2
        val dLon = rk / (111.2 * cos(Math.toRadians(min(85.0, Math.abs(f.lat) + dLat))))
        val x0 = Merc.x(f.lon - dLon) - sx; val x1 = Merc.x(f.lon + dLon) - sx
        val y0 = Merc.y(f.lat + dLat) - sy; val y1 = Merc.y(f.lat - dLat) - sy
        val q = floatArrayOf(
            x0.toFloat(), y0.toFloat(), x1.toFloat(), y0.toFloat(), x1.toFloat(), y1.toFloat(),
            x0.toFloat(), y0.toFloat(), x1.toFloat(), y1.toFloat(), x0.toFloat(), y1.toFloat(),
        )
        glUseProgram(radarProg)
        val p = radarProg
        glUniform2f(glGetUniformLocation(p, "u_siteRel"), (sx - c.cx).toFloat(), (sy - c.cy).toFloat())
        glUniform1f(glGetUniformLocation(p, "u_scale"), c.scale.toFloat())
        glUniform2f(glGetUniformLocation(p, "u_half"), w / 2f, h / 2f)
        glUniform1f(glGetUniformLocation(p, "u_ang"), ang)
        glUniform1f(glGetUniformLocation(p, "u_siteY"), sy.toFloat())
        glUniform1f(glGetUniformLocation(p, "u_lat0"), Math.toRadians(f.lat).toFloat())
        glUniform1f(glGetUniformLocation(p, "u_firstKm"), f.firstKm)
        glUniform1f(glGetUniformLocation(p, "u_binKm"), f.binKm)
        glUniform1f(glGetUniformLocation(p, "u_cosElev"), cos(Math.toRadians(f.elevation.toDouble())).toFloat())
        glUniform1i(glGetUniformLocation(p, "u_nbins"), f.nBins)
        glUniform1f(glGetUniformLocation(p, "u_opacity"), opacity)
        glActiveTexture(GL_TEXTURE0); glBindTexture(GL_TEXTURE_2D, g.data)
        glUniform1i(glGetUniformLocation(p, "u_data"), 0)
        glActiveTexture(GL_TEXTURE1); glBindTexture(GL_TEXTURE_2D, g.idx)
        glUniform1i(glGetUniformLocation(p, "u_idx"), 1)
        glActiveTexture(GL_TEXTURE2); glBindTexture(GL_TEXTURE_2D, g.pal)
        glUniform1i(glGetUniformLocation(p, "u_pal"), 2)
        glActiveTexture(GL_TEXTURE0)
        glBindBuffer(GL_ARRAY_BUFFER, radarQuad)
        glBufferData(GL_ARRAY_BUFFER, q.size * 4, fb(q), GL_DYNAMIC_DRAW)
        glEnableVertexAttribArray(0)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 8, 0)
        glDrawArrays(GL_TRIANGLES, 0, 6)
    }

    /** A grid (a multi-radar composite): one quad over its bounds, each pixel projected and looked up. */
    private fun drawGrid(f: RadarFrame, geo: dev.squall.data.GridGeo, c: Cam, opacity: Float) {
        val g = upload(f)
        // A box around the grid's cells, in world units relative to its north-west corner.
        val b = gridBounds.getOrPut(f.key) { geo.bounds(f.nBins, f.nRadials) }
        if (gridBounds.size > 64) gridBounds.keys.retainAll(setOf(f.key))
        val west = b[1]; val east = b[3]; val north = b[2]; val south = b[0]
        val ox = Merc.x(west); val oy = Merc.y(north)
        val x1 = (Merc.x(east) - ox).toFloat(); val y1 = (Merc.y(south) - oy).toFloat()
        val q = floatArrayOf(0f, 0f, x1, 0f, x1, y1, 0f, 0f, x1, y1, 0f, y1)
        glUseProgram(gridProg)
        val p = gridProg
        glUniform2f(glGetUniformLocation(p, "u_originRel"), (ox - c.cx).toFloat(), (oy - c.cy).toFloat())
        glUniform1f(glGetUniformLocation(p, "u_scale"), c.scale.toFloat())
        glUniform2f(glGetUniformLocation(p, "u_half"), w / 2f, h / 2f)
        glUniform1f(glGetUniformLocation(p, "u_ang"), ang)
        glUniform2f(glGetUniformLocation(p, "u_origin"), ox.toFloat(), oy.toFloat())
        glUniform1f(glGetUniformLocation(p, "u_west"), west.toFloat())
        glUniform4f(glGetUniformLocation(p, "u_cell"), geo.x0.toFloat(), geo.y0.toFloat(), geo.dx.toFloat(), geo.dy.toFloat())
        val pr = geo.proj
        glUniform1i(glGetUniformLocation(p, "u_proj"), if (pr is dev.squall.data.Laea) 1 else 0)
        if (pr is dev.squall.data.Laea) {
            glUniform4f(glGetUniformLocation(p, "u_laea"), pr.lon0.toFloat(), pr.sinB1.toFloat(), pr.cosB1.toFloat(), pr.d.toFloat())
            glUniform2f(glGetUniformLocation(p, "u_laea2"), pr.rq.toFloat(), pr.qp.toFloat())
        }
        glUniform2i(glGetUniformLocation(p, "u_size"), f.nBins, f.nRadials)
        glUniform1f(glGetUniformLocation(p, "u_opacity"), opacity)
        glActiveTexture(GL_TEXTURE0); glBindTexture(GL_TEXTURE_2D, g.data)
        glUniform1i(glGetUniformLocation(p, "u_data"), 0)
        glActiveTexture(GL_TEXTURE2); glBindTexture(GL_TEXTURE_2D, g.pal)
        glUniform1i(glGetUniformLocation(p, "u_pal"), 2)
        glActiveTexture(GL_TEXTURE0)
        glBindBuffer(GL_ARRAY_BUFFER, radarQuad)
        glBufferData(GL_ARRAY_BUFFER, q.size * 4, fb(q), GL_DYNAMIC_DRAW)
        glEnableVertexAttribArray(0)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 8, 0)
        glDrawArrays(GL_TRIANGLES, 0, 6)
    }

    // ---- Overlays ----

    private fun drawRings(c: Cam) {
        val center = ringCenter ?: return
        if (center != ringSrc || ringStepKm != ringStepSrc) {
            ringSrc = center; ringStepSrc = ringStepKm
            val (lat, lon) = center
            val pts = ArrayList<Float>()
            for (rk in (1..6).map { it * ringStepKm }) {
                var px = 0.0; var py = 0.0
                for (i in 0..180) {
                    val a = Math.toRadians(i * 2.0)
                    val la = lat + rk / 111.2 * cos(a)
                    val lo = lon + rk / (111.2 * cos(Math.toRadians(la))) * kotlin.math.sin(a)
                    val x = Merc.x(lo); val y = Merc.y(la)
                    if (i > 0) { pts += px.toFloat(); pts += py.toFloat(); pts += x.toFloat(); pts += y.toFloat() }
                    px = x; py = y
                }
            }
            val arr = pts.toFloatArray()
            glBindBuffer(GL_ARRAY_BUFFER, ringVbo)
            glBufferData(GL_ARRAY_BUFFER, arr.size * 4, fb(arr), GL_STATIC_DRAW)
            ringCount = arr.size / 2
        }
        glUseProgram(mapProg); setCam(mapProg, c)
        line(c.density * 0.8f)
        drawArr(Vbo(ringVbo, ringCount), GL_LINES, 0x66A0B4C8)
    }

    /**
     * Hatches what no radar reaches: the discs mark the stencil, then a rectangle over the whole
     * world copy is drawn only where they didn't, through a shader that keeps thin diagonal lines.
     */
    private fun drawCoverage(c: Cam) {
        if (!stencil || coverDiscs.count == 0) return
        glUseProgram(mapProg); setCam(mapProg, c)
        glEnable(GL_STENCIL_TEST)
        glColorMask(false, false, false, false)
        glStencilFunc(GL_ALWAYS, 1, 0xFF)
        glStencilOp(GL_KEEP, GL_KEEP, GL_REPLACE)
        glBindBuffer(GL_ARRAY_BUFFER, coverDiscs.id)
        glEnableVertexAttribArray(0)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 8, 0)
        glDrawArrays(GL_TRIANGLES, 0, coverDiscs.count)
        glColorMask(true, true, true, true)
        glStencilFunc(GL_EQUAL, 0, 0xFF)
        glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP)
        glUseProgram(hatchProg); setCam(hatchProg, c)
        glUniform1f(glGetUniformLocation(hatchProg, "u_step"), 9f * c.density)
        glUniform1f(glGetUniformLocation(hatchProg, "u_width"), 0.9f * c.density)
        color(hatchProg, 0x24B0B8C4)
        glBindBuffer(GL_ARRAY_BUFFER, coverRect)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 8, 0)
        glDrawArrays(GL_TRIANGLES, 0, 6)
        glClear(GL_STENCIL_BUFFER_BIT)
        glDisable(GL_STENCIL_TEST)
    }

    /** Great-circle circle at the radar's data range. */
    private fun drawRange(c: Cam) {
        val rc = rangeCircle ?: return
        if (rc != rangeSrc) {
            rangeSrc = rc
            val (lat, lon, km) = rc
            val d = km / 6371.0
            val p1 = Math.toRadians(lat); val l1 = Math.toRadians(lon)
            val pts = ArrayList<Float>()
            var px = 0.0; var py = 0.0
            for (i in 0..240) {
                val b = Math.toRadians(i * 1.5)
                val p2 = Math.asin(kotlin.math.sin(p1) * cos(d) + cos(p1) * kotlin.math.sin(d) * cos(b))
                val l2 = l1 + Math.atan2(kotlin.math.sin(b) * kotlin.math.sin(d) * cos(p1), cos(d) - kotlin.math.sin(p1) * kotlin.math.sin(p2))
                val x = Merc.x(Math.toDegrees(l2)); val y = Merc.y(Math.toDegrees(p2))
                if (i > 0) { pts += px.toFloat(); pts += py.toFloat(); pts += x.toFloat(); pts += y.toFloat() }
                px = x; py = y
            }
            val arr = pts.toFloatArray()
            glBindBuffer(GL_ARRAY_BUFFER, rangeVbo)
            glBufferData(GL_ARRAY_BUFFER, arr.size * 4, fb(arr), GL_STATIC_DRAW)
            rangeCount = arr.size / 2
        }
        glUseProgram(mapProg); setCam(mapProg, c)
        // Dark casing under a light line so it reads over both map and echo.
        line(c.density * 1.3f)
        drawArr(Vbo(rangeVbo, rangeCount), GL_LINES, 0x70000000)
        line(c.density * 0.65f)
        drawArr(Vbo(rangeVbo, rangeCount), GL_LINES, 0xC8E6EDF5.toInt())
    }

    private fun drawAlerts(c: Cam) {
        val src = alerts
        if (src !== alertSrc) {
            alertSrc = src
            val total = src.sumOf { it.lines.size }
            val all = FloatArray(total)
            var o = 0
            val ranges = ArrayList<Triple<Int, Int, Int>>()
            for (a in src) {
                System.arraycopy(a.lines, 0, all, o, a.lines.size)
                ranges += Triple(o / 2, a.lines.size / 2, a.argb)
                o += a.lines.size
            }
            glBindBuffer(GL_ARRAY_BUFFER, alertVbo)
            glBufferData(GL_ARRAY_BUFFER, max(4, all.size * 4), if (all.isEmpty()) null else fb(all), GL_DYNAMIC_DRAW)
            alertRanges = ranges
        }
        if (alertRanges.isEmpty()) return
        glUseProgram(mapProg); setCam(mapProg, c)
        glBindBuffer(GL_ARRAY_BUFFER, alertVbo)
        glEnableVertexAttribArray(0)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 8, 0)
        // Dark casing first, then the colour, so outlines read over any echo.
        line(c.density * 3.2f)
        color(mapProg, 0xC0000000.toInt())
        for ((f, n, _) in alertRanges) glDrawArrays(GL_LINES, f, n)
        line(c.density * 1.8f)
        for ((f, n, col) in alertRanges) { color(mapProg, col); glDrawArrays(GL_LINES, f, n) }
    }

    private fun uploadAreas() {
        val src = areas
        if (src === areaSrc) return
        areaSrc = src
        val total = src.sumOf { it.fans.size + it.quad.size + it.lines.size }
        val all = FloatArray(total)
        var o = 0
        val ranges = ArrayList<AreaRange>()
        for (a in src) {
            val f = o / 2; System.arraycopy(a.fans, 0, all, o, a.fans.size); o += a.fans.size
            val q = o / 2; System.arraycopy(a.quad, 0, all, o, a.quad.size); o += a.quad.size
            val l = o / 2; System.arraycopy(a.lines, 0, all, o, a.lines.size); o += a.lines.size
            ranges += AreaRange(f, a.fans.size / 2, q, a.fill, l, a.lines.size / 2, a.stroke)
        }
        glBindBuffer(GL_ARRAY_BUFFER, areaVbo)
        glBufferData(GL_ARRAY_BUFFER, max(4, all.size * 4), if (all.isEmpty()) null else fb(all), GL_DYNAMIC_DRAW)
        areaRanges = ranges
    }

    /** Fills each area with the stencil trick (even-odd, so holes cut out), one area at a time. */
    private fun drawAreaFills(c: Cam) {
        uploadAreas()
        if (!stencil || areaRanges.isEmpty()) return
        glUseProgram(mapProg); setCam(mapProg, c)
        glBindBuffer(GL_ARRAY_BUFFER, areaVbo)
        glEnableVertexAttribArray(0)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 8, 0)
        glEnable(GL_STENCIL_TEST)
        for (r in areaRanges) {
            if (r.fanN == 0 || (r.fill ushr 24) == 0) continue
            glColorMask(false, false, false, false)
            glStencilFunc(GL_ALWAYS, 0, 0xFF)
            glStencilOp(GL_KEEP, GL_KEEP, GL_INVERT)
            glDrawArrays(GL_TRIANGLES, r.fan, r.fanN)
            glColorMask(true, true, true, true)
            glStencilFunc(GL_NOTEQUAL, 0, 0xFF)
            glStencilOp(GL_ZERO, GL_ZERO, GL_ZERO)
            color(mapProg, r.fill)
            glDrawArrays(GL_TRIANGLES, r.quad, 6)
        }
        glDisable(GL_STENCIL_TEST)
    }

    private fun drawAreaLines(c: Cam) {
        if (areaRanges.none { it.lineN > 0 }) return
        glUseProgram(mapProg); setCam(mapProg, c)
        glBindBuffer(GL_ARRAY_BUFFER, areaVbo)
        glEnableVertexAttribArray(0)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 8, 0)
        line(c.density * 1.2f)
        for (r in areaRanges) if (r.lineN > 0) { color(mapProg, r.stroke); glDrawArrays(GL_LINES, r.line, r.lineN) }
    }

    /** Storm tracks: thin lines with a dark casing, so they read over any echo. */
    /**
     * A bold outline drawn only outside the area (the stencil masks the inside), so a watch made of
     * many counties gets one clean edge without its inner county borders.
     */
    private fun drawHighlight(c: Cam) {
        val h = highlight
        if (h == null || !stencil || h.fans.isEmpty()) return
        if (hiVbo == 0) hiVbo = IntArray(1).also { glGenBuffers(1, it, 0) }[0]
        glBindBuffer(GL_ARRAY_BUFFER, hiVbo)
        if (h !== hiSrc) {
            hiSrc = h
            glBufferData(GL_ARRAY_BUFFER, (h.fans.size + h.lines.size) * 4, fb(h.fans + h.lines), GL_DYNAMIC_DRAW)
        }
        val fanN = h.fans.size / 2; val lineN = h.lines.size / 2
        glUseProgram(mapProg); setCam(mapProg, c)
        glEnableVertexAttribArray(0)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 8, 0)
        glEnable(GL_STENCIL_TEST)
        glColorMask(false, false, false, false)
        glStencilFunc(GL_ALWAYS, 0, 0xFF)
        glStencilOp(GL_KEEP, GL_KEEP, GL_INVERT)
        glDrawArrays(GL_TRIANGLES, 0, fanN)
        glColorMask(true, true, true, true)
        glStencilFunc(GL_EQUAL, 0, 0xFF)
        glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP)
        // Phones cap the line width, so build the thick edge from copies shifted around a circle;
        // that also rounds its corners. Only the outer half shows past the stencil.
        val loc = glGetUniformLocation(mapProg, "u_center")
        fun ring(radiusDp: Float, argb: Int) {
            color(mapProg, argb)
            val r = radiusDp * c.density / c.scale
            for (k in 0 until 12) {
                val a = k * Math.PI / 6
                glUniform2f(loc, (c.cx + r * kotlin.math.cos(a)).toFloat(), (c.cy + r * kotlin.math.sin(a)).toFloat())
                glDrawArrays(GL_LINES, fanN, lineN)
            }
        }
        line(c.density * 2f)
        ring(4.2f, 0xB3000000.toInt())
        ring(2.6f, h.argb or 0xFF000000.toInt())
        ring(1.2f, h.argb or 0xFF000000.toInt())
        glUniform2f(loc, c.cx.toFloat(), c.cy.toFloat())
        glDrawArrays(GL_LINES, fanN, lineN)
        glClear(GL_STENCIL_BUFFER_BIT)
        glDisable(GL_STENCIL_TEST)
    }

    private fun drawStormLines(c: Cam) {
        val src = stormLines
        if (src !== trackSrc) {
            trackSrc = src
            val all = FloatArray(src.sumOf { it.lines.size })
            var o = 0
            val ranges = ArrayList<Triple<Int, Int, Int>>()
            for (a in src) { System.arraycopy(a.lines, 0, all, o, a.lines.size); ranges += Triple(o / 2, a.lines.size / 2, a.argb); o += a.lines.size }
            glBindBuffer(GL_ARRAY_BUFFER, trackVbo)
            glBufferData(GL_ARRAY_BUFFER, max(4, all.size * 4), if (all.isEmpty()) null else fb(all), GL_DYNAMIC_DRAW)
            trackRanges = ranges
        }
        if (trackRanges.isEmpty()) return
        glUseProgram(mapProg); setCam(mapProg, c)
        glBindBuffer(GL_ARRAY_BUFFER, trackVbo)
        glEnableVertexAttribArray(0)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 8, 0)
        line(c.density * 2.6f)
        color(mapProg, 0x99000000.toInt())
        for ((f, n, _) in trackRanges) glDrawArrays(GL_LINES, f, n)
        line(c.density * 1.2f)
        for ((f, n, col) in trackRanges) { color(mapProg, col); glDrawArrays(GL_LINES, f, n) }
    }

    private fun drawFlashes(c: Cam, minutes: Int) {
        val src = flashes ?: return
        if (src !== flashSrc) {
            flashSrc = src
            glBindBuffer(GL_ARRAY_BUFFER, flashVbo)
            glBufferData(GL_ARRAY_BUFFER, max(16, src.count * 16), if (src.count == 0) null else fb(src.xyt, src.count * 4), GL_DYNAMIC_DRAW)
            flashCount = src.count
        }
        if (flashCount == 0) return
        drawThunder(c)
        glUseProgram(pointProg)
        setCam(pointProg, c)
        val at = flashTimeMs
        glUniform1f(glGetUniformLocation(pointProg, "u_now"), ((at ?: System.currentTimeMillis()) - src.baseMs) / 1000f)
        glUniform1f(glGetUniformLocation(pointProg, "u_scrub"), if (at != null) 1f else 0f)
        glUniform1f(glGetUniformLocation(pointProg, "u_window"), minutes * 60f)
        glUniform1f(glGetUniformLocation(pointProg, "u_size"), c.density * (if (c.zoom < 5) 5.5f else 7f))
        glBindBuffer(GL_ARRAY_BUFFER, flashVbo)
        glEnableVertexAttribArray(0); glEnableVertexAttribArray(1); glEnableVertexAttribArray(2)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 16, 0)
        glVertexAttribPointer(1, 1, GL_FLOAT, false, 16, 8)
        glVertexAttribPointer(2, 1, GL_FLOAT, false, 16, 12)
        glDrawArrays(GL_POINTS, 0, flashCount)
        glDisableVertexAttribArray(1); glDisableVertexAttribArray(2)
    }

    /**
     * Thunder fronts: one circle per flash, radius = speed of sound × time since the strike,
     * drawn until it passes the audible range. Instanced quads, since fronts outgrow point sprites.
     */
    private fun drawThunder(c: Cam) {
        val src = flashSrc ?: return
        if (flashCount == 0) return
        glUseProgram(thunderProg)
        setCam(thunderProg, c)
        glUniform1f(glGetUniformLocation(thunderProg, "u_now"), ((flashTimeMs ?: System.currentTimeMillis()) - src.baseMs) / 1000f)
        glUniform1f(glGetUniformLocation(thunderProg, "u_density"), c.density)
        glUniform1f(glGetUniformLocation(thunderProg, "u_speed"), dev.squall.Thunder.SOUND_KM_PER_S.toFloat())
        glUniform1f(glGetUniformLocation(thunderProg, "u_maxKm"), dev.squall.Thunder.AUDIBLE_KM.toFloat())
        glBindBuffer(GL_ARRAY_BUFFER, quadVbo)
        glEnableVertexAttribArray(0)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 8, 0)
        glBindBuffer(GL_ARRAY_BUFFER, flashVbo)
        glEnableVertexAttribArray(1); glEnableVertexAttribArray(2)
        glVertexAttribPointer(1, 2, GL_FLOAT, false, 16, 0)
        glVertexAttribPointer(2, 1, GL_FLOAT, false, 16, 8)
        glVertexAttribDivisor(1, 1); glVertexAttribDivisor(2, 1)
        glDrawArraysInstanced(GL_TRIANGLE_STRIP, 0, 4, flashCount)
        glVertexAttribDivisor(1, 0); glVertexAttribDivisor(2, 0)
        glDisableVertexAttribArray(1); glDisableVertexAttribArray(2)
    }

    /** True while any flash is still popping in or ringing, so the view should animate. */
    fun animating(): Boolean {
        val src = flashes ?: return false
        val now = (System.currentTimeMillis() - src.baseMs) / 1000f
        // Animate while any thunder front is still expanding.
        val life = (dev.squall.Thunder.AUDIBLE_KM / dev.squall.Thunder.SOUND_KM_PER_S).toFloat() + 1f
        var i2 = 2
        while (i2 < src.count * 4) { val d = now - src.xyt[i2]; if (d > -5f && d < life) return true; i2 += 4 }
        return false
    }

    // ---- GL helpers ----

    private fun fb(a: FloatArray, n: Int = a.size): FloatBuffer =
        ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(a, 0, n); flip() }

    private fun vbo(a: FloatArray, comps: Int): Vbo {
        val id = IntArray(1); glGenBuffers(1, id, 0)
        glBindBuffer(GL_ARRAY_BUFFER, id[0])
        glBufferData(GL_ARRAY_BUFFER, a.size * 4, fb(a), GL_STATIC_DRAW)
        return Vbo(id[0], a.size / comps)
    }

    private fun shader(type: Int, src: String): Int {
        val s = glCreateShader(type)
        glShaderSource(s, src); glCompileShader(s)
        val ok = IntArray(1); glGetShaderiv(s, GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) { Log.e("Squall", glGetShaderInfoLog(s)); error("shader: " + glGetShaderInfoLog(s)) }
        return s
    }

    private fun program(vs: String, fs: String): Int {
        val p = glCreateProgram()
        glAttachShader(p, shader(GL_VERTEX_SHADER, vs)); glAttachShader(p, shader(GL_FRAGMENT_SHADER, fs))
        glBindAttribLocation(p, 0, "a_pos")
        glLinkProgram(p)
        val ok = IntArray(1); glGetProgramiv(p, GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) error("link: " + glGetProgramInfoLog(p))
        return p
    }

    companion object {
        class Palette(val land: Int, val water: Int, val urban: Int, val wood: Int, val park: Int, val airport: Int, val building: Int)
        private val SLATE = Palette(0xFF171C22.toInt(), 0xFF0C131B.toInt(), 0xFF1C2128.toInt(), 0xFF162019.toInt(), 0xFF17211B.toInt(), 0xFF1E232B.toInt(), 0xFF252B33.toInt())
        private val OLED = Palette(0xFF000000.toInt(), 0xFF060B12.toInt(), 0xFF0C0E11.toInt(), 0xFF050B07.toInt(), 0xFF060C08.toInt(), 0xFF0E1013.toInt(), 0xFF181B20.toInt())

        // Tile geometry is tile-local [0,1]; the CPU subtracts the camera in double precision.
        const val TILE_VS = """#version 300 es
layout(location=0) in vec2 a_pos;
uniform vec2 u_off; uniform float u_size; uniform float u_scale; uniform vec2 u_half; uniform float u_pad;
uniform float u_ang;
vec2 rot(vec2 p){ float c=cos(u_ang), s=sin(u_ang); return vec2(c*p.x-s*p.y, s*p.x+c*p.y); }
out vec2 v_t;
void main(){
  vec2 t=a_pos+(a_pos-0.5)*2.0*u_pad;
  v_t=t;
  vec2 p=rot((u_off+t*u_size)*u_scale); gl_Position=vec4(p.x/u_half.x,-p.y/u_half.y,0.0,1.0);
}"""

        const val TILE_FS = """#version 300 es
precision highp float;
in vec2 v_t; uniform vec4 u_color; uniform float u_clip; out vec4 o;
void main(){
  if(u_clip>0.5 && (v_t.x<0.0||v_t.y<0.0||v_t.x>1.0||v_t.y>1.0)) discard;
  o=u_color;
}"""

        const val SPRITE_VS = """#version 300 es
layout(location=0) in vec2 a_pos;
uniform vec2 u_anchor; uniform float u_scale; uniform vec2 u_half; uniform vec2 u_off; uniform vec2 u_size;
uniform float u_ang;
vec2 rot(vec2 p){ float c=cos(u_ang), s=sin(u_ang); return vec2(c*p.x-s*p.y, s*p.x+c*p.y); }
out vec2 v_uv;
void main(){
  vec2 s=floor(rot(u_anchor*u_scale)+u_half+0.5);
  vec2 p=s+u_off+a_pos*u_size-u_half;
  gl_Position=vec4(p.x/u_half.x,-p.y/u_half.y,0.0,1.0);
  v_uv=a_pos;
}"""

        const val SPRITE_FS = """#version 300 es
precision mediump float;
in vec2 v_uv; uniform sampler2D u_tex; uniform float u_alpha; out vec4 o;
void main(){ o=texture(u_tex, v_uv)*u_alpha; }"""

        const val MAP_VS = """#version 300 es
layout(location=0) in vec2 a_pos;
uniform vec2 u_center; uniform float u_scale; uniform vec2 u_half;
uniform float u_ang;
vec2 rot(vec2 p){ float c=cos(u_ang), s=sin(u_ang); return vec2(c*p.x-s*p.y, s*p.x+c*p.y); }
void main(){ vec2 p=rot((a_pos-u_center)*u_scale); gl_Position=vec4(p.x/u_half.x,-p.y/u_half.y,0.0,1.0); }"""

        const val SOLID_FS = """#version 300 es
precision mediump float;
uniform vec4 u_color; out vec4 o;
void main(){ o=u_color; }"""

        // Thin diagonal lines in screen space, the cartographer's mark for "no data here".
        const val HATCH_FS = """#version 300 es
precision highp float;
uniform vec4 u_color; uniform float u_step, u_width; out vec4 o;
void main(){
  if(mod(gl_FragCoord.x+gl_FragCoord.y,u_step)>u_width) discard;
  o=u_color;
}"""

        const val RADAR_VS = """#version 300 es
layout(location=0) in vec2 a_pos;
uniform vec2 u_siteRel; uniform float u_scale; uniform vec2 u_half;
uniform float u_ang;
vec2 rot(vec2 p){ float c=cos(u_ang), s=sin(u_ang); return vec2(c*p.x-s*p.y, s*p.x+c*p.y); }
out vec2 v_rel;
void main(){ v_rel=a_pos; vec2 p=rot((a_pos+u_siteRel)*u_scale); gl_Position=vec4(p.x/u_half.x,-p.y/u_half.y,0.0,1.0); }"""

        const val RADAR_FS = """#version 300 es
precision highp float; precision highp int;
precision highp usampler2D; precision mediump sampler2D;
in vec2 v_rel;
uniform float u_siteY, u_lat0, u_firstKm, u_binKm, u_cosElev, u_opacity;
uniform int u_nbins;
uniform usampler2D u_data; uniform usampler2D u_idx; uniform sampler2D u_pal;
out vec4 o;
const float PI=3.14159265358979;
void main(){
  float y=u_siteY+v_rel.y;
  float lat=atan(sinh(PI*(1.0-2.0*y)));
  float dlon=v_rel.x*2.0*PI;
  float cl=cos(lat), c0=cos(u_lat0);
  float sa=sin((lat-u_lat0)*0.5), sb=sin(dlon*0.5);
  float a=sa*sa+c0*cl*sb*sb;
  float dist=2.0*6371.0*asin(min(1.0,sqrt(a)));
  float az=atan(sin(dlon)*cl, c0*sin(lat)-sin(u_lat0)*cl*cos(dlon));
  float azd=degrees(az); if(azd<0.0) azd+=360.0;
  float r=dist/u_cosElev;
  int bin=int(floor((r-u_firstKm)/u_binKm));
  if(bin<0||bin>=u_nbins) discard;
  int ai=int(azd*10.0); if(ai>=3600) ai-=3600;
  uint row=texelFetch(u_idx, ivec2(ai,0), 0).r;
  if(row==65535u) discard;
  uint code=texelFetch(u_data, ivec2(bin,int(row)), 0).r;
  vec4 c=texelFetch(u_pal, ivec2(int(code),0), 0);
  if(c.a<0.01) discard;
  o=vec4(c.rgb, c.a*u_opacity);
}"""

        const val GRID_VS = """#version 300 es
layout(location=0) in vec2 a_pos;
uniform vec2 u_originRel; uniform float u_scale; uniform vec2 u_half;
uniform float u_ang;
vec2 rot(vec2 p){ float c=cos(u_ang), s=sin(u_ang); return vec2(c*p.x-s*p.y, s*p.x+c*p.y); }
out vec2 v_rel;
void main(){ v_rel=a_pos; vec2 p=rot((a_pos+u_originRel)*u_scale); gl_Position=vec4(p.x/u_half.x,-p.y/u_half.y,0.0,1.0); }"""

        const val GRID_FS = """#version 300 es
precision highp float; precision highp int;
precision highp usampler2D; precision mediump sampler2D;
in vec2 v_rel;
uniform vec2 u_origin; uniform float u_west; uniform ivec2 u_size; uniform float u_opacity;
uniform vec4 u_cell; uniform int u_proj; uniform vec4 u_laea; uniform vec2 u_laea2;
uniform usampler2D u_data; uniform sampler2D u_pal;
out vec4 o;
const float PI=3.14159265358979;
const float E2=0.0066943799901413165; const float E=0.08181919084262149;
float qa(float p){ float s=sin(p); return (1.0-E2)*(s/(1.0-E2*s*s)-1.0/(2.0*E)*log((1.0-E*s)/(1.0+E*s))); }
void main(){
  // World position back to degrees, then into the grid's projection, then to a cell
  // (u_cell: projected centre of the first cell, then cell width and height).
  float lon=u_west+v_rel.x*360.0;
  float lat=degrees(atan(sinh(PI*(1.0-2.0*(u_origin.y+v_rel.y)))));
  vec2 xy=vec2(lon,lat);
  if(u_proj==1){
    // Lambert azimuthal equal-area on the ellipsoid (u_laea: lon0, sin b1, cos b1, D; u_laea2: Rq, qp).
    float l=radians(lon)-u_laea.x;
    float b=asin(clamp(qa(radians(lat))/u_laea2.y,-1.0,1.0));
    float k=1.0+u_laea.y*sin(b)+u_laea.z*cos(b)*cos(l);
    if(k<1e-4) discard;
    float bb=u_laea2.x*sqrt(2.0/k);
    xy=vec2(bb*u_laea.w*cos(b)*sin(l), (bb/u_laea.w)*(u_laea.z*sin(b)-u_laea.y*cos(b)*cos(l)));
  }
  int col=int(floor((xy.x-u_cell.x)/u_cell.z+0.5));
  int row=int(floor((u_cell.y-xy.y)/u_cell.w+0.5));
  if(col<0||row<0||col>=u_size.x||row>=u_size.y) discard;
  uint code=texelFetch(u_data, ivec2(col,row), 0).r;
  vec4 c=texelFetch(u_pal, ivec2(int(code),0), 0);
  if(c.a<0.01) discard;
  o=vec4(c.rgb, c.a*u_opacity);
}"""

        const val POINT_VS = """#version 300 es
layout(location=0) in vec2 a_pos; layout(location=1) in float a_t; layout(location=2) in float a_show;
uniform vec2 u_center; uniform float u_scale; uniform vec2 u_half;
uniform float u_now, u_window, u_size, u_scrub;
uniform float u_ang;
vec2 rot(vec2 p){ float c=cos(u_ang), s=sin(u_ang); return vec2(c*p.x-s*p.y, s*p.x+c*p.y); }
out float v_age; out float v_fresh;
void main(){
  vec2 p=rot((a_pos-u_center)*u_scale);
  gl_Position=vec4(p.x/u_half.x,-p.y/u_half.y,0.0,1.0);
  float age=u_now-a_t;
  float shown=u_now-a_show;
  // Live, late data (Meteosat) stays for the window counted from when it arrived.
  float vis=u_scrub>0.5 ? age : min(age,shown);
  v_age=clamp(vis/u_window,0.0,1.0);
  // Recent strikes (under a minute old) are drawn a little larger and brighter.
  v_fresh=clamp(1.0-age/60.0,0.0,1.0);
  gl_PointSize=u_size*(1.0+0.5*v_fresh);
  // Live: a strike appears once its file has arrived. At a past frame: strikes up to that time.
  bool hide = u_scrub>0.5 ? (age<0.0) : (shown<0.0||age<-30.0);
  if(hide||vis>u_window) gl_Position=vec4(9.0,9.0,9.0,1.0);
}"""

        const val THUNDER_VS = """#version 300 es
layout(location=0) in vec2 a_corner; layout(location=1) in vec2 a_pos; layout(location=2) in float a_t;
uniform vec2 u_center; uniform float u_scale; uniform vec2 u_half;
uniform float u_now, u_speed, u_maxKm;
uniform float u_ang;
vec2 rot(vec2 p){ float c=cos(u_ang), s=sin(u_ang); return vec2(c*p.x-s*p.y, s*p.x+c*p.y); }
out vec2 v_local; out float v_rpx; out float v_frac;
const float PI=3.14159265;
void main(){
  float age=u_now-a_t;
  float rkm=age*u_speed;
  v_frac=rkm/u_maxKm;
  if(age<0.0||rkm>u_maxKm){ gl_Position=vec4(9.0,9.0,9.0,1.0); v_local=vec2(0.0); v_rpx=0.0; return; }
  float lat=atan(sinh(PI*(1.0-2.0*a_pos.y)));
  float rpx=max(rkm*u_scale/(40075.017*cos(lat)),0.5);
  float ext=rpx+4.0;
  v_rpx=rpx; v_local=a_corner*ext;
  vec2 p=rot((a_pos-u_center)*u_scale)+a_corner*ext;
  gl_Position=vec4(p.x/u_half.x,-p.y/u_half.y,0.0,1.0);
}"""

        // A bright leading edge where the sound is now, with a faint wash trailing behind it.
        const val THUNDER_FS = """#version 300 es
precision highp float;
in vec2 v_local; in float v_rpx; in float v_frac; out vec4 o;
uniform float u_density;
void main(){
  float d=length(v_local);
  float w=1.3*u_density;
  float edge=1.0-smoothstep(0.0,w,abs(d-v_rpx));
  float wash=smoothstep(v_rpx*0.6,v_rpx,d)*step(d,v_rpx);
  float fade=1.0-smoothstep(0.55,1.0,v_frac);
  float a=(edge*0.8+wash*0.08)*fade;
  if(a<0.01) discard;
  o=vec4(0.72,0.86,1.0,a);
}"""

        // A "+" glyph with a dark outline; colour runs white → yellow → orange → red → maroon with age.
        const val POINT_FS = """#version 300 es
precision mediump float;
in float v_age; in float v_fresh; out vec4 o;
vec3 ramp(float t){
  vec3 c0=vec3(1.0), c1=vec3(1.0,0.92,0.2), c2=vec3(1.0,0.55,0.1), c3=vec3(0.92,0.13,0.1), c4=vec3(0.45,0.07,0.12);
  if(t<0.07) return mix(c0,c1,t/0.07);
  if(t<0.33) return mix(c1,c2,(t-0.07)/0.26);
  if(t<0.66) return mix(c2,c3,(t-0.33)/0.33);
  return mix(c3,c4,(t-0.66)/0.34);
}
void main(){
  vec2 c=gl_PointCoord*2.0-1.0;
  float inner = (abs(c.x)<0.17||abs(c.y)<0.17) ? 1.0 : 0.0;
  float outer = (abs(c.x)<0.36||abs(c.y)<0.36) ? 1.0 : 0.0;
  if(outer<0.5) discard;
  float fade = 1.0 - 0.35*smoothstep(0.75,1.0,v_age);
  vec3 col = inner>0.5 ? mix(ramp(v_age), vec3(1.0), v_fresh*0.8) : vec3(0.0);
  o = vec4(col, (inner>0.5 ? 1.0 : 0.85) * fade);
}"""
    }
}
