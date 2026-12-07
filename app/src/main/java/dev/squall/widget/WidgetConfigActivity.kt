package dev.squall.widget

import android.Manifest
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.squall.data.Net
import dev.squall.ui.Accent
import dev.squall.ui.Panel
import dev.squall.ui.PanelLine
import dev.squall.ui.TextDim
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URLEncoder

/** Chooses a widget's place: where you are, or a place found by name. */
class WidgetConfigActivity : ComponentActivity() {
    private var widgetId = AppWidgetManager.INVALID_APPWIDGET_ID

    private val askForeground = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (WidgetPlaces.hasLocation(this)) askBackgroundOrFinish() else note = "Location access was not given. Pick a place instead, or allow it in Settings."
    }
    private val askBackground = registerForActivityResult(ActivityResultContracts.RequestPermission()) { finishHere() }

    private var note by mutableStateOf<String?>(null)
    private var span by mutableStateOf(WidgetPlaces.SPAN_COUNTY)
    private var explainBackground by mutableStateOf(false)
    /** The place picked on this screen, saved with the Save button: null for where you are. */
    private class Picked(val lat: Double, val lon: Double, val name: String, val detail: String)
    private var here by mutableStateOf(false)
    private var picked by mutableStateOf<Picked?>(null)
    /** Reconfiguring a widget that already has a place. */
    private var existing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        dev.squall.Units.init(this)
        widgetId = intent?.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID) ?: widgetId
        // Backing out leaves no widget behind.
        setResult(RESULT_CANCELED, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) { finish(); return }
        // Reconfiguring starts from what the widget has now.
        WidgetPlaces.get(this, widgetId)?.let { c ->
            existing = true
            span = c.spanKm
            if (c.here) here = true else picked = Picked(c.lat, c.lon, c.name, "")
        }
        val prefs = getSharedPreferences("squall", MODE_PRIVATE)
        val mapCentre = if (prefs.contains("camLat")) prefs.getFloat("camLat", 0f).toDouble() to prefs.getFloat("camLon", 0f).toDouble() else null
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Accent, background = Color(0xFF0B0F14), surface = Color(0xFF10151C))) {
                Screen(mapCentre)
            }
        }
    }

    private fun chooseHere() {
        if (!WidgetPlaces.hasLocation(this)) {
            askForeground.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        } else askBackgroundOrFinish()
    }

    private fun askBackgroundOrFinish() {
        if (WidgetPlaces.hasBackgroundLocation(this)) finishHere() else explainBackground = true
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun finishHere() {
        // While in front, any fix the phone has is ours to read: keep one for the first refresh.
        if (WidgetPlaces.hasLocation(this)) {
            val lm = getSystemService(android.location.LocationManager::class.java)
            listOf(android.location.LocationManager.GPS_PROVIDER, android.location.LocationManager.NETWORK_PROVIDER, android.location.LocationManager.PASSIVE_PROVIDER)
                .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }
                ?.let { WidgetPlaces.noteFix(this, it.latitude to it.longitude) }
        }
        WidgetPlaces.setHere(this, widgetId, span)
        done()
    }

    private fun save() {
        val p = picked
        when {
            here -> chooseHere()
            p != null -> { WidgetPlaces.setPlace(this, widgetId, p.lat, p.lon, p.name, span); done() }
        }
    }

    private fun done() {
        WidgetScheduler.ensurePeriodic(this)
        WidgetScheduler.now(this)
        setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
        finish()
    }

    /** A rough distance in the user's units: "310 mi", "90 mi", "25 mi". */
    private fun roughDist(km: Int): String {
        val v = dev.squall.Units.distValue(km.toDouble())
        val step = if (v >= 100) 10 else 5
        return "${(Math.round(v / step) * step)} ${dev.squall.Units.dist.label}"
    }

    private class Place(val name: String, val detail: String, val lat: Double, val lon: Double)

    /** Places by name from Open-Meteo's geocoder (GeoNames data, no key). */
    private suspend fun search(q: String): List<Place> = withContext(Dispatchers.IO) {
        val url = "https://geocoding-api.open-meteo.com/v1/search?count=8&format=json&name=" + URLEncoder.encode(q, "UTF-8")
        val arr = JSONObject(String(Net.bytes(url))).optJSONArray("results") ?: return@withContext emptyList()
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Place(
                o.optString("name"),
                listOf(o.optString("admin1"), o.optString("country")).filter { it.isNotBlank() && it != "null" }.joinToString(", "),
                o.getDouble("latitude"), o.getDouble("longitude"),
            )
        }
    }

    @Composable
    private fun Screen(mapCentre: Pair<Double, Double>?) {
        var query by remember { mutableStateOf("") }
        var results by remember { mutableStateOf<List<Place>>(emptyList()) }
        var searching by remember { mutableStateOf(false) }
        var failed by remember { mutableStateOf(false) }
        // While typing a place, only the search box and its results show, so the keyboard can't hide them.
        var searchMode by remember { mutableStateOf(false) }
        val focus = androidx.compose.ui.platform.LocalFocusManager.current
        fun endSearch() { searchMode = false; query = ""; focus.clearFocus() }
        androidx.activity.compose.BackHandler(enabled = searchMode) { endSearch() }
        LaunchedEffect(query) {
            val q = query.trim()
            if (q.length < 2) { results = emptyList(); failed = false; return@LaunchedEffect }
            delay(350)
            searching = true
            runCatching { search(q) }.onSuccess { results = it; failed = false }.onFailure { failed = true }
            searching = false
        }
        Column(
            Modifier.fillMaxSize().background(Color(0xFF0B0F14)).safeDrawingPadding().padding(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (!searchMode) {
            Text("Radar widget", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            Text("Shows the nearest radar around a place, with warnings, watches and storm tracks, and the most pressing hazard there.", color = TextDim, fontSize = 13.sp)
            Spacer(Modifier.height(4.dp))
            if (!explainBackground) {
                Text("How far to show", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Text("Distance across the map", color = TextDim, fontSize = 12.sp)
                androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((label, km) in listOf("State" to WidgetPlaces.SPAN_STATE, "County" to WidgetPlaces.SPAN_COUNTY, "City" to WidgetPlaces.SPAN_CITY)) {
                        val on = span == km
                        Column(
                            Modifier.weight(1f).background(if (on) Accent.copy(alpha = 0.18f) else Panel, RoundedCornerShape(12.dp))
                                .border(1.dp, if (on) Accent else PanelLine, RoundedCornerShape(12.dp))
                                .clickable { span = km }.padding(horizontal = 10.dp, vertical = 9.dp),
                            horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
                        ) {
                            Text(label, color = if (on) Accent else Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false)
                            Text("≈ ${roughDist(km)}", color = TextDim, fontSize = 12.sp, maxLines = 1, softWrap = false)
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text("Where", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
            }
            if (explainBackground) {
                Card(
                    "Allow location all the time",
                    "To follow you, the widget needs to read your location while Squall isn't open. On the next screen, choose \"Allow all the time\".",
                    false,
                ) {
                    if (Build.VERSION.SDK_INT >= 29) askBackground.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION) else finishHere()
                }
                Text(
                    "Not now: use where you are when Squall was last open",
                    color = Accent, fontSize = 13.sp,
                    modifier = Modifier.clickable { finishHere() }.padding(vertical = 6.dp),
                )
                return@Column
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!searchMode) {
                Card("Where you are", "Follows your location. Needs location access set to \"Allow all the time\".", here) { here = true; picked = null; note = null }
                val p = picked
                val centre = mapCentre?.let { (la, lo) -> Picked(la, lo, "Map centre", "The middle of Squall's map now") }
                if (p != null && !(centre != null && p.name == centre.name)) {
                    Card(p.name, p.detail.ifBlank { "%.3f, %.3f".format(p.lat, p.lon) }, true) {}
                }
                centre?.let { c ->
                    val on = p?.name == c.name
                    Card("The middle of Squall's map", if (on) "%.3f, %.3f".format(p!!.lat, p.lon) else "%.3f, %.3f".format(c.lat, c.lon), on) {
                        here = false; picked = c
                    }
                }
                note?.let { Text(it, color = Color(0xFFFFB4A8), fontSize = 13.sp) }
                Spacer(Modifier.height(2.dp))
                }
                Text("Or find a place", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                OutlinedTextField(
                    value = query, onValueChange = { query = it }, singleLine = true,
                    placeholder = { Text("Town or city") },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSearch = { focus.clearFocus() }),
                    trailingIcon = if (searchMode) ({
                        Text("Cancel", color = Accent, fontSize = 13.sp, modifier = Modifier.clickable { endSearch() }.padding(horizontal = 12.dp, vertical = 8.dp))
                    }) else null,
                    modifier = Modifier.fillMaxWidth().onFocusChanged { if (it.isFocused) searchMode = true },
                )
                when {
                    failed -> Text("Couldn't search. Check the connection.", color = TextDim, fontSize = 13.sp)
                    searching && results.isEmpty() -> Text("Searching…", color = TextDim, fontSize = 13.sp)
                    query.trim().length >= 2 && !searching && results.isEmpty() -> Text("No places found", color = TextDim, fontSize = 13.sp)
                }
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(results) { r ->
                        Card(r.name, r.detail, false) {
                            here = false; picked = Picked(r.lat, r.lon, r.name, r.detail)
                            endSearch()
                        }
                    }
                }
                Text("Place search by Open-Meteo (GeoNames)", color = TextDim.copy(alpha = 0.6f), fontSize = 11.sp)
            }
            val ready = here || picked != null
            if (!searchMode) androidx.compose.material3.Button(
                onClick = { save() }, enabled = ready,
                modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = RoundedCornerShape(12.dp),
            ) { Text(if (existing) "Save" else "Add widget", fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }
        }
    }

    @Composable
    private fun Card(title: String, detail: String, selected: Boolean, onClick: () -> Unit) {
        Column(
            Modifier.fillMaxWidth().background(if (selected) Accent.copy(alpha = 0.14f) else Panel, RoundedCornerShape(12.dp))
                .border(1.dp, if (selected) Accent else PanelLine, RoundedCornerShape(12.dp))
                .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 11.dp),
        ) {
            Text(title, color = if (selected) Accent else Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            if (detail.isNotBlank()) Text(detail, color = TextDim, fontSize = 12.5.sp)
        }
    }
}
