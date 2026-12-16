package dev.squall.car

import android.graphics.Rect
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Surface
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import dev.squall.AppModel
import dev.squall.gl.MapGLView
import dev.squall.gl.MapRenderer
import dev.squall.map.BaseMap
import dev.squall.map.Cam
import dev.squall.map.LabelKind
import dev.squall.map.Merc
import dev.squall.ui.OverlayPaints
import dev.squall.ui.SiteHits
import dev.squall.ui.buildMarks
import java.util.concurrent.CountDownLatch
import kotlin.math.floor

/**
 * The radar map on the car's screen: the phone app's GL renderer, drawn on the Surface the car
 * host hands over, on a thread of its own. Callbacks from the host arrive on the main thread.
 */
class CarMap(private val vm: AppModel, private val base: BaseMap) : SurfaceCallback {
    private val renderer = MapRenderer(base, vm.tiles)
    private val thread = HandlerThread("car-map").apply { start() }
    private val gl = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())

    private var cx = 0.0; private var cy = 0.0; var zoom = 7.0; private set
    /** The zoom last written to settings, so it's saved only when it changes. */
    private var savedZoom = Double.NaN
    private var w = 0; private var h = 0; private var density = 1f
    /** Part of the screen not covered by the panel and buttons; the map's focus goes in its middle. */
    private var visible = Rect()
    private val hits = SiteHits()
    private var paints: OverlayPaints? = null

    /** Called when the user moves the map by hand, which ends follow mode. */
    var onUserMove: () -> Unit = {}
    /** While following, the position to keep in focus; null otherwise. */
    var followTarget: () -> Pair<Double, Double>? = { null }
    /** A tap on a radar's label. */
    var onSiteTap: (dev.squall.map.Site) -> Unit = {}
    /** True for points covered by a card the host draws over the map but doesn't take taps on. */
    var covered: (x: Float, y: Float, density: Float) -> Boolean = { _, _, _ -> false }

    init {
        val s = vm.site
        val saved = vm.savedCamera()
        when {
            s != null -> { cx = s.wx; cy = s.wy; zoom = 6.6 }
            saved != null -> { cx = Merc.x(saved.second); cy = Merc.y(saved.first); zoom = saved.third }
            else -> { cx = Merc.x(-97.0); cy = Merc.y(38.0); zoom = 4.0 }
        }
        // Start at the zoom the last drive ended on.
        vm.savedCarZoom()?.let { zoom = it.coerceIn(MapGLView.MIN_ZOOM, MapGLView.MAX_ZOOM); savedZoom = zoom }
    }

    // ---- EGL, all on the map thread ----

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var ready = false

    private fun chooseConfig(): EGLConfig? {
        fun pick(samples: Int, stencil: Int): EGLConfig? {
            val attrs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_DEPTH_SIZE, 0, EGL14.EGL_STENCIL_SIZE, stencil,
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SAMPLE_BUFFERS, if (samples > 0) 1 else 0, EGL14.EGL_SAMPLES, samples,
                EGL14.EGL_NONE,
            )
            val out = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
            return if (EGL14.eglChooseConfig(display, attrs, 0, out, 0, 1, n, 0) && n[0] > 0) out[0] else null
        }
        return pick(4, 8) ?: pick(0, 8) ?: pick(4, 0) ?: pick(0, 0)
    }

    /** The surface the host last handed over; a retry gives up once it is replaced or gone. */
    private var target: Surface? = null

    /**
     * Right after the app restarts, the previous copy may still be connected to the host's
     * surface for a moment, so taking it over can fail; keep trying for a few seconds.
     */
    private fun attachWithRetry(surface: Surface, width: Int, height: Int, tries: Int = 20) {
        if (target !== surface) return
        if (attach(surface, width, height)) { requestRender(); main.post { publish() }; return }
        if (tries > 0) gl.postDelayed({ attachWithRetry(surface, width, height, tries - 1) }, 300)
        else Log.w("Squall", "car map: gave up on the car surface")
    }

    private fun attach(surface: Surface, width: Int, height: Int): Boolean {
        if (display == EGL14.EGL_NO_DISPLAY) {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val v = IntArray(2); EGL14.eglInitialize(display, v, 0, v, 1)
            config = chooseConfig() ?: run { Log.w("Squall", "car map: no EGL config"); return false }
            context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        }
        detach()
        window = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        if (window == EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(display, window, window, context)) {
            Log.w("Squall", "car map: can't draw on the car surface yet (EGL error 0x%x)".format(EGL14.eglGetError()))
            detach()
            return false
        }
        if (!ready) { renderer.onSurfaceCreated(null, null); ready = true }
        renderer.onSurfaceChanged(null, width, height)
        return true
    }

    private fun detach() {
        if (window != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, window)
            window = EGL14.EGL_NO_SURFACE
        }
    }

    private var drawPending = false
    private val draw = Runnable {
        drawPending = false
        if (window == EGL14.EGL_NO_SURFACE) return@Runnable
        renderer.onDrawFrame(null)
        EGL14.eglSwapBuffers(display, window)
        // Lightning pops and thunder rings animate; keep drawing at ~30 fps while they do.
        if (renderer.animating()) requestRender(33)
    }

    fun requestRender(delayMs: Long = 0) {
        gl.post {
            if (drawPending) return@post
            drawPending = true
            gl.postDelayed(draw, delayMs)
        }
    }

    fun release() {
        val done = CountDownLatch(1)
        gl.post {
            detach()
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            if (display != EGL14.EGL_NO_DISPLAY) EGL14.eglTerminate(display)
            context = EGL14.EGL_NO_CONTEXT; display = EGL14.EGL_NO_DISPLAY
            done.countDown()
        }
        done.await()
        thread.quitSafely()
    }

    // ---- Host callbacks ----

    override fun onSurfaceAvailable(c: SurfaceContainer) {
        val s = c.surface ?: return
        w = c.width; h = c.height; density = c.dpi / 160f
        // Radar markers half again as big, for tapping on a car's screen.
        paints = OverlayPaints(density, siteScale = 1.5f)
        val done = CountDownLatch(1)
        gl.post { target = s; attachWithRetry(s, w, h); done.countDown() }
        done.await()
        publish()
    }

    override fun onSurfaceDestroyed(c: SurfaceContainer) {
        // The surface goes away as soon as this returns, so let go of it first.
        val done = CountDownLatch(1)
        gl.post { target = null; detach(); done.countDown() }
        done.await()
    }

    override fun onVisibleAreaChanged(r: Rect) {
        // Keep the same spot in the middle of the uncovered part.
        val (lat, lon) = followTarget() ?: (focusLat() to focusLon())
        visible = Rect(r)
        centreOn(lat, lon)
    }

    override fun onStableAreaChanged(r: Rect) {}

    override fun onScroll(dx: Float, dy: Float) {
        onUserMove()
        val s = cam().scale
        val (ux, uy) = unturn(dx, dy)
        cx += ux / s; cy += uy / s
        publish()
    }

    override fun onFling(vx: Float, vy: Float) {}

    override fun onScale(fx: Float, fy: Float, factor: Float) {
        // A negative focus means the host didn't say where; zoom about the middle of the visible area.
        val x = if (fx < 0) focusX() else fx; val y = if (fy < 0) focusY() else fy
        zoomAround(x, y, zoom + kotlin.math.ln(factor.toDouble()) / kotlin.math.ln(2.0))
    }

    override fun onClick(x: Float, y: Float) {
        // Android Auto fades its corner buttons out, and a tap where one was brings it back; don't
        // let that tap also switch radars because a marker happens to be underneath.
        val edge = 96 * density
        if (x > w - edge && (y < edge || y > h - 240 * density)) return
        if (covered(x, y, density)) return
        // Markers were laid out on the unturned map; turn the tap back to match.
        val lc = layoutCam()
        val (ux, uy) = unturn(x - w / 2f, y - h / 2f)
        val lx = ux.toFloat() + lc.width / 2f; val ly = uy.toFloat() + lc.height / 2f
        // Of the markers whose (generous) tap area covers the point, take the nearest.
        hits.list.filter { it.first.contains(lx, ly) }
            .minByOrNull { kotlin.math.hypot(it.first.centerX() - lx, it.first.centerY() - ly) }
            ?.let { onSiteTap(it.second) }
    }

    // ---- Camera ----

    private fun cam() = Cam(cx, cy, zoom, w.coerceAtLeast(1), h.coerceAtLeast(1), density)
    /** Put the focus in the middle of the whole screen rather than of the uncovered part. */
    var fullCentre = false
        set(v) {
            if (field == v) return
            // Keep whatever is in focus now, moving it to the new focus point.
            val lat = focusLat(); val lon = focusLon()
            field = v
            centreOn(lat, lon)
        }
    /** Track-up: put the focus lower down, so more of the road ahead shows. */
    var lookAhead = false
        set(v) { if (field != v) { val lat = focusLat(); val lon = focusLon(); field = v; centreOn(lat, lon) } }
    private fun focusX() = if (fullCentre || visible.isEmpty) w / 2f else visible.exactCenterX()
    private fun focusY(): Float {
        val top = if (fullCentre || visible.isEmpty) 0f else visible.top.toFloat()
        val bottom = if (fullCentre || visible.isEmpty) h.toFloat() else visible.bottom.toFloat()
        return (top + bottom) / 2f + if (lookAhead) (bottom - top) * 0.22f else 0f
    }
    private fun focusLat() = Merc.lat(worldAt(focusX(), focusY()).second)
    private fun focusLon() = Merc.lon(worldAt(focusX(), focusY()).first)

    // ---- Rotation (track-up) ----

    /** Compass direction pointing up the screen, as drawn now and where it's heading. */
    private var bearing = 0.0
    private var bearingTarget = 0.0
    private val turning = object : Runnable {
        override fun run() {
            var d = (bearingTarget - bearing) % 360.0
            if (d > 180) d -= 360.0; if (d < -180) d += 360.0
            val wasTurned = turned()
            val (lat, lon) = followTarget() ?: (focusLat() to focusLon())
            bearing = if (kotlin.math.abs(d) < 0.5) bearingTarget else (bearing + d * 0.2 + 360.0) % 360.0
            renderer.bearingDeg = bearing
            // Turn about the focus point, so the spot there (you, when following) stays put.
            centreOn(lat, lon, refresh = wasTurned != turned())
            requestRender()
            if (bearing != bearingTarget) main.postDelayed(this, 33)
        }
    }

    /** Turns the map so [deg] points up, smoothly. 0 is north up. */
    fun turnTo(deg: Double) {
        val t = (deg % 360.0 + 360.0) % 360.0
        if (t == bearingTarget) return
        bearingTarget = t
        main.removeCallbacks(turning)
        main.post(turning)
    }

    private fun turned() = bearing != 0.0
    /** A screen offset from the centre turned back to the unturned map's axes. */
    private fun unturn(dx: Float, dy: Float): Pair<Double, Double> {
        if (!turned()) return dx.toDouble() to dy.toDouble()
        val b = Math.toRadians(bearing); val c = kotlin.math.cos(b); val s = kotlin.math.sin(b)
        return (dx * c - dy * s) to (dx * s + dy * c)
    }
    /** World coordinates under a screen point. */
    private fun worldAt(x: Float, y: Float): Pair<Double, Double> {
        val (ux, uy) = unturn(x - w / 2f, y - h / 2f)
        val s = cam().scale
        return (cx + ux / s) to (cy + uy / s)
    }
    /** Labels are laid out on the unturned map; while turned, over the square the screen sweeps. */
    private fun layoutCam(): Cam {
        val c = cam()
        if (!turned()) return c
        val d = kotlin.math.ceil(kotlin.math.hypot(w.toDouble(), h.toDouble())).toInt()
        return c.copy(width = d, height = d)
    }

    /** Puts (lat, lon) at the focus point: the middle of the uncovered part of the screen. */
    fun centreOn(lat: Double, lon: Double, z: Double? = null, refresh: Boolean = true) {
        if (z != null) zoom = z.coerceIn(MapGLView.MIN_ZOOM, MapGLView.MAX_ZOOM)
        val s = cam().scale
        val (ux, uy) = unturn(focusX() - w / 2f, focusY() - h / 2f)
        cx = Merc.x(lon) - ux / s
        cy = Merc.y(lat) - uy / s
        if (refresh) publish() else { cy = cy.coerceIn(0.05, 0.95); cx -= floor(cx); if (w > 0) renderer.cam = cam() }
    }

    fun zoomBy(steps: Double) = zoomAround(focusX(), focusY(), zoom + steps)

    private fun zoomAround(fx: Float, fy: Float, newZoom: Double) {
        val (wx, wy) = worldAt(fx, fy)
        zoom = newZoom.coerceIn(MapGLView.MIN_ZOOM, MapGLView.MAX_ZOOM)
        val s = cam().scale
        val (ux, uy) = unturn(fx - w / 2f, fy - h / 2f)
        cx = wx - ux / s
        cy = wy - uy / s
        publish()
    }

    private fun publish() {
        if (zoom != savedZoom) { savedZoom = zoom; vm.saveCarZoom(zoom) }
        cy = cy.coerceIn(0.05, 0.95)
        cx -= floor(cx)
        if (w == 0) return
        val c = cam()
        renderer.cam = c
        refreshMarks()
    }

    // ---- Feeding the renderer ----

    /** Copies the model's current state into the renderer; called whenever any of it changes. */
    fun update() {
        val frame = vm.current
        renderer.frame = frame
        renderer.keepKeys = vm.frames.map { it.key }.toSet()
        renderer.layers = vm.layers
        renderer.flashes = vm.flashBuf
        renderer.flashTimeMs = vm.viewTimeMs
        renderer.alerts = vm.alertShapes
        renderer.areas = vm.areaShapes
        renderer.stormLines = if (vm.layers.stormTracks && vm.viewTimeMs == null) vm.stormLines else emptyList()
        renderer.ringCenter = vm.site?.let { it.lat to it.lon }
        renderer.ringStepKm = 50.0 / dev.squall.Units.dist.perKm
        renderer.rangeCircle = frame?.takeIf { vm.layers.siteMode > 0 && it.maxRangeKm > 0 }?.let { Triple(it.lat, it.lon, it.maxRangeKm.toDouble()) }
        refreshMarks()
    }

    /** Labels, radar markers, your position and the sweep line, laid out for the current view. */
    fun refreshMarks() {
        val p = paints ?: return
        if (w == 0) return
        val c = layoutCam()
        val ly = vm.layers
        val frame = vm.current
        val sweep = frame?.takeIf { it.key.startsWith("live-") && vm.now - it.timeMs < 30_000 }
            ?.let { f -> vm.liveAz?.let { Triple(f.lat to f.lon, it, f.maxRangeKm) } }
        val labels = vm.tiles.labels(c).filter {
            when (it.kind) {
                LabelKind.AIRPORT -> ly.airports
                LabelKind.SHIELD -> ly.roadLevel > 0
                else -> ly.cities
            }
        }
        // Storm markers and reports as on the phone; on the car they're for looking, not tapping.
        val severe = dev.squall.ui.SevereMarks(
            storms = vm.storms?.takeIf { vm.viewTimeMs == null }, tracks = ly.stormTracks, markers = ly.stormMarkers,
            reports = if (ly.reports) vm.reports else emptyList(), untilMs = vm.viewTimeMs, nowMs = vm.now, hits = dev.squall.ui.StormHits(),
        )
        renderer.marks = buildMarks(base, c, p, hits, vm.site, vm.myLoc, ly.cities, ly.siteMode, sweep, labels, ly.tdwr, ly.roadOpacity, hitPad = 18f, severe = severe, down = vm.downSites)
        requestRender()
    }
}
