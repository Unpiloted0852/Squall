package dev.squall.gl

import android.opengl.GLES30.*
import android.opengl.GLSurfaceView
import android.util.Log
import dev.squall.data.RadarFrame
import dev.squall.map.BaseMap
import dev.squall.map.Cam
import dev.squall.map.Merc
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

data class Layers(
    val counties: Boolean = true,
    val roads: Boolean = true,
    val cities: Boolean = true,
    val sites: Boolean = true,
    val lightning: Boolean = true,
    val warnings: Boolean = true,
    val rings: Boolean = false,
    val radarOpacity: Float = 1f,
    val lightningMinutes: Int = 15,
)

/** Lightning flashes packed for the GPU: x, y (world), t and show time (seconds since [baseMs]). */
class FlashBuf(val xyt: FloatArray, val count: Int, val baseMs: Long)

/** One warning polygon outline (GL_LINES pairs in world coords) and its colour. */
class AlertShape(val lines: FloatArray, val argb: Int)

class MapRenderer(private val base: BaseMap) : GLSurfaceView.Renderer {
    @Volatile var cam: Cam = Cam(0.25, 0.4, 4.0, 1, 1, 1f)
    @Volatile var frame: RadarFrame? = null
    @Volatile var keepKeys: Set<String> = emptySet()
    @Volatile var layers = Layers()
    @Volatile var flashes: FlashBuf? = null
    @Volatile var alerts: List<AlertShape> = emptyList()
    @Volatile var ringCenter: Pair<Double, Double>? = null

    private var mapProg = 0; private var radarProg = 0; private var pointProg = 0; private var thunderProg = 0
    private var quadVbo = 0
    private var maxLine = 1f

    private class Vbo(val id: Int, val count: Int)
    private lateinit var land: Vbo; private lateinit var lakes: Vbo
    private lateinit var coast: Vbo; private lateinit var countries: Vbo; private lateinit var states: Vbo
    private lateinit var counties: Vbo; private lateinit var roads: Vbo
    private var radarQuad = 0
    private var flashVbo = 0; private var flashCount = 0; private var flashSrc: FlashBuf? = null
    private var alertVbo = 0; private var alertSrc: List<AlertShape>? = null
    private var alertRanges = listOf<Triple<Int, Int, Int>>() // first, count, argb
    private var ringVbo = 0; private var ringCount = 0; private var ringSrc: Pair<Double, Double>? = null

    private class GpuFrame(val data: Int, val idx: Int, val pal: Int)
    private val gpuFrames = HashMap<String, GpuFrame>()

    private var w = 1; private var h = 1

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        mapProg = program(MAP_VS, SOLID_FS)
        radarProg = program(RADAR_VS, RADAR_FS)
        pointProg = program(POINT_VS, POINT_FS)
        thunderProg = program(THUNDER_VS, THUNDER_FS)
        quadVbo = vbo(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f), 2).id
        val r = FloatArray(2); glGetFloatv(GL_ALIASED_LINE_WIDTH_RANGE, r, 0); maxLine = max(1f, r[1])
        land = vbo(base.land.verts, 2); lakes = vbo(base.lakes.verts, 2)
        coast = vbo(base.coast.verts, 2); countries = vbo(base.countries.verts, 2); states = vbo(base.states.verts, 2)
        counties = vbo(base.counties.verts, 2); roads = vbo(base.roads.verts, 2)
        val ids = IntArray(4); glGenBuffers(4, ids, 0)
        radarQuad = ids[0]; flashVbo = ids[1]; alertVbo = ids[2]; ringVbo = ids[3]
        gpuFrames.clear(); flashSrc = null; alertSrc = null; ringSrc = null
        glEnable(GL_BLEND)
        glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        w = width; h = height
        glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        val c = cam
        val ly = layers
        glClearColor(0.043f, 0.067f, 0.094f, 1f)
        glClear(GL_COLOR_BUFFER_BIT)
        val d = c.density

        // Base map fills.
        glUseProgram(mapProg)
        setCam(mapProg, c)
        drawArr(land, GL_TRIANGLES, 0xFF171C22.toInt())
        drawArr(lakes, GL_TRIANGLES, 0xFF0B1118.toInt())

        // Radar sweep.
        frame?.let { drawRadar(it, c, ly.radarOpacity) }
        trimFrames()

        // Boundaries, over the radar like a chart overlay.
        glUseProgram(mapProg)
        setCam(mapProg, c)
        if (ly.counties && c.zoom >= 5.6) {
            val a = ((c.zoom - 5.6) / 0.8).coerceIn(0.0, 1.0)
            line(1f * d * 0.6f)
            drawArr(counties, GL_LINES, argb((0x70 * a).toInt(), 0x5A, 0x66, 0x75))
        }
        if (ly.roads && c.zoom >= 5.0) {
            val a = ((c.zoom - 5.0) / 0.8).coerceIn(0.0, 1.0)
            line(1.2f * d * 0.7f)
            drawArr(roads, GL_LINES, argb((0x90 * a).toInt(), 0x8C, 0x5E, 0x2E))
        }
        line(1.1f * d * 0.7f); drawArr(coast, GL_LINES, 0xFF5A6675.toInt())
        line(1.4f * d * 0.7f); drawArr(states, GL_LINES, 0xFF8D97A6.toInt())
        line(1.8f * d * 0.7f); drawArr(countries, GL_LINES, 0xFFB0B8C4.toInt())

        if (ly.rings) drawRings(c)
        if (ly.warnings) drawAlerts(c)
        if (ly.lightning) drawFlashes(c, ly.lightningMinutes)
    }

    private fun line(px: Float) = glLineWidth(min(maxLine, max(1f, px)))

    private fun argb(a: Int, r: Int, g: Int, b: Int) = (a shl 24) or (r shl 16) or (g shl 8) or b

    private fun setCam(p: Int, c: Cam) {
        glUniform2f(glGetUniformLocation(p, "u_center"), c.cx.toFloat(), c.cy.toFloat())
        glUniform1f(glGetUniformLocation(p, "u_scale"), c.scale.toFloat())
        glUniform2f(glGetUniformLocation(p, "u_half"), w / 2f, h / 2f)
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
        val cur = frame?.key
        val it = gpuFrames.entries.iterator()
        while (it.hasNext()) {
            val (k, g) = it.next()
            if (k != cur && k !in keep) {
                glDeleteTextures(3, intArrayOf(g.data, g.idx, g.pal), 0)
                it.remove()
            }
        }
    }

    private fun drawRadar(f: RadarFrame, c: Cam, opacity: Float) {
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

    // ---- Overlays ----

    private fun drawRings(c: Cam) {
        val center = ringCenter ?: return
        if (center != ringSrc) {
            ringSrc = center
            val (lat, lon) = center
            val pts = ArrayList<Float>()
            for (rk in listOf(50.0, 100.0, 150.0, 200.0, 250.0, 300.0)) {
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
        glUniform1f(glGetUniformLocation(pointProg, "u_now"), (System.currentTimeMillis() - src.baseMs) / 1000f)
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
        glUniform1f(glGetUniformLocation(thunderProg, "u_now"), (System.currentTimeMillis() - src.baseMs) / 1000f)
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
        const val MAP_VS = """#version 300 es
layout(location=0) in vec2 a_pos;
uniform vec2 u_center; uniform float u_scale; uniform vec2 u_half;
void main(){ vec2 p=(a_pos-u_center)*u_scale; gl_Position=vec4(p.x/u_half.x,-p.y/u_half.y,0.0,1.0); }"""

        const val SOLID_FS = """#version 300 es
precision mediump float;
uniform vec4 u_color; out vec4 o;
void main(){ o=u_color; }"""

        const val RADAR_VS = """#version 300 es
layout(location=0) in vec2 a_pos;
uniform vec2 u_siteRel; uniform float u_scale; uniform vec2 u_half;
out vec2 v_rel;
void main(){ v_rel=a_pos; vec2 p=(a_pos+u_siteRel)*u_scale; gl_Position=vec4(p.x/u_half.x,-p.y/u_half.y,0.0,1.0); }"""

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

        const val POINT_VS = """#version 300 es
layout(location=0) in vec2 a_pos; layout(location=1) in float a_t; layout(location=2) in float a_show;
uniform vec2 u_center; uniform float u_scale; uniform vec2 u_half;
uniform float u_now, u_window, u_size;
out float v_age; out float v_fresh;
void main(){
  vec2 p=(a_pos-u_center)*u_scale;
  gl_Position=vec4(p.x/u_half.x,-p.y/u_half.y,0.0,1.0);
  float age=u_now-a_t;
  float shown=u_now-a_show;
  v_age=clamp(age/u_window,0.0,1.0);
  // Recent strikes (under a minute old) are drawn a little larger and brighter.
  v_fresh=clamp(1.0-age/60.0,0.0,1.0);
  gl_PointSize=u_size*(1.0+0.5*v_fresh);
  if(shown<0.0||age>u_window||age<-30.0) gl_Position=vec4(9.0,9.0,9.0,1.0);
}"""

        const val THUNDER_VS = """#version 300 es
layout(location=0) in vec2 a_corner; layout(location=1) in vec2 a_pos; layout(location=2) in float a_t;
uniform vec2 u_center; uniform float u_scale; uniform vec2 u_half;
uniform float u_now, u_speed, u_maxKm;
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
  vec2 p=(a_pos-u_center)*u_scale+a_corner*ext;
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
