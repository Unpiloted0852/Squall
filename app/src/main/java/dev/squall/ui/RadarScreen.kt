package dev.squall.ui

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.ui.text.withStyle
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.activity.compose.BackHandler
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.squall.AppModel
import dev.squall.data.Alert
import dev.squall.data.ProductKind
import dev.squall.data.Products
import dev.squall.data.international
import dev.squall.data.network
import dev.squall.data.RadarFrame
import dev.squall.gl.MapGLView
import dev.squall.gl.MapListener
import dev.squall.map.Cam
import dev.squall.map.Earth
import dev.squall.map.LabelKind
import dev.squall.map.Merc
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

val Panel = Color(0xE60E1319)
val PanelLine = Color(0x26FFFFFF)
val Accent = Color(0xFF2DD4BF)
val TextDim = Color(0xFF9AA4B2)

enum class Sheet { NONE, PRODUCTS, SITES, LAYERS }

/** Map tools: a fixed centre crosshair that reads values, or a ruler from a start point to the centre. */
enum class Tool { NONE, INSPECT, MEASURE }

@Composable
fun RadarScreen(vm: AppModel, onLocate: () -> Unit) {
    val base = vm.base
    if (base == null) {
        Box(Modifier.fillMaxSize().background(Color.Black), Alignment.Center) { CircularProgressIndicator(color = Accent) }
        return
    }
    var sheet by remember { mutableStateOf(Sheet.NONE) }
    var alertShown by remember { mutableStateOf<Alert?>(null) }
    var stationInfo by remember { mutableStateOf<dev.squall.map.Site?>(null) }
    var inspect by remember { mutableStateOf<Offset?>(null) }
    var tool by remember { mutableStateOf(Tool.NONE) }
    var measureFrom by remember { mutableStateOf<Pair<Double, Double>?>(null) }
    val hits = remember { SiteHits() }
    val stormHits = remember { StormHits() }
    var stormShown by remember { mutableStateOf<Any?>(null) }
    var trackSel by remember { mutableStateOf<String?>(null) }
    var areaShown by remember { mutableStateOf<dev.squall.data.MapArea?>(null) }
    /** Height of the open warning or area sheet's content, in px; 0 when none is open. */
    var sheetPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current.density
    val frame = vm.current
    /** Split view's right-hand frame; null when split view is off. */
    val frame2 = vm.current2

    var mapView by remember { mutableStateOf<MapGLView?>(null) }
    var fullscreen by remember { mutableStateOf(false) }
    var hint by remember { mutableStateOf<String?>(null) }
    var hintSeq by remember { mutableIntStateOf(0) }
    fun showHint(t: String) { hint = t; hintSeq++ }
    LaunchedEffect(hintSeq) { if (hint != null) { delay(1800); hint = null } }

    // Full screen hides the system bars and everything but the map; double-tap or Back leaves it.
    val view = LocalView.current
    LaunchedEffect(fullscreen) {
        val win = (view.context as? android.app.Activity)?.window ?: return@LaunchedEffect
        val ctl = WindowCompat.getInsetsController(win, view)
        if (fullscreen) {
            ctl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            ctl.hide(WindowInsetsCompat.Type.systemBars())
        } else ctl.show(WindowInsetsCompat.Type.systemBars())
    }
    BackHandler(fullscreen) { fullscreen = false }
    // Starting an update brings the radar screen forward, where its download card shows.
    val updating = dev.squall.Updater.progress != null
    LaunchedEffect(updating) {
        if (updating) {
            sheet = Sheet.NONE; alertShown = null; areaShown = null; stormShown = null; stationInfo = null
        }
    }

    // Measured, not read from the configuration: this activity handles rotation itself.
    var rootSize by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    Box(Modifier.fillMaxSize().onSizeChanged { rootSize = it }.background(if (vm.layers.oled) Color.Black else Color(0xFF0B0F14))) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                val saved = vm.savedCamera()
                val s = vm.site
                val init = when {
                    saved != null -> Cam(Merc.x(saved.second), Merc.y(saved.first), saved.third, 1, 1, density)
                    s != null -> Cam(s.wx, s.wy, 6.3, 1, 1, density)
                    else -> Cam(Merc.x(-97.0), Merc.y(38.0), 3.6, 1, 1, density)
                }
                MapGLView(ctx, base, vm.tiles, init).also { v ->
                    vm.tiles.onChange = { v.requestRender(); vm.tilesVersion = vm.tiles.version }
                    v.listener = object : MapListener {
                        override fun onCamera(cam: Cam) { vm.cam = cam }
                        override fun onTap(x: Float, y: Float) {
                            val c = vm.cam ?: return
                            if (tool == Tool.MEASURE) {
                                // Snap to your location or the radar when the tap is anywhere near them.
                                val snap = 48 * density
                                fun near(la: Double, lo: Double) = kotlin.math.hypot(c.toScreenX(Merc.x(lo)) - x, c.toScreenY(Merc.y(la)) - y)
                                val cands = listOfNotNull(vm.myLoc, vm.site?.let { it.lat to it.lon })
                                    .map { it to near(it.first, it.second) }.filter { it.second <= snap }
                                measureFrom = cands.minByOrNull { it.second }?.first ?: (Merc.lat(c.toWorldY(y)) to Merc.lon(c.toWorldX(x)))
                                return
                            }
                            if (inspect != null) { inspect = null; return }
                            hits.list.firstOrNull { it.first.contains(x, y) }?.let { vm.selectSite(it.second); return }
                            // Markers drawn last sit on top, so they win the tap.
                            stormHits.list.lastOrNull { it.first.contains(x, y) }?.let { (_, what) ->
                                // A track's first tap shows its forecast times; tapping it again opens the details.
                                if (what is dev.squall.data.StormCell && what.id != trackSel && vm.layers.stormTracks) {
                                    trackSel = what.id; showHint("Tap again for storm details")
                                } else stormShown = what
                                return
                            }
                            trackSel = null
                            val lat = Merc.lat(c.toWorldY(y)); val lon = Merc.lon(c.toWorldX(x))
                            if (vm.layers.warnings) vm.alertAt(lat, lon)?.let { alertShown = it; return }
                            if (vm.layers.watches) vm.watchAt(lat, lon)?.let { areaShown = it; return }
                            if (vm.layers.outlook) vm.outlookAt(lat, lon)?.let { areaShown = it; return }
                        }
                        override fun onInspect(x: Float, y: Float) {
                            // Just above the finger on the screen, whichever way the map is turned.
                            val (sx, sy) = v.toScreen(x, y)
                            inspect = v.toLayout(sx, sy - 56 * density).let { Offset(it.first, it.second) }
                        }
                        override fun onLongPressAt(x: Float, y: Float): Boolean {
                            if (tool != Tool.NONE) return false
                            val s = hits.list.firstOrNull { it.first.contains(x, y) }?.second ?: return false
                            stationInfo = s
                            return true
                        }
                        override fun onUserPan() { vm.setFollowing(false) }
                        override fun onDoubleTap(x: Float, y: Float) {
                            fullscreen = !fullscreen
                            if (fullscreen) showHint("Double-tap to exit full screen")
                        }
                    }
                    mapView = v
                }
            },
            onRelease = { it.onPause() },
        )

        // Feed the renderer whenever its inputs change.
        val mv = mapView
        // The divider follows the finger: hand each step straight to the renderer.
        LaunchedEffect(mv) {
            mv ?: return@LaunchedEffect
            snapshotFlow { vm.splitAt }.collect { mv.renderer.splitAt = it; mv.requestRender() }
        }
        LaunchedEffect(mv, frame, frame2, vm.frames, vm.frames2, vm.layers, vm.flashBuf, vm.alertShapes, vm.site, dev.squall.Units.dist, vm.areaShapes, vm.stormLines, vm.viewTimeMs) {
            mv ?: return@LaunchedEffect
            mv.renderer.frame = frame
            mv.renderer.frame2 = frame2
            mv.renderer.keepKeys = (vm.frames.map { it.key } + vm.frames2.map { it.key }).toSet()
            mv.renderer.layers = vm.layers
            mv.renderer.flashes = vm.flashBuf
            mv.renderer.flashTimeMs = vm.viewTimeMs
            mv.renderer.alerts = vm.alertShapes
            mv.renderer.areas = vm.areaShapes
            // Storm tracks belong to the newest scan; a past frame would not line up with them.
            mv.renderer.stormLines = if (vm.layers.stormTracks && vm.viewTimeMs == null) vm.stormLines else emptyList()
            mv.renderer.ringCenter = vm.site?.takeIf { !vm.composite }?.let { it.lat to it.lon }
            mv.renderer.ringStepKm = 50.0 / dev.squall.Units.dist.perKm
            // The edge of the data actually received for this radar, product and tilt.
            mv.renderer.rangeCircle = frame?.takeIf { vm.layers.siteMode > 0 && it.maxRangeKm > 0 }?.let { Triple(it.lat, it.lon, it.maxRangeKm.toDouble()) }
            mv.requestRender()
            mv.animateIfNeeded()
        }
        // The warning, watch or outlook open in a sheet gets a bold outline on the map.
        // While its sheet is open the area is framed in the map above the sheet; closing the sheet
        // goes back to the earlier view unless the map was moved in between.
        var viewBefore by remember { mutableStateOf<Cam?>(null) }
        var viewFramed by remember { mutableStateOf<Cam?>(null) }
        val navBottom = WindowInsets.navigationBars.getBottom(LocalDensity.current)
        LaunchedEffect(mv, alertShown, areaShown) {
            mv ?: return@LaunchedEffect
            val a = alertShown; val w = areaShown
            mv.renderer.highlight = when {
                a != null -> vm.highlightOf(a.rings, a.argb)
                w != null -> vm.highlightOf(w.rings, w.fill)
                else -> null
            }
            mv.requestRender()
            if (a == null && w == null) {
                sheetPx = 0
                val c = vm.cam ?: return@LaunchedEffect
                val before = viewBefore; val framed = viewFramed
                viewBefore = null; viewFramed = null
                if (before != null && framed != null && !vm.follow && sameView(c, framed)) {
                    mv.setCamera(Merc.lat(before.cy), Merc.lon(before.cx), before.zoom, true)
                }
            }
        }
        // Portrait: framed above the bottom sheet once it has measured itself, and again if its height
        // changes (text loading in). Landscape: framed in the map beside the side panel.
        val sideW = sidePanelWidth(rootSize, density)
        LaunchedEffect(mv, alertShown, areaShown, sheetPx, sideW) {
            mv ?: return@LaunchedEffect
            val rings = alertShown?.rings ?: areaShown?.rings ?: return@LaunchedEffect
            if (vm.follow) return@LaunchedEffect
            if (sideW == null && sheetPx <= 0) return@LaunchedEffect
            delay(120)
            val c = vm.cam ?: return@LaunchedEffect
            val d = density
            val target = if (sideW != null) {
                // Clear of the panel on the left and the map buttons on the right.
                frameIn(c, rings, d, sideW.value * d + 16 * d, 20 * d, c.width - 78 * d, c.height - 16 * d)
            } else {
                // The sheet's drag handle sits above its content, and the sheet clears the navigation bar.
                val sheetTop = c.height - sheetPx - 48 * d - navBottom
                frameIn(c, rings, d, 20 * d, 160 * d, c.width - 20 * d, sheetTop - 14 * d)
            } ?: return@LaunchedEffect
            if (viewBefore == null) viewBefore = c
            mv.setCamera(Merc.lat(target.cy), Merc.lon(target.cx), target.zoom, true)
            delay(500)
            viewFramed = vm.cam
        }
        // Lightning ages with time even when nothing else changes.
        LaunchedEffect(mv, vm.now) { mv?.requestRender(); mv?.animateIfNeeded() }
        LaunchedEffect(mv, tool, measureFrom) {
            mv?.renderer?.measureFrom = if (tool == Tool.MEASURE) measureFrom else null
            mv?.requestRender()
        }
        LaunchedEffect(mv, vm.follow) { mv?.lockCenter = vm.follow }
        // Track up turns the map with the GPS course while following; otherwise north is up.
        LaunchedEffect(mv, vm.follow, vm.trackUp, vm.heading) {
            mv?.turnTo(if (vm.follow && vm.trackUp) vm.heading ?: 0.0 else 0.0)
        }
        var followCentred by remember { mutableStateOf(false) }
        LaunchedEffect(mv, vm.myLoc, vm.follow) {
            val l = vm.myLoc
            if (!vm.follow) { followCentred = false; return@LaunchedEffect }
            if (l == null || mv == null) return@LaunchedEffect
            // The first fix after turning follow on also zooms in to a useful scale.
            mv.setCamera(l.first, l.second, if (followCentred) null else maxOf(vm.cam?.zoom ?: 7.0, 7.0), true)
            followCentred = true
        }
        // Opened from the widget: show its place on the radar nearest it, as the widget does.
        LaunchedEffect(mv, vm.focusRequest, vm.base) {
            val f = vm.focusRequest ?: return@LaunchedEffect
            if (mv == null || vm.base == null) return@LaunchedEffect
            vm.focusRequest = null
            vm.setFollowing(false)
            vm.nearestSite(f.first, f.second)?.let { if (it != vm.site || vm.composite) vm.selectSite(it) }
            mv.setCamera(f.first, f.second, 7.6, true)
        }
        LaunchedEffect(Unit) { snapshotFlow { vm.cam }.collect { c -> if (c != null) vm.saveCamera(c) } }
        // The composite unpacks the part of the mosaic around the view; follow the view once it settles.
        LaunchedEffect(vm.composite) {
            if (vm.composite) snapshotFlow { vm.cam }.collectLatest { c -> if (c != null) { delay(350); vm.compositeView(c) } }
        }

        val cam = vm.cam
        if (cam != null) {
            val sweepLine = frame?.takeIf { it.key.startsWith("live-") && vm.now - it.timeMs < 30_000 }?.let { f -> vm.liveAz?.let { Triple(f.lat to f.lon, it, f.maxRangeKm) } }
            val ly = vm.layers
            val labels = remember(cam, vm.tilesVersion, ly) {
                vm.tiles.labels(cam).filter {
                    when (it.kind) {
                        LabelKind.AIRPORT -> ly.airports
                        LabelKind.SHIELD -> ly.roadLevel > 0
                        else -> ly.cities
                    }
                }
            }
            val minute = vm.now / 60_000
            val severe = remember(vm.storms, vm.reports, ly, vm.viewTimeMs, minute, trackSel) {
                SevereMarks(
                    storms = vm.storms?.takeIf { vm.viewTimeMs == null },
                    tracks = ly.stormTracks, markers = ly.stormMarkers,
                    reports = if (ly.reports) vm.reports else emptyList(),
                    untilMs = vm.viewTimeMs, nowMs = vm.now, hits = stormHits, selectedId = trackSel,
                )
            }
            val centre = Offset(cam.width / 2f, cam.height / 2f)
            // The crosshair is drawn on the screen; the points above are on the (unturned) layout.
            fun onScreen(p: Offset?) = p?.let { o -> mapView?.toScreen(o.x, o.y)?.let { Offset(it.first, it.second) } ?: o }
            val probe = if (tool != Tool.NONE) centre else inspect
            val probeFrame = probe?.let { frameAtScreen(frame, frame2, vm.splitAt, cam, onScreen(it)!!.x) } ?: frame
            MapOverlay(
                base, cam, vm.site, vm.myLoc, ly.cities, ly.siteMode, onScreen(probe), hits,
                Modifier.fillMaxSize(), sweepLine, labels, ly.tdwr,
                radarAt = vm.site?.takeIf { probeFrame?.product?.kind == ProductKind.VEL && tool != Tool.MEASURE && (tool == Tool.INSPECT || inspect != null) }
                    ?.let { onScreen(Offset(cam.toScreenX(it.wx), cam.toScreenY(it.wy))) },
                radarSpeed = probe?.let { p -> probeFrame?.let { velocityAt(it, cam, p) } },
                roadAlpha = ly.roadOpacity,
                severe = severe,
                down = vm.downSites,
            ) { m ->
                mapView?.let { it.renderer.marks = m; it.requestRender() }
            }
        }

        // Split view's divider line, under the panels; its handle goes over them (below).
        if (vm.splitActive && rootSize.width > 0) SplitLine(vm, rootSize.width)

        @Composable fun ToolCards() {
            val point = if (tool == Tool.INSPECT && cam != null) Offset(cam.width / 2f, cam.height / 2f) else inspect
            // Hidden while a warning or area sheet is open, so the framed area above the sheet stays clear.
            AnimatedVisibility(tool != Tool.MEASURE && point != null && cam != null && alertShown == null && areaShown == null, enter = fadeIn(), exit = fadeOut()) {
                if (point != null && cam != null) InspectorCard(vm, frameAtScreen(frame, frame2, vm.splitAt, cam, mapView?.toScreen(point.x, point.y)?.first ?: point.x), cam, point, onHazard = { h ->
                    when (h) { is Alert -> alertShown = h; is dev.squall.data.MapArea -> areaShown = h }
                }) { inspect = null; tool = Tool.NONE }
            }
            AnimatedVisibility(tool == Tool.MEASURE && cam != null, enter = fadeIn(), exit = fadeOut()) {
                if (cam != null) MeasureCard(measureFrom, cam, frame, vm.site) { tool = Tool.NONE }
            }
        }
        @Composable fun MapButtons() {
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val mode = vm.layers.siteMode
                RoundButton(
                    when (mode) { 2 -> Icons.Default.CellTower; 1 -> Icons.Default.Adjust; else -> Icons.Default.VisibilityOff },
                    "Radar sites",
                ) {
                    val next = when (mode) { 2 -> 1; 1 -> 0; else -> 2 }
                    vm.updateLayers(vm.layers.copy(siteMode = next))
                    showHint(when (next) { 2 -> "All radar sites"; 1 -> "Selected radar only"; else -> "Radar sites hidden" })
                }
                RoundButton(Icons.Default.Colorize, "Inspect", active = tool == Tool.INSPECT) {
                    inspect = null
                    tool = if (tool == Tool.INSPECT) Tool.NONE else Tool.INSPECT
                }
                RoundButton(Icons.Default.Straighten, "Measure", active = tool == Tool.MEASURE) {
                    inspect = null
                    if (tool == Tool.MEASURE) tool = Tool.NONE else {
                        tool = Tool.MEASURE
                        measureFrom = vm.myLoc ?: vm.cam?.let { it.lat to it.lon }
                    }
                }
                // Off: crosshair. Following north up: lit crosshair. Track up: lit arrow.
                // The first tap follows you; after that each tap switches north up / track up.
                // Moving the map by hand stops following.
                RoundButton(
                    if (vm.follow && vm.trackUp) Icons.Default.Navigation else Icons.Default.MyLocation,
                    if (!vm.follow) "Follow my location" else if (vm.trackUp) "Track up; tap for north up" else "North up; tap for track up",
                    active = vm.follow,
                ) {
                    if (!vm.follow) {
                        onLocate()
                        vm.pickNearestRadar()
                        vm.setFollowing(true)
                    } else {
                        vm.trackUp = !vm.trackUp
                        showHint(if (!vm.trackUp) "North up" else if (vm.heading == null) "Track up: the map turns once you're moving" else "Track up")
                    }
                }
            }
        }
        @Composable fun BottomPanels() {
            if (!fullscreen) {
            Spacer(Modifier.height(8.dp))
            // Right above the panels, at the top of the bottom stack.
            LocalRadarChip(vm, cam) { s -> vm.selectSite(s) }
            if (vm.displayFrames.size > 1) { Timeline(vm); Spacer(Modifier.height(6.dp)) }
            val p2 = vm.splitProduct
            if (vm.splitActive && p2 != null) {
                // One scale under each side of the divider.
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Legend(vm.product, frame, Modifier.weight(1f), title = vm.product.short)
                    Legend(p2, frame2, Modifier.weight(1f), title = p2.short)
                }
            } else Legend(vm.product, frame)
            Spacer(Modifier.height(6.dp))
            Toolbar(vm, onSites = { sheet = Sheet.SITES }, onProducts = { sheet = Sheet.PRODUCTS }, onLayers = { sheet = Sheet.LAYERS }) {
                vm.site?.let { vm.setFollowing(false); mapView?.setCamera(it.lat, it.lon, 6.3, true) }
            }
            }
        }

        // Landscape: a column of panels at portrait width on the left, the round buttons bottom right,
        // the inspector top right, so the map keeps the middle of the screen.
        val landscape = rootSize.width > rootSize.height
        val panelMod = if (landscape) Modifier.widthIn(max = 420.dp) else Modifier.fillMaxWidth()
        val sideInsets = Modifier.windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
        // In landscape a warning or area opens as a panel over the left-hand controls; they step aside for it.
        val sideOpen = landscape && (alertShown != null || areaShown != null)

        if (!sideOpen) Column(Modifier.then(sideInsets).then(panelMod).statusBarsPadding().padding(horizontal = 10.dp, vertical = 6.dp)) {
            if (!fullscreen) {
            StatusBar(vm, frame, onSite = { sheet = Sheet.SITES }, onProduct = { sheet = Sheet.PRODUCTS })
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f)) {
                    // Outside the lightning mappers' view the flash count means nothing; just say so.
                    val lightningHere = cam?.let { dev.squall.data.Glm.covers(it.lat, it.lon) || dev.squall.data.Mtg.covers(it.lat, it.lon) } ?: true
                    if (lightningHere) LightningChip(vm) else if (vm.layers.lightning) NoLightningChip()
                    vm.error?.let { ErrorChip(it) { vm.refresh() } }
                    if (vm.splitActive) vm.error2?.let { ErrorChip(it) { vm.refresh() } }
                }
            }
            }
            if (!landscape) ToolCards()
        }
        if (landscape) Column(Modifier.align(Alignment.TopEnd).then(sideInsets).widthIn(max = 400.dp).statusBarsPadding().padding(horizontal = 10.dp, vertical = 6.dp)) { ToolCards() }

        val credit = vm.site?.takeIf { it.international }?.let { " · Radar: ${it.network.credit}" } ?: ""
        if (landscape) {
            if (!sideOpen) Column(Modifier.align(Alignment.BottomStart).then(sideInsets).then(panelMod).navigationBarsPadding().padding(horizontal = 10.dp, vertical = 8.dp)) {
                Text("© OpenStreetMap$credit", color = Color(0x80B0B8C4), fontSize = 9.sp, modifier = Modifier.padding(start = 2.dp))
                BottomPanels()
            }
            if (!fullscreen) Column(Modifier.align(Alignment.BottomEnd).then(sideInsets).navigationBarsPadding().padding(horizontal = 10.dp, vertical = 8.dp)) { MapButtons() }
        } else {
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding().padding(horizontal = 10.dp, vertical = 8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.Bottom) {
                    Text("© OpenStreetMap$credit", color = Color(0x80B0B8C4), fontSize = 9.sp, modifier = Modifier.weight(1f).padding(start = 2.dp))
                    if (!fullscreen) MapButtons()
                }
                BottomPanels()
            }
        }

        // Over the panels, so the handle can be reached wherever the line is (in landscape it can sit under the left-hand panels).
        if (vm.splitActive && rootSize.width > 0) SplitHandle(vm, rootSize.width, frame, frame2, onPick = { sheet = Sheet.PRODUCTS })

        AnimatedVisibility(hint != null, Modifier.align(Alignment.Center), enter = fadeIn(), exit = fadeOut()) {
            Text(
                hint ?: "", color = Color.White, fontSize = 13.sp,
                modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(Color(0xCC10151C)).padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }

        when (sheet) {
            Sheet.PRODUCTS -> ProductSheet(vm) { sheet = Sheet.NONE }
            Sheet.SITES -> SiteSheet(vm, onPick = { s ->
                vm.selectSite(s); sheet = Sheet.NONE
                vm.setFollowing(false)
                mapView?.setCamera(s.lat, s.lon, maxOf(vm.cam?.zoom ?: 6.3, 6.0), true)
            }) { sheet = Sheet.NONE }
            Sheet.LAYERS -> LayerSheet(vm) { sheet = Sheet.NONE }
            Sheet.NONE -> {}
        }
        alertShown?.let { AlertSheet(it, onHeight = { h -> sheetPx = h }, side = sideW) { alertShown = null } }
        areaShown?.let { AreaSheet(it, onHeight = { h -> sheetPx = h }, side = sideW) { areaShown = null } }
        stormShown?.let { StormSheet(vm, it) { stormShown = null } }
        stationInfo?.let { s -> StationSheet(vm, s, onSelect = { vm.selectSite(s); stationInfo = null }) { stationInfo = null } }
    }
}

// ---------------------------------------------------------------- status

/** NEXRAD scan patterns used in clear air (no precipitation). */
private val CLEAR_AIR_VCPS = setOf(31, 32, 35)

private val zFmt =SimpleDateFormat("HH:mm'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }

fun ageText(ms: Long): String {
    val m = ms / 60_000
    return when {
        ms < 60_000 -> "${(ms / 1000).coerceAtLeast(0)}s ago"
        m < 60 -> "${m}m ago"
        else -> "${m / 60}h ${m % 60}m ago"
    }
}

@Composable
private fun StatusBar(vm: AppModel, frame: RadarFrame?, onSite: () -> Unit, onProduct: () -> Unit) {
    val site = vm.site
    Column(
        Modifier.fillMaxWidth().blockMap().clip(RoundedCornerShape(14.dp)).background(Panel)
            .border(1.dp, PanelLine, RoundedCornerShape(14.dp))
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.clickable(onClick = onSite).padding(end = 10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (vm.composite) vm.compSource?.region ?: "COMP" else site?.icao ?: "—", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp, fontFamily = FontFamily.Monospace)
                    Icon(Icons.Default.ArrowDropDown, null, tint = TextDim, modifier = Modifier.size(18.dp))
                }
                Text(if (vm.composite) "All radars" else site?.label ?: "", color = TextDim, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 130.dp))
            }
            Box(Modifier.width(1.dp).height(30.dp).background(PanelLine))
            Column(Modifier.weight(1f).clickable(onClick = onProduct).padding(start = 10.dp)) {
                val tiltTxt = if (vm.product.tilted) frame?.let { " %.1f°".format(it.elevation) } ?: "" else ""
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val p2 = vm.splitProduct?.takeIf { vm.splitActive }
                    Text(if (vm.composite) "Composite reflectivity" else if (p2 != null) "${vm.product.short} | ${p2.short}$tiltTxt" else vm.product.name + tiltTxt, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    // Clear-air scans are slow and revisit each tilt only every 7–10 minutes.
                    if (!vm.composite && frame != null && frame.vcp in CLEAR_AIR_VCPS) {
                        Spacer(Modifier.width(6.dp))
                        Text("Clear air mode", color = TextDim, fontSize = 9.5.sp, maxLines = 1, softWrap = false,
                            modifier = Modifier.clip(RoundedCornerShape(4.dp)).border(1.dp, PanelLine, RoundedCornerShape(4.dp)).padding(horizontal = 4.dp, vertical = 1.dp))
                    }
                }
                if (frame != null) {
                    val age = vm.now - frame.timeMs
                    val col = when { age < 6 * 60_000 -> Color(0xFF3DDC84); age < 12 * 60_000 -> Color(0xFFFFC53D); else -> Color(0xFFFF5C5C) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (frame.key.startsWith("live-")) {
                            Text("LIVE", color = Color.White, fontSize = 9.5.sp, fontWeight = FontWeight.Bold,
                                modifier = Modifier.clip(RoundedCornerShape(4.dp)).background(Color(0xFFE0362C)).padding(horizontal = 4.dp, vertical = 1.dp))
                        } else Box(Modifier.size(7.dp).clip(CircleShape).background(col))
                        Spacer(Modifier.width(5.dp))
                        Text(
                            "${dev.squall.Clock.time(frame.timeMs)}${if (dev.squall.Clock.zone != dev.squall.Clock.Zone.UTC) " · " + zFmt.format(Date(frame.timeMs)) else ""} · ${ageText(age)}",
                            color = TextDim, fontSize = 11.sp, fontFamily = FontFamily.Monospace, maxLines = 1,
                        )
                    }
                } else Text(if (vm.loading) "Loading…" else "No data", color = TextDim, fontSize = 11.sp)
            }
            if (frame != null && frame.vcp > 0) {
                Text("VCP\n${frame.vcp}", color = TextDim, fontSize = 10.sp, lineHeight = 11.sp, fontFamily = FontFamily.Monospace)
            }
        }
        if (vm.loading || (vm.splitActive && vm.loading2)) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = Accent, trackColor = Color.Transparent)
    }
}

/**
 * Zoomed in on the composite past its own detail: a small offer to switch to the radar near the
 * middle of the view. Closing it keeps it away until the view moves to another radar or zooms out.
 */
@Composable
private fun LocalRadarChip(vm: AppModel, cam: dev.squall.map.Cam?, onSwitch: (dev.squall.map.Site) -> Unit) {
    var dismissed by remember { mutableStateOf<String?>(null) }
    val s = cam?.let { vm.localRadarFor(it) }
    LaunchedEffect(s?.icao) { if (s == null) dismissed = null }
    AnimatedVisibility(s != null && s.icao != dismissed, enter = fadeIn(), exit = fadeOut()) {
        val site = s ?: return@AnimatedVisibility
        Box(Modifier.fillMaxWidth().padding(bottom = 6.dp), contentAlignment = Alignment.Center) {
            Row(
                Modifier.clip(RoundedCornerShape(16.dp)).background(Panel).border(1.dp, PanelLine, RoundedCornerShape(16.dp))
                    .clickable { onSwitch(site) }.padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Default.Radar, null, tint = Accent, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(5.dp))
                Text("Finer detail from ", color = TextDim, fontSize = 11.5.sp)
                Text(site.icao, color = Color.White, fontSize = 11.5.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                Spacer(Modifier.width(6.dp))
                Text("Switch", color = Accent, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                Box(Modifier.padding(start = 4.dp).size(22.dp).clip(RoundedCornerShape(11.dp)).clickable { dismissed = site.icao }, contentAlignment = Alignment.Center) {
                    Icon(Icons.Default.Close, "Hide", tint = TextDim, modifier = Modifier.size(13.dp))
                }
            }
        }
    }
}

@Composable
private fun LightningChip(vm: AppModel) {
    if (!vm.layers.lightning) return
    val n = vm.nearest
    val stale = vm.lightningAt > 0 && vm.now - vm.lightningAt > 90_000
    // Meteosat's lightning comes in 5-minute maps about a quarter of an hour behind; say so there.
    // Northern Europe has FMI's live strikes instead.
    val mtg = vm.cam?.let { dev.squall.data.Mtg.covers(it.lat, it.lon) && !dev.squall.data.Fmi.covers(it.lat, it.lon) } ?: false
    val mtgNote = if (mtg) " · Meteosat, ~15 min behind" else ""
    val text = when {
        vm.lightningError || stale -> "Lightning feed delayed — retrying"
        vm.lightningAt == 0L -> "Loading lightning…"
        n == null -> "No lightning within ${dev.squall.Units.dist(80.0)} · ${vm.flashes.count { vm.now - it.seenMs < vm.layers.lightningMinutes * 60_000L }} flashes on map" + mtgNote
        else -> {
            // Meteosat's newest map is already 10+ minutes old, so a last-5-minutes count would always read 0.
            if (mtg) "Nearest %s %s, %s".format(dev.squall.Units.dist(n.distKm), compass(n.bearing), ageText(n.ageMs)) + mtgNote
            else "Nearest %s %s, %s · %d within %s in 5 min".format(dev.squall.Units.dist(n.distKm), compass(n.bearing), ageText(n.ageMs), n.count5min, dev.squall.Units.dist(80.0))
        }
    }
    // Close and recent: within 10 miles in the last 10 minutes (25 with Meteosat's delay).
    val hot = n != null && n.distKm * 0.621371 < 10 && n.ageMs < (if (mtg) 25 else 10) * 60_000
    Row(
        Modifier.clip(RoundedCornerShape(10.dp))
            .background(if (hot) Color(0xE67A1A10) else Panel)
            .border(1.dp, if (hot) Color(0xFFFF6A3D) else PanelLine, RoundedCornerShape(10.dp))
            .padding(horizontal = 9.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Default.Bolt, null, tint = if (hot) Color(0xFFFFD54A) else Color(0xFFFFC53D), modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(4.dp))
        Text(text, color = Color.White, fontSize = 11.5.sp)
    }
}

/** Shown while the map is centred somewhere neither GOES nor Meteosat lightning can see. */
@Composable
private fun NoLightningChip() {
    Row(
        Modifier.padding(top = 4.dp).clip(RoundedCornerShape(8.dp)).background(Panel)
            .border(1.dp, PanelLine, RoundedCornerShape(8.dp)).padding(horizontal = 7.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Default.Bolt, null, tint = Color(0x66FFC53D), modifier = Modifier.size(12.dp))
        Spacer(Modifier.width(3.dp))
        Text("No lightning data for this area", color = TextDim, fontSize = 10.5.sp)
    }
}

fun compass(b: Double): String = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")[(((b + 22.5) % 360) / 45).toInt()]

@Composable
private fun ErrorChip(msg: String, onRetry: () -> Unit) {
    Row(
        Modifier.padding(top = 6.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xE6401818)).clickable(onClick = onRetry)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Default.Refresh, null, tint = Color.White, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(6.dp))
        Text(msg, color = Color.White, fontSize = 12.sp)
    }
}

// ---------------------------------------------------------------- inspector

@Composable
private fun InspectorCard(vm: AppModel, frame: RadarFrame?, cam: Cam, p: Offset, onHazard: (Any) -> Unit, onClose: () -> Unit) {
    val lat = Merc.lat(cam.toWorldY(p.y)); val lon = Merc.lon(cam.toWorldX(p.x))
    Column(
        Modifier.padding(top = 6.dp).fillMaxWidth().blockMap().clip(RoundedCornerShape(14.dp)).background(Panel)
            .border(1.dp, PanelLine, RoundedCornerShape(14.dp)).padding(12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (frame != null) {
                val gr = Earth.distanceKm(frame.lat, frame.lon, lat, lon)
                val az = Earth.bearingDeg(frame.lat, frame.lon, lat, lon)
                val slant = gr / kotlin.math.cos(Math.toRadians(frame.elevation.toDouble()))
                val lvl = if (frame.grid != null) frame.levelAtLatLon(lat, lon) else frame.levelAt(slant, az)
                val value = when {
                    lvl < 0 -> "Out of range"
                    frame.folded[lvl] -> "Range folded"
                    frame.values[lvl].isNaN() -> "No echo"
                    else -> Products.format(frame.product, frame.values[lvl])
                }
                val swatch = if (lvl >= 0) frame.palette[lvl] else 0
                Box(Modifier.size(22.dp).clip(RoundedCornerShape(5.dp)).background(Color(swatch)).border(1.dp, PanelLine, RoundedCornerShape(5.dp)))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(value, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    val beamFt = Earth.beamHeightKm(slant, frame.elevation.toDouble()) * 3280.84 + frame.heightFt
                    val where = "%s %s of %s (%03.0f°)".format(dev.squall.Units.dist(gr), compass(az), vm.site?.icao ?: "", az)
                    val sub = if (frame.grid != null) vm.compSource?.credit ?: "Composite" else if (frame.product.tilted) "$where · beam ${dev.squall.Units.height(beamFt)} MSL" else where
                    Text(sub, color = TextDim, fontSize = 11.5.sp)
                }
            } else Text("No radar data", color = Color.White, modifier = Modifier.weight(1f))
            IconButton(onClick = onClose, modifier = Modifier.size(28.dp)) { Icon(Icons.Default.Close, "Close", tint = TextDim) }
        }
        Spacer(Modifier.height(4.dp))
        val lf = vm.flashes.count { Earth.distanceKm(lat, lon, it.lat.toDouble(), it.lon.toDouble()) < 10 && vm.now - it.seenMs < 15 * 60_000 }
        Text(
            "%.4f, %.4f%s".format(lat, lon, if (vm.layers.lightning) " · $lf flashes within ${dev.squall.Units.dist(10.0)} (15 min)" else ""),
            color = TextDim, fontSize = 11.sp, fontFamily = FontFamily.Monospace,
        )
        val hazards = vm.hazardsAt(lat, lon)
        if (hazards.isNotEmpty()) {
            Box(Modifier.padding(top = 6.dp, bottom = 3.dp).fillMaxWidth().height(1.dp).background(PanelLine))
            hazards.forEach { h -> HazardRow(h) { onHazard(h.ref) } }
        }
    }
}

/** In landscape, the width of the side panel that shows warnings and areas; null in portrait. */
private fun sidePanelWidth(root: androidx.compose.ui.unit.IntSize, density: Float): androidx.compose.ui.unit.Dp? {
    if (root.width <= root.height || density <= 0f) return null
    return minOf(400f, root.width / density * 0.46f).dp
}

/**
 * The view that just fits [rings] in the screen rectangle [l], [t], [r], [b] (px), zooming in or
 * out as needed.
 */
private fun frameIn(c: Cam, rings: List<List<Pair<Double, Double>>>, density: Float, l: Float, t: Float, r: Float, b: Float): Cam? {
    var x0 = Double.MAX_VALUE; var x1 = -Double.MAX_VALUE; var y0 = Double.MAX_VALUE; var y1 = -Double.MAX_VALUE
    for (ring in rings) for ((la, lo) in ring) {
        // The copy of each point nearest the view, so areas near the date line stay together.
        val x = Merc.x(lo).let { it + kotlin.math.floor(c.cx - it + 0.5) }; val y = Merc.y(la)
        x0 = minOf(x0, x); x1 = maxOf(x1, x); y0 = minOf(y0, y); y1 = maxOf(y1, y)
    }
    if (x0 > x1) return null
    val w = (r - l).coerceAtLeast(100 * density); val h = (b - t).coerceAtLeast(100 * density)
    val fit = minOf(w / (x1 - x0).coerceAtLeast(1e-9), h / (y1 - y0).coerceAtLeast(1e-9))
    // A little room around the area; never past street level for a tiny warning.
    val z = (kotlin.math.ln(fit / (256.0 * density)) / kotlin.math.ln(2.0) - 0.08).coerceIn(2.0, 10.0)
    val scale = 256.0 * density * Math.pow(2.0, z)
    // The area's centre goes to the middle of the rectangle, not of the screen.
    val cx = (x0 + x1) / 2 + (c.width / 2.0 - (l + r) / 2.0) / scale
    val cy = (y0 + y1) / 2 + (c.height / 2.0 - (t + b) / 2.0) / scale
    return c.copy(cx = cx, cy = cy, zoom = z)
}

/** Whether two views are the same to within a few pixels. */
private fun sameView(a: Cam, b: Cam): Boolean =
    kotlin.math.abs(a.zoom - b.zoom) < 0.02 && kotlin.math.abs(a.cx - b.cx) * a.scale < 6 && kotlin.math.abs(a.cy - b.cy) * a.scale < 6

/** One warning, watch or outlook that covers the inspected point. */
@Composable
private fun HazardRow(h: dev.squall.Hazard, onClick: () -> Unit) {
    // One line each: colour bar, name, detail (cut short if need be), end time.
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)).clickable(onClick = onClick).padding(vertical = 1.5.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(width = 3.dp, height = 13.dp).clip(RoundedCornerShape(1.5.dp)).background(Color(h.color or 0xFF000000.toInt())))
        Spacer(Modifier.width(7.dp))
        Text(
            androidx.compose.ui.text.buildAnnotatedString {
                withStyle(androidx.compose.ui.text.SpanStyle(color = Color.White, fontWeight = FontWeight.SemiBold)) { append(h.name) }
                h.detail?.let { withStyle(androidx.compose.ui.text.SpanStyle(color = TextDim, fontSize = 11.sp)) { append("  $it") } }
            },
            fontSize = 12.5.sp, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
        )
        if (h.untilMs > 0) Text(dev.squall.Clock.time(h.untilMs, withZone = false), color = TextDim, fontSize = 11.sp, modifier = Modifier.padding(start = 6.dp))
    }
}

// ---------------------------------------------------------------- bottom

/** Radial velocity (knots) at a screen point of [cam], or null where there is no velocity echo. */
private fun velocityAt(frame: RadarFrame, cam: Cam, p: Offset): Float? {
    if (frame.product.kind != ProductKind.VEL) return null
    val lat = Merc.lat(cam.toWorldY(p.y)); val lon = Merc.lon(cam.toWorldX(p.x))
    val gr = Earth.distanceKm(frame.lat, frame.lon, lat, lon)
    val az = Earth.bearingDeg(frame.lat, frame.lon, lat, lon)
    val lvl = frame.levelAt(gr / kotlin.math.cos(Math.toRadians(frame.elevation.toDouble())), az)
    if (lvl < 0 || frame.folded[lvl]) return null
    return frame.values[lvl].takeIf { !it.isNaN() }
}

@Composable
private fun RoundButton(icon: ImageVector, desc: String, active: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier.size(46.dp).clip(CircleShape).background(if (active) Accent else Panel)
            .border(1.dp, if (active) Accent else PanelLine, CircleShape).clickable(onClick = onClick),
        Alignment.Center,
    ) { Icon(icon, desc, tint = if (active) Color(0xFF0B0F14) else Color.White, modifier = Modifier.size(22.dp)) }
}

/** Distance and bearing from the start point to the centre crosshair. */
@Composable
private fun MeasureCard(from: Pair<Double, Double>?, cam: Cam, frame: RadarFrame?, site: dev.squall.map.Site?, onClose: () -> Unit) {
    Column(
        Modifier.padding(top = 6.dp).fillMaxWidth().blockMap().clip(RoundedCornerShape(14.dp)).background(Panel)
            .border(1.dp, PanelLine, RoundedCornerShape(14.dp)).padding(12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Straighten, null, tint = Color(0xFFFFD54A), modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                if (from == null) Text("Tap the map to set a start point", color = Color.White, fontSize = 15.sp)
                else {
                    val km = Earth.distanceKm(from.first, from.second, cam.lat, cam.lon)
                    val brg = Earth.bearingDeg(from.first, from.second, cam.lat, cam.lon)
                    Text(dev.squall.Units.dist(km, 1), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    Text(dev.squall.Units.Dist.entries.filter { it != dev.squall.Units.dist }.joinToString("  ·  ") { "%.1f %s".format(km * it.perKm, it.label) }, color = TextDim, fontSize = 12.sp)
                    // Centred on the radar: rough height of the current beam at this range.
                    if (site != null && frame != null && from.first == site.lat && from.second == site.lon) {
                        val slant = km / kotlin.math.cos(Math.toRadians(frame.elevation.toDouble()))
                        val ft = Earth.beamHeightKm(slant, frame.elevation.toDouble()) * 3280.84 + frame.heightFt
                        Text("%.1f° beam at this range: about %s MSL".format(frame.elevation, dev.squall.Units.height(ft)), color = Color(0xFFFFD54A), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Text("Bearing %03.0f° %s  ·  tap to move the start, pan to move the end".format(brg, compass(brg)), color = TextDim, fontSize = 11.5.sp)
                }
            }
            IconButton(onClick = onClose, modifier = Modifier.size(28.dp)) { Icon(Icons.Default.Close, "Close", tint = TextDim) }
        }
    }
}

@Composable
private fun Timeline(vm: AppModel) {
    val frames = vm.displayFrames
    val idx = if (vm.frameIndex in frames.indices) vm.frameIndex else frames.lastIndex
    Row(
        Modifier.fillMaxWidth().blockMap().clip(RoundedCornerShape(12.dp)).background(Panel).border(1.dp, PanelLine, RoundedCornerShape(12.dp))
            .padding(horizontal = 6.dp, vertical = 0.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = { vm.step(-1) }, Modifier.size(34.dp)) { Icon(Icons.Default.SkipPrevious, "Previous frame", tint = Color.White) }
        IconButton(onClick = { vm.togglePlay() }, Modifier.size(38.dp)) {
            Icon(if (vm.playing) Icons.Default.Pause else Icons.Default.PlayArrow, "Play loop", tint = Accent, modifier = Modifier.size(28.dp))
        }
        IconButton(onClick = { vm.step(1) }, Modifier.size(34.dp)) { Icon(Icons.Default.SkipNext, "Next frame", tint = Color.White) }
        Spacer(Modifier.width(2.dp))
        // Scrubber: one tick per frame. The touch area is much taller than the ticks and takes
        // drags in any direction, so a slightly diagonal swipe still scrubs instead of panning.
        var widthPx by remember { mutableFloatStateOf(1f) }
        fun pick(x: Float) = vm.pickFrame(((x / widthPx) * frames.size).toInt())
        Box(
            Modifier.weight(1f).height(52.dp)
                .pointerInput(frames.size) { detectTapGestures { pick(it.x - 4.dp.toPx()) } }
                .pointerInput(frames.size) {
                    detectDragGestures(onDragStart = { pick(it.x - 4.dp.toPx()) }) { ch, _ -> ch.consume(); pick(ch.position.x - 4.dp.toPx()) }
                }
                .padding(horizontal = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
        Canvas(Modifier.fillMaxWidth().height(26.dp)) {
            widthPx = size.width
            val n = frames.size
            val seg = size.width / n
            for (i in 0 until n) {
                val on = i == idx
                val x0 = i * seg + 1.5f
                drawRoundRect(
                    color = if (on) Accent else if (i < idx) Color(0x80FFFFFF) else Color(0x33FFFFFF),
                    topLeft = Offset(x0, if (on) 3f else size.height * 0.3f),
                    size = androidx.compose.ui.geometry.Size(seg - 3f, if (on) size.height - 6f else size.height * 0.4f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(3f, 3f),
                )
            }
        }
        }
        Spacer(Modifier.width(6.dp))
        val f = frames.getOrNull(idx)
        Text(
            f?.let { if (it.key.startsWith("live-")) "LIVE" else dev.squall.Clock.time(it.timeMs, withZone = false) } ?: "",
            color = if (f?.key?.startsWith("live-") == true) Color(0xFFFF5C5C) else Color.White, fontSize = 12.sp,
            fontFamily = FontFamily.Monospace, modifier = Modifier.widthIn(min = 64.dp),
        )
    }
}

@Composable
fun Legend(product: dev.squall.data.Product, frame: RadarFrame?, modifier: Modifier = Modifier.fillMaxWidth(), title: String? = null) {
    Column(
        modifier.blockMap().clip(RoundedCornerShape(10.dp)).background(Panel).border(1.dp, PanelLine, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        if (title != null) Text(title, color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(bottom = 2.dp))
        if (product.kind == ProductKind.HC) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                Products.hcClasses.entries.filter { it.key in 10..120 }.chunked(6).forEach { group ->
                    Column(Modifier.weight(1f)) {
                        group.forEach { (_, v) ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(9.dp).clip(RoundedCornerShape(2.dp)).background(Color(v.second)))
                                Spacer(Modifier.width(4.dp))
                                Text(v.first, color = TextDim, fontSize = 9.5.sp, maxLines = 1)
                            }
                        }
                    }
                }
            }
            return@Column
        }
        val lo = product.legendMin; val hi = product.legendMax
        Canvas(Modifier.fillMaxWidth().height(9.dp).clip(RoundedCornerShape(3.dp))) {
            val steps = 160
            val sw = size.width / steps
            for (i in 0 until steps) {
                val v = lo + (hi - lo) * (i + 0.5f) / steps
                val c = Products.color(product.kind, v)
                drawRect(
                    if ((c ushr 24) < 0x10) Color(0x22FFFFFF) else Color(c or (0xFF shl 24)),
                    topLeft = Offset(i * sw, 0f), size = androidx.compose.ui.geometry.Size(sw + 1f, size.height),
                )
            }
        }
        Box(Modifier.fillMaxWidth().height(16.dp)) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                // Half-width scales (split view) label every other tick (every third of an odd count, keeping velocity's zero) so the numbers don't run together.
                val ticks = dev.squall.Units.legendTicks(product).let { all -> if (title != null && all.size > 4) all.filterIndexed { i, _ -> i % (if (all.size % 2 == 1) 3 else 2) == 0 } else all }
                for ((t, tl) in ticks) {
                    val frac = (t - lo) / (hi - lo)
                    val label = if (product.kind == ProductKind.CC) "%.2f".format(t) else tl
                    Text(
                        label, color = TextDim, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace,
                        modifier = Modifier.offset(x = maxWidth * frac - 8.dp),
                    )
                }
                Text(dev.squall.Units.productUnit(product), color = Color.White, fontSize = 9.5.sp, modifier = Modifier.align(Alignment.CenterEnd))
            }
        }
    }
}

@Composable
private fun Toolbar(vm: AppModel, onSites: () -> Unit, onProducts: () -> Unit, onLayers: () -> Unit, onRecenter: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().blockMap().clip(RoundedCornerShape(16.dp)).background(Panel).border(1.dp, PanelLine, RoundedCornerShape(16.dp))
            .padding(horizontal = 4.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ToolItem(Icons.Default.CellTower, "Radars", onClick = onSites, onLong = onRecenter)
        ToolItem(
            Icons.Default.Radar,
            if (vm.composite) "COMP" else vm.splitProduct?.takeIf { vm.splitActive }?.let { "${vm.product.short}|${it.short}" } ?: vm.product.short,
            accent = true, onClick = onProducts,
        )
        // Tilt stepper.
        Row(verticalAlignment = Alignment.CenterVertically) {
            val enabled = vm.tiltable
            IconButton(onClick = { vm.stepTilt(-1) }, enabled = enabled, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Default.KeyboardArrowDown, "Lower tilt", tint = if (enabled) Color.White else Color(0x44FFFFFF))
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                val f = vm.current?.takeIf { vm.product.tilted } ?: vm.current2
                Text(
                    if (!enabled) "—" else f?.let { "%.1f°".format(it.elevation) } ?: vm.tilt,
                    color = Color.White, fontSize = 13.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold,
                )
                Text("Tilt ${Products.TILTS.indexOf(vm.tilt) + 1}", color = TextDim, fontSize = 9.sp)
            }
            IconButton(onClick = { vm.stepTilt(1) }, enabled = enabled, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Default.KeyboardArrowUp, "Higher tilt", tint = if (enabled) Color.White else Color(0x44FFFFFF))
            }
        }
        ToolItem(if (vm.playing) Icons.Default.Pause else Icons.Default.PlayArrow, if (vm.playing) "Pause" else "Loop", onClick = { vm.togglePlay() })
        ToolItem(Icons.Outlined.Layers, "Layers", onClick = onLayers)
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun ToolItem(icon: ImageVector, label: String, accent: Boolean = false, onLong: (() -> Unit)? = null, onClick: () -> Unit) {
    Column(
        Modifier.clip(RoundedCornerShape(12.dp))
            .then(
                if (onLong != null) Modifier.pointerInput(Unit) { detectTapGestures(onTap = { onClick() }, onLongPress = { onLong() }) }
                else Modifier.clickable(onClick = onClick)
            )
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, label, tint = if (accent) Accent else Color.White, modifier = Modifier.size(22.dp))
        Text(label, color = if (accent) Accent else TextDim, fontSize = 10.sp, fontWeight = if (accent) FontWeight.Bold else FontWeight.Normal)
    }
}

/** Keeps touches on a panel from falling through to the map underneath. */
fun Modifier.blockMap(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope { while (true) awaitPointerEvent() }
}

// ---------------------------------------------------------------- split view

/** In split view, the frame under screen x: right of the divider shows [right], left of it [left]. */
private fun frameAtScreen(left: RadarFrame?, right: RadarFrame?, splitAt: Float, cam: Cam, sx: Float): RadarFrame? =
    if (right != null && sx > splitAt * cam.width) right else left

/** Drags split view's divider sideways; the place is saved when the finger lifts. */
private fun Modifier.dragsSplit(vm: AppModel, widthPx: Int): Modifier = pointerInput(widthPx) {
    detectHorizontalDragGestures(
        onDragEnd = { vm.moveSplit(vm.splitAt, save = true) },
        onDragCancel = { vm.moveSplit(vm.splitAt, save = true) },
    ) { change, dx ->
        change.consume()
        vm.moveSplit(vm.splitAt + dx / widthPx)
    }
}

/**
 * The line between split view's two products, drawn under the panels. A narrow strip along it takes
 * drags (anywhere the panels leave it uncovered); the rest of the map pans as usual.
 */
@Composable
private fun SplitLine(vm: AppModel, widthPx: Int) {
    val x = vm.splitAt * widthPx
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier.offset { androidx.compose.ui.unit.IntOffset((x - 1.dp.toPx()).toInt(), 0) }
                .width(2.dp).fillMaxHeight().background(Color(0xD9FFFFFF))
        )
        Box(
            Modifier.offset { androidx.compose.ui.unit.IntOffset((x - 14.dp.toPx()).toInt(), 0) }
                .width(28.dp).fillMaxHeight().dragsSplit(vm, widthPx)
        )
    }
}

/**
 * The divider's handle, mid-height on the line, with each side's product (and tilt) named beside it;
 * tapping a name opens the product picker. The names show while the divider moves (and when a side's
 * product or tilt changes), then fade away so they don't sit over the radar.
 */
@Composable
private fun SplitHandle(vm: AppModel, widthPx: Int, left: RadarFrame?, right: RadarFrame?, onPick: () -> Unit) {
    val x = vm.splitAt * widthPx
    val p2 = vm.splitProduct ?: return
    var leftW by remember { mutableIntStateOf(0) }
    fun tag(p: dev.squall.data.Product, f: RadarFrame?, loading: Boolean): String {
        val elev = if (p.tilted) f?.let { " %.1f°".format(it.elevation) } ?: "" else ""
        return p.short + elev + if (f == null && loading) " …" else ""
    }
    val leftTag = tag(vm.product, left, vm.loading)
    val rightTag = tag(p2, right, vm.loading2)
    var named by remember { mutableStateOf(true) }
    LaunchedEffect(vm.splitAt, leftTag, rightTag) { named = true; delay(1500); named = false }
    val nameAlpha by androidx.compose.animation.core.animateFloatAsState(
        if (named) 1f else 0f, androidx.compose.animation.core.tween(if (named) 150 else 600), label = "splitNames",
    )
    Box(Modifier.fillMaxSize()) {
        Row(
            Modifier.align(Alignment.CenterStart).offset { androidx.compose.ui.unit.IntOffset((x - 22.dp.toPx()).toInt(), 0) }
                .size(44.dp).dragsSplit(vm, widthPx).padding(4.dp)
                .clip(CircleShape).background(Panel).border(1.5.dp, Color(0xD9FFFFFF), CircleShape),
            horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Default.ChevronLeft, "Drag to move the divider", tint = Color.White, modifier = Modifier.size(16.dp))
            Icon(Icons.Default.ChevronRight, null, tint = Color.White, modifier = Modifier.size(16.dp))
        }
        @Composable fun Name(text: String, mod: Modifier) = Text(
            text, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, maxLines = 1, softWrap = false,
            modifier = mod.clip(RoundedCornerShape(6.dp)).background(Panel).border(1.dp, PanelLine, RoundedCornerShape(6.dp))
                .clickable(onClick = onPick).padding(horizontal = 6.dp, vertical = 3.dp),
        )
        if (nameAlpha > 0f) {
            Name(
                leftTag,
                Modifier.align(Alignment.CenterStart).onSizeChanged { leftW = it.width }
                    .offset { androidx.compose.ui.unit.IntOffset((x - 26.dp.toPx() - leftW).toInt(), 0) }
                    .graphicsLayer { alpha = nameAlpha },
            )
            Name(
                rightTag,
                Modifier.align(Alignment.CenterStart).offset { androidx.compose.ui.unit.IntOffset((x + 26.dp.toPx()).toInt(), 0) }
                    .graphicsLayer { alpha = nameAlpha },
            )
        }
    }
}
