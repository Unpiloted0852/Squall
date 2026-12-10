package dev.squall.widget

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Places by name from the phone's own geocoder. The Play build is sold, and Open-Meteo's free
 * geocoding API is for non-commercial use only, so this build doesn't call it.
 */
object PlaceSearch {
    const val CREDIT = "your phone's built-in geocoder"

    suspend fun search(ctx: Context, q: String): List<Place> {
        if (!Geocoder.isPresent()) throw IOException("No geocoder on this phone")
        val geocoder = Geocoder(ctx)
        val found: List<Address> = if (Build.VERSION.SDK_INT >= 33) {
            suspendCancellableCoroutine { cont ->
                geocoder.getFromLocationName(q, 8, object : Geocoder.GeocodeListener {
                    override fun onGeocode(addresses: MutableList<Address>) { if (cont.isActive) cont.resume(addresses) }
                    override fun onError(errorMessage: String?) {
                        if (cont.isActive) cont.resumeWithException(IOException(errorMessage ?: "Geocoder failed"))
                    }
                })
            }
        } else withContext(Dispatchers.IO) {
            @Suppress("DEPRECATION")
            geocoder.getFromLocationName(q, 8).orEmpty()
        }
        return found.filter { it.hasLatitude() && it.hasLongitude() }.map { a ->
            val name = a.locality ?: a.featureName ?: a.subAdminArea ?: a.adminArea ?: a.countryName ?: q
            val detail = listOfNotNull(a.adminArea, a.countryName).filter { it.isNotBlank() && it != name }.distinct().joinToString(", ")
            Place(name, detail, a.latitude, a.longitude)
        }.distinctBy { Triple(it.name, it.detail, "%.2f,%.2f".format(java.util.Locale.US, it.lat, it.lon)) }
    }
}
