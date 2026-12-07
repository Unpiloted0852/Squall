package dev.squall

import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import dev.squall.ui.Accent
import dev.squall.ui.RadarScreen

class MainActivity : ComponentActivity() {
    private val vm: AppModel by viewModels()
    private val lm by lazy { getSystemService(LOCATION_SERVICE) as LocationManager }

    private val askLocation = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { startLocation() }

    private val locListener = LocationListener { onLocation(it) }
    private var lastWidgetFix = 0L

    private val prefs by lazy { getSharedPreferences("squall", MODE_PRIVATE) }

    private val askNotify = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { setAlertWatch(true, asked = true) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Keep the screen awake while Squall is in front.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Clock.init(this)
        Units.init(this)
        vm.onAlertWatch = { setAlertWatch(it) }
        initFeeds(applicationContext)
        vm.onFollow = { startLocation() }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Accent, background = Color(0xFF0B0F14), surface = Color(0xFF10151C))) {
                androidx.compose.foundation.layout.Box {
                    RadarScreen(vm, onLocate = { ensureLocation() })
                    dev.squall.ui.UpdateProgressCard(
                        androidx.compose.ui.Modifier.align(androidx.compose.ui.Alignment.TopCenter)
                            .padding(top = 152.dp),
                    )
                }
            }
        }
        takeFocus(intent)
        ensureLocation()
        Updater.checkInBackground(this)
        if (prefs.getBoolean(WarningService.PREF, false)) WarningService.start(this)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        takeFocus(intent)
    }

    /** The widget opens the app on its place. */
    private fun takeFocus(i: android.content.Intent?) {
        if (i == null || !i.hasExtra(EXTRA_LAT)) return
        vm.focusRequest = i.getDoubleExtra(EXTRA_LAT, 0.0) to i.getDoubleExtra(EXTRA_LON, 0.0)
        i.removeExtra(EXTRA_LAT)
    }

    companion object {
        /** Hooks the radar feeds abroad need from Android; for any entry point (the app, the widget). */
        fun initFeeds(appCtx: android.content.Context) {
            dev.squall.data.OdimFeed.siteLookup = { id -> dev.squall.map.BaseMap.load(appCtx).sites.firstOrNull { it.icao == id } }
            dev.squall.data.OdimFeed.decodePng = { b ->
                android.graphics.BitmapFactory.decodeByteArray(b, 0, b.size)?.let { bm ->
                    IntArray(bm.width * bm.height).also { bm.getPixels(it, 0, bm.width, 0, 0, bm.width, bm.height); bm.recycle() }
                }
            }
        }

        const val EXTRA_LAT = "dev.squall.LAT"
        const val EXTRA_LON = "dev.squall.LON"
    }

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun setAlertWatch(on: Boolean, asked: Boolean = false) {
        if (on) {
            val need = buildList {
                if (!hasLocation()) { add(Manifest.permission.ACCESS_FINE_LOCATION); add(Manifest.permission.ACCESS_COARSE_LOCATION) }
                if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (need.isNotEmpty()) {
                if (!asked) askNotify.launch(need.toTypedArray())
                else Toast.makeText(this, "Squall needs location and notification access for warning alerts", Toast.LENGTH_LONG).show()
                return
            }
            prefs.edit().putBoolean(WarningService.PREF, true).apply()
            WarningService.start(this)
        } else {
            prefs.edit().putBoolean(WarningService.PREF, false).apply()
            WarningService.stop(this)
        }
        vm.refreshAlertWatch()
    }

    private fun hasLocation() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun ensureLocation() {
        if (hasLocation()) startLocation()
        else askLocation.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }

    @SuppressLint("MissingPermission")
    private fun startLocation() {
        if (!hasLocation()) return
        for (p in listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
            runCatching { lm.getLastKnownLocation(p)?.let { onLocation(it) } }
        }
        lm.removeUpdates(locListener)
        // Following the map along needs frequent fixes; otherwise an occasional update is plenty.
        val (ms, m) = if (vm.follow) 2_000L to 3f else 60_000L to 200f
        for (p in listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)) {
            runCatching { if (lm.isProviderEnabled(p)) lm.requestLocationUpdates(p, ms, m, locListener, mainLooper) }
        }
    }

    private fun onLocation(l: Location) {
        vm.noteCourse(l)
        vm.myLoc = l.latitude to l.longitude
        vm.onFix()
        if (System.currentTimeMillis() - lastWidgetFix > 120_000) {
            lastWidgetFix = System.currentTimeMillis()
            dev.squall.widget.WidgetPlaces.noteFix(this, l.latitude to l.longitude)
        }
    }

    override fun onResume() {
        super.onResume()
        vm.onResume()
        vm.refreshAlertWatch()
        if (hasLocation()) startLocation()
    }

    override fun onPause() {
        super.onPause()
        vm.onPause()
        lm.removeUpdates(locListener)
    }
}
