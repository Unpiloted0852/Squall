package dev.squall.car

import android.Manifest
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Pane
import androidx.car.app.model.PaneTemplate
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.MapController
import androidx.car.app.navigation.model.MapWithContentTemplate
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import dev.squall.AppModel
import dev.squall.Clock
import dev.squall.R
import dev.squall.Units
import dev.squall.data.ProductKind
import dev.squall.data.Products
import dev.squall.map.Earth
import dev.squall.map.Site
import dev.squall.ui.compass
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private fun CarContext.icon(res: Int) = CarIcon.Builder(IconCompat.createWithResource(this, res)).build()

/**
 * The car's main screen: the radar map filling the display, a small panel with the radar, scan
 * time, lightning and any warning where you are, and big buttons for follow mode and picking a radar.
 */
class CarMapScreen(ctx: CarContext, private val session: SquallSession) : Screen(ctx) {
    private val vm: AppModel get() = session.vm
    private var map: CarMap? = null
    private var watch: Job? = null
    private val prefs = ctx.getSharedPreferences("squall", android.content.Context.MODE_PRIVATE)
    /**
     * How much of the panel shows: all of it, or one line with the scan's age. Android Auto
     * always draws some panel beside a map (an empty one shows a large "No items" box), so the
     * one-line card is as small as it gets.
     */
    private enum class Panel { FULL, AGE }
    /** Remembered between drives. */
    private var panel = if (prefs.getBoolean("carPanelHidden", false)) Panel.AGE else Panel.FULL
    private val collapsed get() = panel != Panel.FULL

    private fun setPanel(p: Panel) {
        panel = p
        prefs.edit().putBoolean("carPanelHidden", p == Panel.AGE).apply()
        applyFocus()
        invalidate()
    }

    /**
     * Where the map's focus sits: the middle of the screen with the panel folded, the middle of
     * the uncovered part beside it when unfolded. While following, your position goes there.
     */
    private fun applyFocus() {
        val m = map ?: return
        m.fullCentre = collapsed
        val l = vm.myLoc
        if (vm.follow && l != null) m.centreOn(l.first, l.second)
    }

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onCreate(owner: LifecycleOwner) = start()
            // Android Auto may start the app in the background as the car connects; a surface
            // callback registered then is never answered, so register again whenever we're shown.
            override fun onStart(owner: LifecycleOwner) {
                carContext.getCarService(AppManager::class.java).setSurfaceCallback(surfaces)
            }
            override fun onDestroy(owner: LifecycleOwner) {
                watch?.cancel()
                vm.tiles.onChange = null
                carContext.getCarService(AppManager::class.java).setSurfaceCallback(null)
                map?.release()
                map = null
            }
        })
    }

    /** The map needs the base map loaded; wait for it, then hand the host our surface callback. */
    /**
     * Registered with the host straight away, before the map exists: the host may hand over its
     * surface only once, so it is held here and passed on when the map is ready.
     */
    private val surfaces = object : androidx.car.app.SurfaceCallback {
        var container: androidx.car.app.SurfaceContainer? = null
        var visible: android.graphics.Rect? = null
        override fun onSurfaceAvailable(c: androidx.car.app.SurfaceContainer) { container = c; map?.onSurfaceAvailable(c) }
        override fun onSurfaceDestroyed(c: androidx.car.app.SurfaceContainer) { container = null; map?.onSurfaceDestroyed(c) }
        override fun onVisibleAreaChanged(r: android.graphics.Rect) { visible = r; map?.onVisibleAreaChanged(r) }
        override fun onStableAreaChanged(r: android.graphics.Rect) { map?.onStableAreaChanged(r) }
        override fun onScroll(dx: Float, dy: Float) { map?.onScroll(dx, dy) }
        override fun onFling(vx: Float, vy: Float) { map?.onFling(vx, vy) }
        override fun onScale(fx: Float, fy: Float, f: Float) { map?.onScale(fx, fy, f) }
        override fun onClick(x: Float, y: Float) { map?.onClick(x, y) }
        fun replay(m: CarMap) { container?.let(m::onSurfaceAvailable); visible?.let(m::onVisibleAreaChanged) }
    }

    private fun start() {
        carContext.getCarService(AppManager::class.java).setSurfaceCallback(surfaces)
        watch = lifecycleScope.launch {
            while (vm.base == null) delay(100)
            val m = CarMap(vm, vm.base!!).apply {
                onUserMove = { vm.setFollowing(false) }
                onSiteTap = { s -> vm.selectSite(s) }
            }
            map = m
            m.fullCentre = collapsed
            m.followTarget = { vm.myLoc?.takeIf { vm.follow } }
            // The folded banner sits top left and lets taps through; don't pick a radar beneath it.
            m.covered = { x, y, d -> panel == Panel.AGE && x < 250 * d && y < 105 * d }
            vm.tiles.onChange = { m.refreshMarks() } // already on the main thread
            vm.onFollow = { on -> if (on) session.startLocation() }
            surfaces.replay(m)
            m.update()
            invalidate()

            // The model is Compose state; outside Compose nothing announces changes, so look a few times a second.
            var drawKey: List<Any?> = emptyList()
            var textKey = ""
            var lastLoc: Pair<Double, Double>? = null
            var followCentred = false
            var lastNow = 0L
            while (isActive) {
                val k = listOf(vm.current?.key, vm.frames.size, vm.layers, vm.flashBuf, vm.alertShapes, vm.site, Units.dist, vm.viewTimeMs, vm.liveAz, vm.myLoc, vm.areaShapes, vm.stormLines, vm.storms, vm.reports, vm.now / 60_000)
                if (k != drawKey) { drawKey = k; m.update() }
                // Lightning fades with age and new strikes start thunder fronts: redraw each second,
                // as the phone does; the map keeps drawing smoothly while a front is expanding.
                if (vm.now != lastNow) { lastNow = vm.now; m.requestRender() }

                // Track up only while following; otherwise the map returns to north up.
                m.lookAhead = vm.follow && vm.trackUp
                m.turnTo(if (vm.follow && vm.trackUp) vm.heading ?: 0.0 else 0.0)

                if (vm.follow) {
                    val l = vm.myLoc
                    if (l != null && (l != lastLoc || !followCentred)) {
                        // The first fix after turning follow on also zooms in to a useful scale.
                        m.centreOn(l.first, l.second, if (followCentred) null else maxOf(m.zoom, 7.5))
                        followCentred = true
                    }
                    lastLoc = l
                } else followCentred = false

                val t = panelKey()
                if (t != textKey) { textKey = t; invalidate() }
                delay(250)
            }
        }
    }

    private fun ageText(ms: Long): String {
        val min = ((System.currentTimeMillis() - ms) / 60_000).coerceAtLeast(0)
        return if (min < 1) "just now" else if (min < 60) "${min}m ago" else "${min / 60}h ${min % 60}m ago"
    }

    private fun lightningText(): String? {
        if (!vm.layers.lightning) return null
        val n = vm.nearest ?: return if (vm.myLoc != null && vm.lightningAt > 0) "No lightning within ${Units.dist(80.0)}" else null
        val min = n.ageMs / 60_000
        return "Lightning ${Units.dist(n.distKm)} ${compass(n.bearing)}, " + (if (min < 1) "just now" else "$min min ago")
    }

    private fun warningHere(): String? = vm.myLoc?.let { (la, lo) -> vm.alertAt(la, lo)?.event }

    private fun panelKey(): String {
        val f = vm.current
        return listOf(vm.site?.icao, vm.product.short, vm.tilt, f?.timeMs?.let { Clock.time(it) + ageText(it) }, vm.loading, vm.error,
            lightningText(), warningHere(), vm.follow, vm.trackUp, Clock.zone, Clock.use24, panel).joinToString("|")
    }

    private fun mapController() = MapController.Builder()
        .setMapActionStrip(
            ActionStrip.Builder()
                .addAction(Action.PAN)
                // Your location, above the zoom buttons: one tap starts (or stops) follow mode.
                .addAction(
                    Action.Builder()
                        // Off: crosshair. Following north up: teal crosshair. Track up: teal arrow.
                        .setIcon(
                            CarIcon.Builder(IconCompat.createWithResource(carContext, if (vm.follow && vm.trackUp) R.drawable.car_following else R.drawable.car_follow))
                                .apply { if (vm.follow) setTint(CarColor.createCustom(0xFF2DD4BF.toInt(), 0xFF2DD4BF.toInt())) }
                                .build(),
                        )
                        .setOnClickListener { locationButton() }.build(),
                )
                .addAction(Action.Builder().setIcon(carContext.icon(R.drawable.car_zoom_in)).setOnClickListener { map?.zoomBy(1.0) }.build())
                .addAction(Action.Builder().setIcon(carContext.icon(R.drawable.car_zoom_out)).setOnClickListener { map?.zoomBy(-1.0) }.build())
                .build(),
        )
        .setPanModeListener { }
        .build()

    private fun productStrip(): ActionStrip {
        // Reflectivity and velocity are the two worth having while driving; one button flips between them.
        val next = if (vm.product.kind == ProductKind.REF) Products.VEL else Products.REF
        return ActionStrip.Builder()
            .addAction(Action.Builder().setTitle(next.short).setOnClickListener { vm.selectProduct(next); invalidate() }.build())
            .addAction(
                Action.Builder().setIcon(carContext.icon(if (panel == Panel.FULL) R.drawable.car_hide else R.drawable.car_menu))
                    .setOnClickListener { setPanel(if (panel == Panel.FULL) Panel.AGE else Panel.FULL) }.build(),
            )
            .build()
    }

    /** Folded panel: just the radar and how old its scan is; tap it to unfold. */
    /**
     * Folded: the smallest content the host allows, a message card holding just the radar and
     * the scan's age, centred. The card can't be tapped; ☰ in the corner unfolds the panel.
     */
    private fun collapsedTemplate(): Template {
        val f = vm.current
        val text = if (f != null) "${vm.site?.icao ?: ""} · ${ageText(f.timeMs)}".trimStart(' ', '·') else vm.error ?: "Loading"
        return MapWithContentTemplate.Builder()
            .setContentTemplate(MessageTemplate.Builder(text).build())
            .setMapController(mapController())
            .setActionStrip(productStrip())
            .build()
    }

    override fun onGetTemplate(): Template {
        if (panel == Panel.AGE) return collapsedTemplate()
        val site = vm.site
        val f = vm.current
        val pane = Pane.Builder()
        if (site == null || (f == null && vm.error == null)) pane.setLoading(true)
        else {
            // One row with up to two lines under it: separate rows each get a lot of padding, which
            // pushed the lightning line out of sight on smaller car screens.
            val row = Row.Builder().setTitle(if (f != null) "${Clock.time(f.timeMs)} · ${ageText(f.timeMs)}" else vm.error ?: "Loading")
            warningHere()?.let { row.addText("$it at your location") }
            lightningText()?.let { row.addText(it) }
            pane.addRow(row.build())
        }
        pane.addAction(
            Action.Builder().setTitle("Radars").setIcon(carContext.icon(R.drawable.car_radar))
                .setOnClickListener { map?.let { screenManager.push(SitesScreen(carContext, session, it)) } }.build(),
        )
        pane.addAction(
            Action.Builder()
                .setTitle(if (vm.follow) "Following" else "Follow me")
                .setIcon(carContext.icon(if (vm.follow) R.drawable.car_following else R.drawable.car_follow))
                .apply { if (vm.follow) setBackgroundColor(CarColor.createCustom(0xFF2DD4BF.toInt(), 0xFF2DD4BF.toInt())) }
                .setOnClickListener { toggleFollow() }.build(),
        )
        val title = if (site == null) "Squall Radar" else "${site.icao} · ${vm.product.name}"
        return MapWithContentTemplate.Builder()
            .setContentTemplate(PaneTemplate.Builder(pane.build()).setHeader(
                Header.Builder().setTitle(title)
                    .addEndHeaderAction(Action.Builder().setIcon(carContext.icon(R.drawable.car_hide)).setOnClickListener { setPanel(Panel.AGE) }.build())
                    .build(),
            ).build())
            .setMapController(mapController())
            .setActionStrip(productStrip())
            .build()
    }

    /** First tap follows you, north up; after that each tap switches between north up and track up. */
    private fun locationButton() {
        if (!vm.follow) { toggleFollow(); return }
        vm.trackUp = !vm.trackUp
        if (vm.trackUp && vm.heading == null) CarToast.makeText(carContext, "Track up: the map turns once you're moving", CarToast.LENGTH_SHORT).show()
        invalidate()
    }

    private fun toggleFollow() {
        if (vm.follow) { vm.setFollowing(false); invalidate(); return }
        if (!session.hasLocation()) {
            carContext.requestPermissions(listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)) { granted, _ ->
                if (granted.isNotEmpty()) { session.startLocation(); vm.setFollowing(true); invalidate() }
                else CarToast.makeText(carContext, "Location access is needed to follow you", CarToast.LENGTH_LONG).show()
            }
            return
        }
        session.startLocation()
        vm.setFollowing(true)
        invalidate()
    }
}

/** Radars nearest to you (or to the map, without a location fix), with the map still showing. */
class SitesScreen(ctx: CarContext, private val session: SquallSession, private val map: CarMap) : Screen(ctx) {
    override fun onGetTemplate(): Template {
        val vm = session.vm
        val base = vm.base
        val limit = runCatching {
            carContext.getCarService(ConstraintManager::class.java).getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
        }.getOrDefault(6).coerceIn(4, 12)
        val (la, lo) = vm.myLoc ?: vm.site?.let { it.lat to it.lon } ?: (38.0 to -97.0)
        val list = ItemList.Builder()
        val near = base?.sites.orEmpty().sortedBy { Earth.distanceKm(la, lo, it.lat, it.lon) }.take(limit)
        for (s in near) {
            val d = Earth.distanceKm(la, lo, s.lat, s.lon)
            val where = if (d < 2) "Here" else "${Units.dist(d)} ${compass(Earth.bearingDeg(la, lo, s.lat, s.lon))}"
            list.addItem(
                Row.Builder()
                    .setTitle("${s.icao}  ${s.name}, ${s.state}")
                    .addText(listOfNotNull(where, "TDWR".takeIf { s.tdwr }, "Selected".takeIf { s.icao == vm.site?.icao }).joinToString(" · "))
                    .setOnClickListener { pick(s) }
                    .build(),
            )
        }
        val header = Header.Builder().setTitle(if (vm.myLoc != null) "Radars near you" else "Radars nearby").setStartHeaderAction(Action.BACK).build()
        val content = ListTemplate.Builder().apply { if (base == null) setLoading(true) else setSingleList(list.build()) }.setHeader(header).build()
        return MapWithContentTemplate.Builder().setContentTemplate(content).build()
    }

    private fun pick(s: Site) {
        val vm = session.vm
        vm.selectSite(s)
        if (!vm.follow) map.centreOn(s.lat, s.lon)
        screenManager.pop()
    }
}

