package dev.squall.car

import android.Manifest
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import androidx.car.app.CarAppService
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.validation.HostValidator
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import dev.squall.AppModel
import dev.squall.Clock
import dev.squall.Units

/** Android Auto entry point. */
class SquallCarService : CarAppService() {
    override fun createHostValidator(): HostValidator =
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
        else HostValidator.Builder(applicationContext)
            .addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample)
            .build()

    override fun onCreateSession(): Session = SquallSession()
}

/**
 * One connection to the car. Has its own copy of the app's model, so the car keeps working
 * whether or not the phone app is open; settings such as the radar and units are shared.
 */
class SquallSession : Session() {
    private val store = ViewModelStore()
    lateinit var vm: AppModel; private set
    private val lm by lazy { carContext.getSystemService(LocationManager::class.java) }
    private val locListener = LocationListener { onLocation(it) }

    override fun onCreateScreen(intent: Intent): Screen {
        Clock.init(carContext); Units.init(carContext)
        val app = carContext.applicationContext as android.app.Application
        vm = ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory.getInstance(app))[AppModel::class.java]
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) { vm.onResume(); startLocation() }
            override fun onStop(owner: LifecycleOwner) { vm.onPause(); lm.removeUpdates(locListener) }
            override fun onDestroy(owner: LifecycleOwner) { store.clear() }
        })
        return CarMapScreen(carContext, this)
    }

    fun hasLocation() =
        ContextCompat.checkSelfPermission(carContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(carContext, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    @android.annotation.SuppressLint("MissingPermission")
    fun startLocation() {
        if (!hasLocation()) return
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
            runCatching { lm.getLastKnownLocation(p)?.let { onLocation(it) } }
        }
        lm.removeUpdates(locListener)
        // Driving: frequent fixes so follow mode keeps up.
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            runCatching { if (lm.isProviderEnabled(p)) lm.requestLocationUpdates(p, 2_000L, 10f, locListener, Looper.getMainLooper()) }
        }
    }

    private fun onLocation(l: Location) {
        vm.noteCourse(l)
        val cur = vm.myLoc
        vm.myLoc = l.latitude to l.longitude
        if (cur == null || cur != vm.myLoc) vm.onFix()
    }
}
