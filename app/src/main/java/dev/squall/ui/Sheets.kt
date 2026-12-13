package dev.squall.ui

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.IconButton
import androidx.compose.material3.Icon
import androidx.compose.material.icons.filled.Close
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.squall.AppModel
import dev.squall.data.Alert
import dev.squall.data.Product
import dev.squall.data.ProductKind
import dev.squall.data.Products
import dev.squall.data.international
import dev.squall.data.network
import dev.squall.map.Earth
import dev.squall.map.Site
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val SheetBg = Color(0xFF10151C)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BaseSheet(
    onDismiss: () -> Unit, scrim: Color = Color(0x66000000), onHeight: ((Int) -> Unit)? = null,
    /** In landscape: show as a panel of this width down the left side instead of a bottom sheet. */
    side: androidx.compose.ui.unit.Dp? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (side != null) { SidePanel(side, onDismiss, content); return }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = SheetBg,
        contentColor = Color.White,
        scrimColor = scrim,
    ) {
        Column(Modifier.onSizeChanged { onHeight?.invoke(it.height) }.padding(horizontal = 16.dp).padding(bottom = 24.dp), content = content)
    }
}

/**
 * A panel over the left-hand controls in landscape. The rest of the map stays visible and usable,
 * so the outlined area can be framed beside it.
 */
@Composable
private fun SidePanel(width: androidx.compose.ui.unit.Dp, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    androidx.activity.compose.BackHandler(onBack = onDismiss)
    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxHeight().width(width)
                .pointerInput(Unit) { detectTapGestures { } }
                .clip(RoundedCornerShape(topEnd = 18.dp, bottomEnd = 18.dp)).background(SheetBg)
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Start))
                .statusBarsPadding().navigationBarsPadding()
        ) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, "Close", tint = TextDim) }
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 16.dp), content = content)
        }
    }
}

@Composable
private fun SectionTitle(t: String) =
    Text(t.uppercase(), color = TextDim, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp, modifier = Modifier.padding(top = 10.dp, bottom = 8.dp))

// ---------------------------------------------------------------- products

@Composable
fun ProductSheet(vm: AppModel, onDismiss: () -> Unit) {
    LaunchedEffect(vm.site, vm.product) { vm.probeTilts() }
    BaseSheet(onDismiss) {
        SectionTitle("Product")
        // Every radar of a network merged into one map (NOAA MRMS, EUMETNET OPERA), reflectivity only.
        ProductCard(
            Products.REF.copy(short = "COMP", name = "Composite · all radars"), vm.composite,
            Modifier.fillMaxWidth().padding(bottom = 8.dp),
        ) { vm.showComposite(true) }
        Products.all.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(bottom = 8.dp)) {
                row.forEach { p ->
                    val ok = vm.site?.let { vm.supports(it, p) } ?: true
                    ProductCard(p, p == vm.product && !vm.composite, Modifier.weight(1f).alpha(if (ok) 1f else 0.35f), ok) { vm.selectProduct(p) }
                }
            }
        }
        if (vm.site?.tdwr == true) {
            Text("${vm.site?.icao} is an airport TDWR: reflectivity and velocity only, updated about every minute out to 55 miles.",
                color = TextDim, fontSize = 11.sp, modifier = Modifier.padding(bottom = 4.dp))
        }
        SectionTitle("Split view")
        Toggle("Two products side by side", "Drag the line on the map to show more of either side", vm.split && !vm.composite) { vm.showSplit(it) }
        if (vm.split && !vm.composite) {
            val site = vm.site
            val choices = Products.all.filter { it != vm.product && (site == null || vm.supports(site, it)) }
            if (choices.isEmpty()) {
                Text("${site?.icao ?: "This radar"} has only ${vm.product.name.lowercase()}.", color = TextDim, fontSize = 11.sp, modifier = Modifier.padding(bottom = 4.dp))
            } else {
                Text("Right side (left: ${vm.product.short})", color = TextDim, fontSize = 11.5.sp, modifier = Modifier.padding(top = 2.dp, bottom = 6.dp))
                choices.chunked(4).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(bottom = 6.dp)) {
                        row.forEach { p -> Chip(p.short, p == vm.splitProduct) { vm.selectProduct2(p) } }
                    }
                }
            }
        }
        if (vm.composite) {
            val about = when (vm.compSource?.id) {
                "opera" -> "EUMETNET OPERA's mosaic of about 150 European radars, 1 km detail, every 5 minutes."
                null -> "Radars merged into one map, picked by where you look: the US, Alaska, Hawaii, the Caribbean, Guam and Europe."
                else -> "NOAA's multi-radar mosaic, about 1 km detail or finer, every 2 minutes."
            }
            Text("$about Pick a product below or tap a radar on the map for one radar's full detail.",
                color = TextDim, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
        } else if (vm.product.tilted) {
            SectionTitle("Elevation")
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Products.TILTS.forEachIndexed { i, t ->
                    val info = vm.tiltInfo
                    val probed = info.containsKey(t)
                    val elev = info[t]
                    val avail = !probed || elev != null
                    val sel = t == vm.tilt
                    Column(
                        Modifier.weight(1f).clip(RoundedCornerShape(10.dp))
                            .background(if (sel) Accent.copy(alpha = 0.18f) else Color(0xFF18202A))
                            .border(1.dp, if (sel) Accent else PanelLine, RoundedCornerShape(10.dp))
                            .clickable(enabled = avail) { vm.selectTilt(t) }
                            .padding(vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(elev?.let { "%.1f°".format(it) } ?: if (probed) "—" else "…",
                            color = if (avail) Color.White else Color(0x55FFFFFF), fontSize = 13.sp,
                            fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
                        Text("Tilt ${i + 1}", color = TextDim, fontSize = 9.5.sp)
                    }
                }
            }
            Text(
                if (vm.site?.international == true) "A dash means the radar has no recent data for that tilt."
                else "Only the lowest tilts carry velocity at many sites. A dash means NOAA has no recent data for that tilt.",
                color = TextDim, fontSize = 11.sp, modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}

@Composable
private fun ProductCard(p: Product, selected: Boolean, modifier: Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    Column(
        modifier.clip(RoundedCornerShape(12.dp))
            .background(if (selected) Accent.copy(alpha = 0.16f) else Color(0xFF18202A))
            .border(1.dp, if (selected) Accent else PanelLine, RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, onClick = onClick).padding(10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(p.short, color = if (selected) Accent else Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp, fontFamily = FontFamily.Monospace)
            Spacer(Modifier.width(6.dp))
            Text(p.name, color = TextDim, fontSize = 11.sp, maxLines = 1)
        }
        Spacer(Modifier.height(6.dp))
        Canvas(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp))) {
            if (p.kind == ProductKind.HC) {
                val cs = Products.hcClasses.values.take(12)
                val w = size.width / cs.size
                cs.forEachIndexed { i, c -> drawRect(Color(c.second), Offset(i * w, 0f), Size(w + 1, size.height)) }
            } else {
                val n = 60; val w = size.width / n
                for (i in 0 until n) {
                    val v = p.legendMin + (p.legendMax - p.legendMin) * (i + 0.5f) / n
                    val c = Products.color(p.kind, v)
                    drawRect(if ((c ushr 24) < 0x10) Color(0x22FFFFFF) else Color(c or (0xFF shl 24)), Offset(i * w, 0f), Size(w + 1, size.height))
                }
            }
        }
    }
}

// ---------------------------------------------------------------- sites

@Composable
fun SiteSheet(vm: AppModel, onPick: (Site) -> Unit, onDismiss: () -> Unit) {
    var q by remember { mutableStateOf("") }
    val base = vm.base ?: return
    val ref = vm.myLoc ?: vm.cam?.let { it.lat to it.lon }
    val list = remember(q, ref) {
        val f = q.trim().lowercase()
        base.sites
            .filter { f.isEmpty() || it.icao.lowercase().contains(f) || it.name.lowercase().contains(f) || it.state.lowercase() == f }
            .map { s -> s to (ref?.let { Earth.distanceKm(it.first, it.second, s.lat, s.lon) } ?: 0.0) }
            .sortedBy { it.second }
    }
    BaseSheet(onDismiss) {
        OutlinedTextField(
            value = q, onValueChange = { q = it }, singleLine = true,
            leadingIcon = { Icon(Icons.Default.Search, null, tint = TextDim) },
            placeholder = { Text("Search radar, city or state", color = TextDim) },
            modifier = Modifier.fillMaxWidth(),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = Accent, unfocusedBorderColor = PanelLine, cursorColor = Accent,
                focusedTextColor = Color.White, unfocusedTextColor = Color.White,
            ),
        )
        vm.myLoc?.let { (la, lo) ->
            TextButton(onClick = { vm.nearestSite(la, lo)?.let(onPick) }) {
                Icon(Icons.Default.MyLocation, null, tint = Accent, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Nearest radar to me", color = Accent)
            }
        }
        SectionTitle(if (vm.myLoc != null) "By distance from you" else "By distance from map centre")
        LazyColumn(Modifier.heightIn(max = 460.dp)) {
            items(list, key = { it.first.icao }) { (s, d) ->
                val sel = s.icao == vm.site?.icao
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                        .background(if (sel) Accent.copy(alpha = 0.14f) else Color.Transparent)
                        .clickable { onPick(s) }.padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(s.icao, color = if (sel) Accent else Color.White, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 15.sp, modifier = Modifier.width(60.dp))
                    Text(s.label, color = Color.White, fontSize = 14.sp, modifier = Modifier.weight(1f), maxLines = 1)
                    if (ref != null) Text(dev.squall.Units.dist(d), color = TextDim, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                }
            }
        }
    }
}

// ---------------------------------------------------------------- layers

@Composable
fun LayerSheet(vm: AppModel, onDismiss: () -> Unit) {
    val l = vm.layers
    BaseSheet(onDismiss) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            SectionTitle("Overlays")
            Toggle("Lightning", "Satellite lightning. The Americas: NOAA GOES, about 25 s behind; each strike's thunder front expands at the speed of sound in real time, out to about 10 miles. Northern Europe: live strikes from the Finnish Meteorological Institute. Rest of Europe, Africa and the Middle East: EUMETSAT Meteosat, 5-minute maps about 15 minutes behind", l.lightning) { vm.updateLayers(l.copy(lightning = it)) }
            if (l.lightning) {
                Row(Modifier.padding(start = 4.dp, bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Show last", color = TextDim, fontSize = 12.sp)
                    listOf(5, 10, 15, 30).forEach { m -> Chip("$m min", l.lightningMinutes == m) { vm.updateLayers(l.copy(lightningMinutes = m)) } }
                }
            }
            Toggle("Warnings", "Tornado, severe thunderstorm, flash flood and marine warnings from the NWS, and official warnings across Europe from the DWD (Germany) and MeteoAlarm", l.warnings) { vm.updateLayers(l.copy(warnings = it)) }
            Toggle("Alert me for warnings here", "Sounds the emergency tone when a warning is issued for your current location. Not a replacement for official alerts", vm.alertWatch) { vm.onAlertWatch?.invoke(it) }
            if (vm.alertWatch) {
                Toggle("Ring even on silent", "Plays the alert at alarm volume when your ringer is silenced or on vibrate", vm.alertLoud) { vm.updateAlertLoud(it) }
                AlertChoices(vm)
            }
            Text("Radar sites", color = Color.White, fontSize = 15.sp)
            Row(Modifier.padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(2 to "All", 1 to "Selected only", 0 to "Hidden").forEach { (m, n) -> Chip(n, l.siteMode == m) { vm.updateLayers(l.copy(siteMode = m)) } }
            }
            Toggle("Range rings", "Every 50 ${dev.squall.Units.dist.label} from the selected radar", l.rings) { vm.updateLayers(l.copy(rings = it)) }
            Toggle("Radar coverage", "Faint lines over places none of Squall's radars reach, so an empty map there doesn't read as clear weather", l.coverage) { vm.updateLayers(l.copy(coverage = it)) }

            // Layers that only exist for the US (NWS, SPC, NEXRAD and FAA data) or only for Europe.
            SectionTitle("United States")
            Toggle("Watches", "Tornado and severe thunderstorm watches, shaded by county", l.watches) { vm.updateLayers(l.copy(watches = it)) }
            Toggle("SPC outlook", "Today's categorical severe thunderstorm risk from the Storm Prediction Center", l.outlook) { vm.updateLayers(l.copy(outlook = it)) }
            Toggle("Storm reports", "Today's preliminary tornado, wind and hail reports", l.reports) { vm.updateLayers(l.copy(reports = it)) }
            Toggle("Storm tracks", "Past and forecast positions of each storm cell, every 15 minutes. NEXRAD radars only", l.stormTracks) { vm.updateLayers(l.copy(stormTracks = it)) }
            Toggle("Storm markers", "Hail, mesocyclone and tornado vortex signature detections from the selected NEXRAD radar", l.stormMarkers) { vm.updateLayers(l.copy(stormMarkers = it)) }
            if (l.siteMode == 2) Toggle("Airport TDWR radars", "Short-range FAA radars near major airports", l.tdwr) { vm.updateLayers(l.copy(tdwr = it)) }
            Toggle("County lines", null, l.counties) { vm.updateLayers(l.copy(counties = it)) }

            SectionTitle("Europe")
            Text("Warning level that sounds an alert", color = Color.White, fontSize = 15.sp)
            Row(Modifier.padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(1 to "Yellow", 2 to "Orange", 3 to "Red").forEach { (lv, n) -> Chip(n, vm.alertPrefs.minLevel == lv) { vm.setAlertMinLevel(lv) } }
            }
            Text(
                "For \"Alert me for warnings here\": the lowest MeteoAlarm and DWD level that alerts. US warnings are all severe, so this doesn't apply to them.",
                color = TextDim, fontSize = 11.5.sp, modifier = Modifier.padding(bottom = 6.dp),
            )

            SectionTitle("Map")
            Toggle("Pure black background", "True black land for OLED screens", l.oled) { vm.updateLayers(l.copy(oled = it)) }
            Text("Roads", color = Color.White, fontSize = 15.sp)
            Row(Modifier.padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(2 to "All streets", 1 to "Main roads", 0 to "Off").forEach { (m, n) -> Chip(n, l.roadLevel == m) { vm.updateLayers(l.copy(roadLevel = m)) } }
            }
            if (l.roadLevel > 0) {
                Text("Road opacity  ${(l.roadOpacity * 100).toInt()}%", color = TextDim, fontSize = 12.sp)
                Slider(
                    value = l.roadOpacity, onValueChange = { vm.updateLayers(l.copy(roadOpacity = it)) }, valueRange = 0.15f..1f,
                    colors = SliderDefaults.colors(thumbColor = Accent, activeTrackColor = Accent),
                )
            }
            Toggle("Place names", null, l.cities) { vm.updateLayers(l.copy(cities = it)) }
            Toggle("Water and rivers", null, l.water) { vm.updateLayers(l.copy(water = it)) }
            Toggle("Parks and forests", null, l.parks) { vm.updateLayers(l.copy(parks = it)) }
            Toggle("Urban areas", null, l.urban) { vm.updateLayers(l.copy(urban = it)) }
            Toggle("Airports", "Runways and airport codes", l.airports) { vm.updateLayers(l.copy(airports = it)) }
            Toggle("Railways", null, l.rail) { vm.updateLayers(l.copy(rail = it)) }
            Toggle("Buildings", "When zoomed in to street level", l.buildings) { vm.updateLayers(l.copy(buildings = it)) }

            SectionTitle("Radar")
            Text("Live sweep", color = Color.White, fontSize = 15.sp)
            Text(
                "Streams the radar's raw scan as it happens, a few seconds behind the antenna, for REF, VEL, CC and ZDR. " +
                    "Uses about 125 MB an hour; with it off, radar is about 30 s behind.",
                color = TextDim, fontSize = 11.5.sp,
            )
            Row(Modifier.padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(2 to "Always", 1 to "Wi-Fi only", 0 to "Off").forEach { (m, n) -> Chip(n, vm.liveMode == m) { vm.chooseLiveMode(m) } }
            }
            Spacer(Modifier.height(6.dp))
            Text("Opacity  ${(l.radarOpacity * 100).toInt()}%", color = Color.White, fontSize = 14.sp)
            Slider(
                value = l.radarOpacity, onValueChange = { vm.updateLayers(l.copy(radarOpacity = it)) }, valueRange = 0.3f..1f,
                colors = SliderDefaults.colors(thumbColor = Accent, activeTrackColor = Accent),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Loop frames", color = TextDim, fontSize = 12.sp, modifier = Modifier.width(84.dp))
                listOf(6, 10, 15, 20).forEach { n -> Chip("$n", vm.loopCount == n) { vm.setLoopLength(n) } }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Loop speed", color = TextDim, fontSize = 12.sp, modifier = Modifier.width(84.dp))
                listOf(1 to "Slow", 2 to "Normal", 3 to "Fast", 4 to "Max").forEach { (s, n) -> Chip(n, vm.loopSpeed == s) { vm.loopSpeed = s; vm.updateLayers(l) } }
            }

            SectionTitle("Units")
            val uctx = androidx.compose.ui.platform.LocalContext.current
            @Composable fun <T> UnitRow(title: String, all: List<T>, cur: T, label: (T) -> String, set: (T) -> Unit) {
                Row(Modifier.padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(title, color = TextDim, fontSize = 12.sp, modifier = Modifier.width(84.dp))
                    all.forEach { u -> Chip(label(u), u == cur) { set(u) } }
                }
            }
            UnitRow("Distance", dev.squall.Units.Dist.entries, dev.squall.Units.dist, { it.label }) { dev.squall.Units.setDist(uctx, it) }
            UnitRow("Speed", dev.squall.Units.Speed.entries, dev.squall.Units.speed, { it.label }) { dev.squall.Units.setSpeed(uctx, it) }
            UnitRow("Height", dev.squall.Units.Height.entries, dev.squall.Units.height, { it.label }) { dev.squall.Units.setHeight(uctx, it) }
            UnitRow("Temperature", dev.squall.Units.Temp.entries, dev.squall.Units.temp, { it.label }) { dev.squall.Units.setTemp(uctx, it) }
            Text("Speed is for velocity; height is for beam height, radar elevation and echo tops.", color = TextDim, fontSize = 11.5.sp)

            SectionTitle("Clock")
            val ctx = androidx.compose.ui.platform.LocalContext.current
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Format", color = TextDim, fontSize = 12.sp, modifier = Modifier.width(84.dp))
                Chip("12 hour", !dev.squall.Clock.use24) { dev.squall.Clock.set24(ctx, false) }
                Chip("24 hour", dev.squall.Clock.use24) { dev.squall.Clock.set24(ctx, true) }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Time zone", color = TextDim, fontSize = 12.sp, modifier = Modifier.width(84.dp))
                dev.squall.Clock.Zone.entries.forEach { z -> Chip(z.label, dev.squall.Clock.zone == z) { dev.squall.Clock.setZone(ctx, z) } }
            }
            Text(
                when (dev.squall.Clock.zone) {
                    dev.squall.Clock.Zone.PHONE -> "Times are in your phone's time zone."
                    dev.squall.Clock.Zone.STATION -> "Times are in the selected radar's local time zone."
                    dev.squall.Clock.Zone.UTC -> "Times are in UTC (Zulu)."
                },
                color = TextDim, fontSize = 11.5.sp, modifier = Modifier.padding(top = 6.dp),
            )

            SectionTitle("Android Auto")
            AndroidAutoSection()

            SectionTitle("About")
            AboutSection()

            SectionTitle("Data")
            Text(
                "Radar: NOAA NEXRAD Level 3 (super-resolution) via the NOAA Open Data program on AWS, refreshed every 30 s.\n" +
                    "European radars: Deutscher Wetterdienst, Finnish Meteorological Institute, Danish Meteorological Institute, " +
                    "SMHI, Czech Hydrometeorological Institute and EUMETNET OPERA open data (CC BY 4.0), every 5–10 minutes.\n" +
                    "Composites: NOAA MRMS merged base reflectivity (US, Alaska, Hawaii, Caribbean, Guam), every 2 minutes; " +
                    "EUMETNET OPERA maximum reflectivity composite of Europe (CC BY 4.0), every 5 minutes.\n" +
                    "Canadian radars: Environment and Climate Change Canada 1 km precipitation mosaic (Open Government Licence – Canada), every 6 minutes.\n" +
                    "Lightning: NOAA GOES-19/GOES-18 Geostationary Lightning Mapper, polled every 10 s. GLM sees in-cloud and " +
                    "cloud-to-ground flashes from orbit; positions are good to a few km. Europe, Africa and the Middle East: " +
                    "EUMETSAT Meteosat Third Generation Lightning Imager, accumulated flash area (5-minute maps on a 2 km grid) " +
                    "via EUMETView, checked every minute. Northern Europe: Finnish Meteorological Institute NORDLIS lightning " +
                    "location network (opendata.fmi.fi, CC BY 4.0), checked every 30 s.\n" +
                    "Warnings: National Weather Service (api.weather.gov), checked every 15 s. Germany: Deutscher Wetterdienst " +
                    "(opendata.dwd.de, CC BY 4.0), every minute; warning areas © GeoBasis-DE / BKG. Rest of Europe: " +
                    "EUMETNET – MeteoAlarm and its member national weather services (feeds.meteoalarm.org), every 2 minutes, " +
                    "shown with each warning's issuing service and time of issue. " + dev.squall.data.MeteoAlarmFeed.DISCLAIMER + "\n" +
                    "Watches: NOAA/NWS watch, warning and advisory map service, every 2 minutes.\n" +
                    "Storm tracks, hail, mesocyclone and TVS: NEXRAD Level 3 storm products from the NWS (tgftp.nws.noaa.gov), every minute.\n" +
                    "Outlook and storm reports: NOAA Storm Prediction Center.\n" +
                    "Map: OpenFreeMap © OpenMapTiles, data © OpenStreetMap contributors. Natural Earth and US Census boundaries.\n" +
                    "Widget place search: ${dev.squall.widget.PlaceSearch.CREDIT}.\n\n" +
                    "Not for navigation or life-safety decisions. Follow official warnings from your national weather service.",
                color = TextDim, fontSize = 11.5.sp, lineHeight = 16.sp,
            )
            val uri = androidx.compose.ui.platform.LocalUriHandler.current
            Text(
                "www.meteoalarm.org", color = Accent, fontSize = 11.5.sp,
                modifier = Modifier.clickable { uri.openUri(dev.squall.data.MeteoAlarmFeed.LINK) }.padding(vertical = 6.dp),
            )
        }
    }
}

/** The kinds of warning that sound an alert (the European level is in the sheet's Europe section). */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun AlertChoices(vm: AppModel) {
    val p = vm.alertPrefs
    Text("Alert for", color = Color.White, fontSize = 15.sp, modifier = Modifier.padding(top = 4.dp))
    androidx.compose.foundation.layout.FlowRow(
        Modifier.padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        dev.squall.AlertKind.entries.forEach { k -> val on = k !in p.off; Chip(k.label, on) { vm.setAlertKind(k, !on) } }
    }
    Text("The level for European warnings is under Europe below", color = TextDim, fontSize = 11.5.sp, modifier = Modifier.padding(bottom = 6.dp))
}

@Composable
private fun Toggle(title: String, sub: String?, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!value) }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, fontSize = 15.sp)
            if (sub != null) Text(sub, color = TextDim, fontSize = 11.5.sp)
        }
        Switch(value, onChange, colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = Accent))
    }
}

@Composable
private fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        label, color = if (selected) Color(0xFF0B0F14) else Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(if (selected) Accent else Color(0xFF1C2530))
            .clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

// ---------------------------------------------------------------- alerts

/** "Expires in 23m", "Expires in 1h 05m" or "Expired". */
fun expiresText(leftMs: Long): String = if (leftMs <= 0) "Expired" else "Expires in " + shortDuration(leftMs)

fun shortDuration(ms: Long): String {
    val m = ((ms + 59_999) / 60_000).toInt()
    return if (m < 60) "${m}m" else "%dh %02dm".format(m / 60, m % 60)
}

@Composable
fun AlertSheet(a: Alert, onHeight: ((Int) -> Unit)? = null, side: androidx.compose.ui.unit.Dp? = null, onDismiss: () -> Unit) {
    // A light scrim keeps the outlined warning visible above the sheet.
    BaseSheet(onDismiss, scrim = Color(0x1A000000), onHeight = onHeight, side = side) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(12.dp).clip(RoundedCornerShape(3.dp)).background(Color(a.argb)))
            Spacer(Modifier.width(8.dp))
            Text(a.event, color = Color(a.argb), fontSize = 20.sp, fontWeight = FontWeight.Bold)
        }
        if (a.expiresMs > 0) {
            val now by produceState(System.currentTimeMillis()) { while (true) { value = System.currentTimeMillis(); kotlinx.coroutines.delay(5_000) } }
            Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Until ${dev.squall.Clock.dayTime(a.expiresMs)}", color = TextDim, fontSize = 13.sp)
                Spacer(Modifier.width(8.dp))
                val left = a.expiresMs - now
                Text(expiresText(left), color = if (left < 10 * 60_000) Color(0xFFFFB74D) else Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        if (a.tags.isNotEmpty()) {
            Row(Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                a.tags.take(3).forEach {
                    Text(it, color = Color.White, fontSize = 11.5.sp, modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(Color(0xFF222C38)).padding(horizontal = 8.dp, vertical = 4.dp))
                }
            }
        }
        // MeteoAlarm's list only summarises: the issuer's own text comes with the full warning.
        val full by produceState<dev.squall.data.MeteoAlarmFeed.Detail?>(null, a.id) { value = dev.squall.data.MeteoAlarmFeed.detail(a) }
        val f = full
        Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
            Text(f?.headline?.takeIf { it.isNotBlank() } ?: a.headline, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            val desc = listOfNotNull(f?.description?.takeIf { it.isNotBlank() }, a.description.takeIf { it.isNotBlank() && f != null && a.detailUrl != null })
                .ifEmpty { listOf(a.description) }.joinToString("\n\n")
            Text(desc.replace(Regex("(?<!\n)\n(?!\n)"), " "), color = Color(0xFFD0D6DE), fontSize = 13.sp, lineHeight = 18.sp)
            val instr = f?.instruction?.takeIf { it.isNotBlank() } ?: a.instruction
            if (instr.isNotBlank()) {
                Spacer(Modifier.height(10.dp))
                Text(if (f != null) instr else instr.replace(Regex("(?<!\n)\n(?!\n)"), " "), color = Color(0xFFFFD9A0), fontSize = 13.sp, lineHeight = 18.sp)
            }
            if (a.detailUrl != null) {
                val who = f?.sender?.takeIf { it.isNotBlank() }?.let { "$it via ${dev.squall.data.MeteoAlarmFeed.CREDIT}" } ?: a.source
                Text("Source: $who" + (if (a.sentMs > 0) " · issued ${dev.squall.Clock.dayTime(a.sentMs)}" else ""), color = TextDim, fontSize = 11.sp, modifier = Modifier.padding(top = 10.dp))
                val uri = androidx.compose.ui.platform.LocalUriHandler.current
                Text("View on www.meteoalarm.org", color = Accent, fontSize = 12.sp,
                    modifier = Modifier.clickable { uri.openUri(a.web ?: dev.squall.data.MeteoAlarmFeed.LINK) }.padding(vertical = 6.dp))
                Text(dev.squall.data.MeteoAlarmFeed.DISCLAIMER, color = TextDim, fontSize = 10.5.sp, lineHeight = 14.sp)
            } else if (a.source != null) Text("Source: ${a.source}", color = TextDim, fontSize = 11.sp, modifier = Modifier.padding(top = 10.dp))
        }
    }
}

/**
 * Android Auto only lists apps from the Play Store unless its developer settings allow unknown
 * sources. The steps stay folded away so they don't clutter settings for everyone else.
 */
@Composable
private fun AndroidAutoSection() = CarAccessSection()

private const val PRIVACY_POLICY_URL =
    "https://github.com/Unpiloted0852/Squall/blob/google-play/docs/privacy-policy.md"

@Composable
private fun AboutSection() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val uri = androidx.compose.ui.platform.LocalUriHandler.current
    var auto by remember { mutableStateOf(dev.squall.Updater.autoCheckEnabled(ctx)) }
    Text("Squall Radar v${dev.squall.BuildConfig.VERSION_NAME}", color = Color.White, fontSize = 15.sp)
    TextButton(onClick = { uri.openUri(PRIVACY_POLICY_URL) }, contentPadding = PaddingValues(0.dp)) {
        Text("Privacy policy", color = Accent, fontSize = 13.sp)
    }
    if (dev.squall.BuildConfig.UPDATES_ENABLED) {
        Toggle("Check for updates automatically", null, auto) { auto = it; dev.squall.Updater.setAutoCheck(ctx, it) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { ctx.findActivity()?.let { dev.squall.Updater.checkNow(it) } }) {
                Text("Check for updates", color = Color.White)
            }
            Button(onClick = { uri.openUri(dev.squall.BuildConfig.DONATE_URL) }, colors = ButtonDefaults.buttonColors(containerColor = Accent)) {
                Text("☕ Donate", color = Color(0xFF0B0F14))
            }
        }
    } else if (dev.squall.BuildConfig.DONATE_URL.isNotEmpty()) {
        // The Play build has no donate button: Play's payments policy doesn't allow leading users to
        // another way of paying.
        Button(onClick = { uri.openUri(dev.squall.BuildConfig.DONATE_URL) }, colors = ButtonDefaults.buttonColors(containerColor = Accent)) {
            Text("☕ Donate", color = Color(0xFF0B0F14))
        }
    }
}

// ---------------------------------------------------------------- station details

/** Long-press on a radar: site facts and, for US radars, the NWS engineering status. */
@Composable
fun StationSheet(vm: AppModel, s: Site, onSelect: () -> Unit, onDismiss: () -> Unit) {
    val us = !s.international
    val info by produceState<Result<List<dev.squall.data.RadarInfo.Section>>?>(null, s.icao) {
        if (us) value = runCatching { dev.squall.data.RadarInfo.load(s.icao) }
    }
    val notes by produceState<List<dev.squall.data.RadarInfo.Message>?>(null, s.icao) {
        if (us) value = runCatching { dev.squall.data.RadarInfo.freeText(s.icao) }.getOrNull() ?: emptyList()
    }
    val frame = vm.current?.takeIf { vm.site?.icao == s.icao }
    BaseSheet(onDismiss) {
        Text(s.icao, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Text(
            listOf(if (s.state.isNotEmpty()) "${s.name}, ${s.state}" else s.name,
                when { s.tdwr -> "TDWR"; us -> "WSR-88D (NEXRAD)"; else -> s.network.credit }).joinToString(" · "),
            color = TextDim, fontSize = 13.sp,
        )
        if (vm.site?.icao != s.icao) {
            TextButton(onClick = onSelect, contentPadding = PaddingValues(0.dp)) { Text("Show this radar", color = Accent) }
        }
        Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState())) {
            SectionTitle("Site")
            InfoRow("Location", "%.4f°, %.4f°".format(s.lat, s.lon))
            InfoRow("Elevation", dev.squall.Units.height(s.elevFt))
            if (s.network == dev.squall.data.Network.ECCC) InfoRow("Data", "ECCC 1 km precipitation mosaic, shown as reflectivity")
            vm.myLoc?.let { (la, lo) ->
                val km = Earth.distanceKm(la, lo, s.lat, s.lon)
                InfoRow("From you", "%s, %s".format(dev.squall.Units.dist(km), compass(Earth.bearingDeg(la, lo, s.lat, s.lon))))
            }
            if (frame != null) {
                SectionTitle("Current scan")
                InfoRow("Product", frame.product.name)
                InfoRow("Tilt", "%.1f°".format(frame.elevation))
                InfoRow("Range", dev.squall.Units.dist(frame.maxRangeKm.toDouble()))
                if (frame.vcp > 0) InfoRow("VCP", frame.vcp.toString())
                InfoRow("Scan time", dev.squall.Clock.time(frame.timeMs, seconds = true))
            }
            if (us) {
                SectionTitle("Free text messages")
                val n = notes
                when {
                    n == null -> Text("Loading…", color = TextDim, fontSize = 13.sp)
                    n.isEmpty() -> Text("None in the last 30 days.", color = TextDim, fontSize = 13.sp)
                    else -> n.forEach { m ->
                        Column(Modifier.fillMaxWidth().padding(bottom = 8.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xFF1A222C)).padding(10.dp)) {
                            Text(dev.squall.Clock.dateTime(m.timeMs), color = TextDim, fontSize = 11.5.sp)
                            Spacer(Modifier.height(3.dp))
                            Text(m.text, color = Color.White, fontSize = 13.sp, fontFamily = FontFamily.Monospace, lineHeight = 17.sp)
                        }
                    }
                }
            }
            when {
                !us -> {}
                info == null -> Row(Modifier.padding(vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(16.dp), color = Accent, strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp)); Text("Loading NWS status…", color = TextDim, fontSize = 13.sp)
                }
                info!!.isFailure -> Text("NWS status isn't available right now.", color = TextDim, fontSize = 13.sp, modifier = Modifier.padding(vertical = 12.dp))
                else -> {
                    info!!.getOrThrow().forEach { sec ->
                        SectionTitle(sec.title)
                        sec.rows.forEach { (k, v) -> InfoRow(k, v) }
                    }
                    Text("Source: National Weather Service (api.weather.gov)", color = TextDim, fontSize = 11.sp, modifier = Modifier.padding(top = 12.dp))
                }
            }
        }
    }
}

@Composable
private fun InfoRow(k: String, v: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(k, color = TextDim, fontSize = 13.sp, modifier = Modifier.weight(0.45f))
        Text(v, color = Color.White, fontSize = 13.sp, modifier = Modifier.weight(0.55f))
    }
}

/** Sheets wrap the context, so look through the wrappers for the Activity. */
private tailrec fun android.content.Context.findActivity(): android.app.Activity? = when (this) {
    is android.app.Activity -> this
    is android.content.ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** A watch or a convective outlook area: its name, valid time and, for a watch, the NWS text. */
@Composable
fun AreaSheet(a: dev.squall.data.MapArea, onHeight: ((Int) -> Unit)? = null, side: androidx.compose.ui.unit.Dp? = null, onDismiss: () -> Unit) {
    val text by produceState<String?>(null, a.alertUrl) {
        val url = a.alertUrl ?: return@produceState
        value = runCatching {
            val p = org.json.JSONObject(dev.squall.data.Net.text(url, mapOf("User-Agent" to dev.squall.data.AlertFeed.USER_AGENT, "Accept" to "application/geo+json")))
                .getJSONObject("properties")
            // The headline only: the description lists just the counties of the office that issued this segment.
            p.optString("headline").takeIf { it.isNotBlank() && it != "null" }
        }.getOrNull()
    }
    BaseSheet(onDismiss, scrim = Color(0x1A000000), onHeight = onHeight, side = side) {
        val watch = a.alertUrl != null || a.name.contains("Watch")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(12.dp).clip(RoundedCornerShape(3.dp)).background(Color(a.fill or 0xFF000000.toInt())))
            Spacer(Modifier.width(8.dp))
            Text(if (watch) a.name else "SPC Day 1 Outlook", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        }
        if (!watch) {
            val level = when (a.rank) { 3 -> "1 of 5"; 4 -> "2 of 5"; 5 -> "3 of 5"; 6 -> "4 of 5"; 8 -> "5 of 5"; else -> null }
            Text(a.name + (level?.let { " · level $it" } ?: ""), color = Color(a.fill or 0xFF000000.toInt()), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp))
        }
        if (a.endsMs > 0) Text("Until ${dev.squall.Clock.dayTime(a.endsMs)}", color = TextDim, fontSize = 13.sp, modifier = Modifier.padding(top = 2.dp))
        val t = text
        if (t != null) {
            Column(Modifier.padding(top = 10.dp).heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                Text(t.replace(Regex("(?<!\n)\n(?!\n)"), " "), color = Color(0xFFD0D6DE), fontSize = 13.sp, lineHeight = 18.sp)
            }
        } else if (!watch) {
            Text(
                "Categorical risk of severe thunderstorms from the Storm Prediction Center: thunderstorms, marginal, slight, enhanced, moderate and high.",
                color = TextDim, fontSize = 12.sp, lineHeight = 17.sp, modifier = Modifier.padding(top = 10.dp),
            )
        }
    }
}

private val COMPASS = listOf("N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE", "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW")

/** A storm cell, mesocyclone or TVS from the radar's storm products, or a storm report. */
@Composable
fun StormSheet(vm: AppModel, item: Any, onDismiss: () -> Unit) {
    BaseSheet(onDismiss) {
        if (item is dev.squall.data.StormReport) { ReportBody(item); return@BaseSheet }
        val set = vm.storms
        val cell = when (item) {
            is dev.squall.data.StormCell -> item
            is dev.squall.data.Meso -> set?.cells?.firstOrNull { it.id == item.stormId }
            is dev.squall.data.Tvs -> set?.cells?.firstOrNull { it.id == item.stormId }
            else -> null
        }
        val title = when (item) {
            is dev.squall.data.Meso -> "Mesocyclone ${item.id}"
            is dev.squall.data.Tvs -> if (item.elevated) "Elevated TVS" else "Tornado vortex signature"
            else -> "Storm cell ${cell?.id ?: ""}"
        }
        Text(title, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        if (set != null) Text("${set.site} · scan ${dev.squall.Clock.time(set.timeMs)}", color = TextDim, fontSize = 13.sp, modifier = Modifier.padding(top = 2.dp, bottom = 8.dp))
        if (item !is dev.squall.data.StormCell && cell != null) InfoRow("Storm cell", cell.id)
        if (cell != null) {
            val dir = cell.motionFromDeg; val kt = cell.motionKt
            InfoRow("Movement", if (dir == null || kt == null) "New cell, not yet tracked" else {
                val to = (dir + 180) % 360
                val sp = dev.squall.Units.speed
                "Toward ${COMPASS[((to + 11.25) / 22.5).toInt() % 16]} (%03d°) at %d %s".format(to, Math.round(kt * sp.perKt), sp.label)
            })
            cell.maxDbz?.let { z ->
                val h = cell.maxDbzHeightKft?.let { k ->
                    val u = dev.squall.Units.height
                    val v = k * 1000 * u.perFt
                    " at " + "%,d %s".format(Math.round(v / 100.0) * 100, u.label)
                } ?: ""
                InfoRow("Max reflectivity", "$z dBZ$h")
            }
            cell.poh?.let { InfoRow("Probability of hail", "$it%") }
            cell.posh?.let { InfoRow("Probability of severe hail", "$it%") }
            cell.hailSizeIn?.takeIf { it > 0 }?.let { InfoRow("Max expected hail size", "%.2f in".format(it)) }
        }
        val mesos = set?.mesos.orEmpty().filter { m -> if (item is dev.squall.data.Meso) m === item else cell != null && m.stormId == cell.id }
        mesos.forEach { InfoRow("Mesocyclone ${it.id}", "Strength rank ${it.strengthRank}") }
        val tvs = set?.tvs.orEmpty().filter { t -> if (item is dev.squall.data.Tvs) t === item else cell != null && t.stormId == cell.id }
        tvs.forEach { InfoRow(if (it.elevated) "Elevated TVS" else "TVS", "Detected") }
        Text(
            "Automated estimates from the radar's storm algorithms (NWS). Forecast positions are every 15 minutes and assume the cell keeps its current motion.",
            color = TextDim, fontSize = 11.5.sp, lineHeight = 16.sp, modifier = Modifier.padding(top = 10.dp),
        )
    }
}

@Composable
private fun ReportBody(r: dev.squall.data.StormReport) {
    val (name, color) = when (r.type) { 'T' -> "Tornado report" to Color(0xFFE5312B); 'W' -> "Wind report" to Color(0xFF3E7BFA); else -> "Hail report" to Color(0xFF2FAE4E) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(12.dp).clip(RoundedCornerShape(6.dp)).background(color))
        Spacer(Modifier.width(8.dp))
        Text(name, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
    }
    Text("${dev.squall.Clock.dayTime(r.timeMs)} · ${r.location}, ${r.county} County, ${r.state}", color = TextDim, fontSize = 13.sp, modifier = Modifier.padding(top = 2.dp, bottom = 8.dp))
    if (r.magnitude != "UNK" && r.magnitude.isNotBlank()) when (r.type) {
        'H' -> InfoRow("Hail size", "${r.magnitude} in")
        'W' -> InfoRow("Wind speed", "${r.magnitude} mph")
        else -> InfoRow("Rating", r.magnitude)
    }
    if (r.comments.isNotBlank()) Text(r.comments, color = Color(0xFFD0D6DE), fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 6.dp))
    Text("Preliminary report from the Storm Prediction Center; not yet verified.", color = TextDim, fontSize = 11.5.sp, modifier = Modifier.padding(top = 10.dp))
}
