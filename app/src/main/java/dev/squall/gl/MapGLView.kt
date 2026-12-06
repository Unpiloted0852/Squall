package dev.squall.gl

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.opengl.GLSurfaceView
import android.view.Choreographer
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import dev.squall.map.BaseMap
import dev.squall.map.Cam
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLDisplay
import kotlin.math.ln

interface MapListener {
    fun onCamera(cam: Cam)
    fun onTap(x: Float, y: Float)
    fun onInspect(x: Float, y: Float)
    fun onDoubleTap(x: Float, y: Float)
    /** Long press; return true when it was used (e.g. on a radar), so no readout starts. */
    fun onLongPressAt(x: Float, y: Float): Boolean = false
    /** The user dragged the map. */
    fun onUserPan() {}
}

@SuppressLint("ViewConstructor")
class MapGLView(ctx: Context, base: BaseMap, tiles: dev.squall.map.TileManager?, initial: Cam) : GLSurfaceView(ctx) {
    val renderer = MapRenderer(base, tiles)
    var listener: MapListener? = null
    var inspecting = false
        private set

    private var cx = initial.cx; private var cy = initial.cy; private var zoom = initial.zoom
    private val density = resources.displayMetrics.density

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(MsaaChooser())
        preserveEGLContextOnPause = true
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    /** Renders continuously while lightning is animating, then drops back to on-demand. */
    private val animTick = object : Choreographer.FrameCallback {
        private var odd = false
        override fun doFrame(t: Long) {
            // ~30 fps is plenty for the flash pops and keeps battery use down.
            odd = !odd
            if (odd) requestRender()
            if (renderer.animating()) Choreographer.getInstance().postFrameCallback(this) else ticking = false
        }
    }
    private var ticking = false

    fun animateIfNeeded() {
        if (!ticking && renderer.animating()) { ticking = true; Choreographer.getInstance().postFrameCallback(animTick) }
    }

    fun cam() = Cam(cx, cy, zoom, width.coerceAtLeast(1), height.coerceAtLeast(1), density)

    private fun publish() {
        cy = cy.coerceIn(0.05, 0.95)
        cx -= kotlin.math.floor(cx) // wrap around the world

        zoom = zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        val c = cam()
        renderer.cam = c
        requestRender()
        listener?.onCamera(c)
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        publish()
    }

    fun setCamera(lat: Double, lon: Double, z: Double?, animate: Boolean) {
        // Head for the copy of the target nearest the current view, the short way round.
        val tx = dev.squall.map.Merc.x(lon).let { it + kotlin.math.floor(cx - it + 0.5) }; val ty = dev.squall.map.Merc.y(lat)
        val tz = z ?: zoom
        stopMotion()
        if (!animate || width == 0) { cx = tx; cy = ty; zoom = tz; publish(); return }
        val sx = cx; val sy = cy; val sz = zoom
        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 450; interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener {
                val t = it.animatedValue as Float
                cx = sx + (tx - sx) * t; cy = sy + (ty - sy) * t; zoom = sz + (tz - sz) * t
                publish()
            }
            start()
        }
    }

    // ---- Gestures ----

    private var anim: ValueAnimator? = null
    private val scroller = OverScroller(ctx)
    private var flingLastX = 0; private var flingLastY = 0
    private val flingFrame = object : Choreographer.FrameCallback {
        override fun doFrame(t: Long) {
            if (!scroller.computeScrollOffset()) return
            val nx = scroller.currX; val ny = scroller.currY
            val s = cam().scale
            cx -= (nx - flingLastX) / s; cy -= (ny - flingLastY) / s
            flingLastX = nx; flingLastY = ny
            publish()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun stopMotion() {
        anim?.cancel(); anim = null
        scroller.forceFinished(true)
        Choreographer.getInstance().removeFrameCallback(flingFrame)
    }

    /** While following a location, pinches zoom about the centre and two-finger drags don't pan. */
    var lockCenter = false

    private fun zoomAround(fx: Float, fy: Float, newZoom: Double) {
        val nz = newZoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        val before = cam()
        val wx = before.toWorldX(fx); val wy = before.toWorldY(fy)
        zoom = nz
        val s = cam().scale
        cx = wx - (fx - width / 2.0) / s
        cy = wy - (fy - height / 2.0) / s
        publish()
    }

    private fun animateZoom(fx: Float, fy: Float, delta: Double) {
        stopMotion()
        val start = zoom
        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 260; interpolator = DecelerateInterpolator()
            addUpdateListener { zoomAround(fx, fy, start + delta * (it.animatedValue as Float)) }
            start()
        }
    }

    private val gestures: GestureDetector = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean { stopMotion(); return true }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (inspecting || scaling) return true
            listener?.onUserPan()
            val s = cam().scale
            cx += dx / s; cy += dy / s
            publish(); return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (inspecting || scaling) return true
            flingLastX = 0; flingLastY = 0
            scroller.fling(0, 0, vx.toInt(), vy.toInt(), -100000, 100000, -100000, 100000)
            Choreographer.getInstance().postFrameCallback(flingFrame)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean = true

        // Second tap: a quick release toggles full screen; holding and sliding zooms
        // (down zooms in, up zooms out), centred where the finger went down.
        override fun onDoubleTapEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    qzY = e.y; qzX = e.x; qzLastY = e.y; quickZooming = false; secondTap = true
                    // A long press would stop the detector passing on moves; this gesture lasts until the finger lifts.
                    gestures.setIsLongpressEnabled(false)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!quickZooming && kotlin.math.abs(e.y - qzY) > 10 * density) { quickZooming = true; qzLastY = e.y }
                    if (quickZooming) {
                        // Relative steps, so reversing direction responds at once even after hitting a zoom limit.
                        val z = zoom + (e.y - qzLastY) / (110 * density)
                        qzLastY = e.y
                        if (lockCenter) zoomAround(width / 2f, height / 2f, z) else zoomAround(qzX, qzY, z)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    // A held second touch that never moved isn't a double-tap either.
                    if (!quickZooming && e.eventTime - e.downTime < 400) listener?.onDoubleTap(e.x, e.y)
                    quickZooming = false; secondTap = false; gestures.setIsLongpressEnabled(true)
                }
                MotionEvent.ACTION_CANCEL -> { quickZooming = false; secondTap = false; gestures.setIsLongpressEnabled(true) }
            }
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean { listener?.onTap(e.x, e.y); return true }

        override fun onLongPress(e: MotionEvent) {
            if (scaling || secondTap) return
            if (listener?.onLongPressAt(e.x, e.y) == true) {
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                return
            }
            inspecting = true
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            listener?.onInspect(e.x, e.y)
        }
    })

    private var scaling = false
    private var quickZooming = false
    private var secondTap = false
    private var qzX = 0f; private var qzY = 0f; private var qzLastY = 0f
    private val scaler = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean { scaling = true; twoFingerTap = false; return true }
        override fun onScale(d: ScaleGestureDetector): Boolean {
            if (lockCenter) zoomAround(width / 2f, height / 2f, zoom + ln(d.scaleFactor.toDouble()) / ln(2.0))
            else zoomAround(d.focusX, d.focusY, zoom + ln(d.scaleFactor.toDouble()) / ln(2.0))
            return true
        }
    }).apply { isQuickScaleEnabled = false }

    private var twoFingerTap = false
    private var twoFingerDownAt = 0L
    private var lastPanX = 0f; private var lastPanY = 0f

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { scaling = false; inspecting = false }
            MotionEvent.ACTION_POINTER_DOWN -> if (e.pointerCount == 2) {
                twoFingerTap = true; twoFingerDownAt = e.eventTime
                lastPanX = (e.getX(0) + e.getX(1)) / 2; lastPanY = (e.getY(0) + e.getY(1)) / 2
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (twoFingerTap && e.eventTime - twoFingerDownAt < 280 && !scaling) {
                    animateZoom(width / 2f, height / 2f, -1.0)
                }
                twoFingerTap = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (inspecting) listener?.onInspect(e.x, e.y)
                else if (e.pointerCount >= 2) {
                    // Two-finger pan alongside pinch.
                    val mx = (e.getX(0) + e.getX(1)) / 2; val my = (e.getY(0) + e.getY(1)) / 2
                    if (scaling && !lockCenter) {
                        val s = cam().scale
                        cx -= (mx - lastPanX) / s; cy -= (my - lastPanY) / s
                        publish()
                    }
                    if (kotlin.math.abs(mx - lastPanX) + kotlin.math.abs(my - lastPanY) > 12 * density) twoFingerTap = false
                    lastPanX = mx; lastPanY = my
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                inspecting = false
                if (e.actionMasked == MotionEvent.ACTION_CANCEL) { quickZooming = false; secondTap = false; gestures.setIsLongpressEnabled(true) }
            }
        }
        scaler.onTouchEvent(e)
        if (!scaling || e.pointerCount == 1) gestures.onTouchEvent(e)
        if (e.actionMasked == MotionEvent.ACTION_UP) scaling = false
        return true
    }

    companion object {
        const val MIN_ZOOM = 2.5
        const val MAX_ZOOM = 14.0
    }
}

/** Prefer 4x MSAA and a stencil buffer (for polygon fills); fall back step by step. */
private class MsaaChooser : GLSurfaceView.EGLConfigChooser {
    override fun chooseConfig(egl: EGL10, display: EGLDisplay): EGLConfig {
        val es3 = 0x40 // EGL_OPENGL_ES3_BIT_KHR
        fun pick(samples: Int, stencil: Int = 8): EGLConfig? {
            val attrs = intArrayOf(
                EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8, EGL10.EGL_BLUE_SIZE, 8, EGL10.EGL_ALPHA_SIZE, 8,
                EGL10.EGL_DEPTH_SIZE, 0, EGL10.EGL_STENCIL_SIZE, stencil, EGL10.EGL_RENDERABLE_TYPE, es3,
                EGL10.EGL_SAMPLE_BUFFERS, if (samples > 0) 1 else 0, EGL10.EGL_SAMPLES, samples,
                EGL10.EGL_NONE,
            )
            val n = IntArray(1)
            val cfgs = arrayOfNulls<EGLConfig>(1)
            return if (egl.eglChooseConfig(display, attrs, cfgs, 1, n) && n[0] > 0) cfgs[0] else null
        }
        return pick(4) ?: pick(0) ?: pick(4, 0) ?: pick(0, 0) ?: error("No EGL config")
    }
}
