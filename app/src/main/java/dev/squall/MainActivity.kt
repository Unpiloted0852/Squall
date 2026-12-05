package dev.squall

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Accent, background = Color(0xFF0B0F14), surface = Color(0xFF10151C))) {
                RadarScreen(vm, onLocate = { ensureLocation() })
            }
        }
        ensureLocation()
        Updater.checkInBackground(this)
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
        for (p in listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)) {
            runCatching { if (lm.isProviderEnabled(p)) lm.requestLocationUpdates(p, 60_000L, 200f, locListener, mainLooper) }
        }
    }

    private fun onLocation(l: Location) {
        vm.myLoc = l.latitude to l.longitude
        vm.updateNearest()
    }

    override fun onResume() {
        super.onResume()
        vm.onResume()
        if (hasLocation()) startLocation()
    }

    override fun onPause() {
        super.onPause()
        vm.onPause()
        lm.removeUpdates(locListener)
    }
}
