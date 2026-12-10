package dev.squall.widget

import android.content.Context
import dev.squall.data.Net
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URLEncoder

/** Places by name from Open-Meteo's geocoder (GeoNames data, no key). Free builds only. */
object PlaceSearch {
    const val CREDIT = "Open-Meteo geocoding (GeoNames)"

    suspend fun search(@Suppress("UNUSED_PARAMETER") ctx: Context, q: String): List<Place> = withContext(Dispatchers.IO) {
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
}
