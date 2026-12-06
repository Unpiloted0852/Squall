package dev.squall

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.squall.data.Product
import dev.squall.data.ProductKind
import java.util.Locale

/**
 * The units the user picked for distance, speed (radial velocity), height and temperature.
 * Values stay in their native units internally (km, kt, ft, °C); these convert for display only.
 * Compose state, so the screen redraws when a setting changes.
 */
object Units {
    enum class Dist(val label: String, val perKm: Double) { MI("mi", 0.621371), KM("km", 1.0), NM("nm", 1 / 1.852) }
    enum class Speed(val label: String, val perKt: Double) { KT("kt", 1.0), MPH("mph", 1.150779), MS("m/s", 0.514444), KMH("km/h", 1.852) }
    enum class Height(val label: String, val perFt: Double) { FT("ft", 1.0), M("m", 0.3048) }
    enum class Temp(val label: String) { F("°F"), C("°C") }

    var dist by mutableStateOf(Dist.MI); private set
    var speed by mutableStateOf(Speed.KT); private set
    var height by mutableStateOf(Height.FT); private set
    var temp by mutableStateOf(Temp.F); private set

    private var loaded = false

    fun init(ctx: Context) {
        if (loaded) return
        loaded = true
        val p = prefs(ctx)
        // First run: US customary in the US (and the two other countries that use it), metric elsewhere.
        val us = Locale.getDefault().country in setOf("US", "LR", "MM")
        dist = Dist.entries.getOrNull(p.getInt("unitDist", -1)) ?: if (us) Dist.MI else Dist.KM
        speed = Speed.entries.getOrNull(p.getInt("unitSpeed", -1)) ?: if (us) Speed.KT else Speed.MS
        height = Height.entries.getOrNull(p.getInt("unitHeight", -1)) ?: if (us) Height.FT else Height.M
        temp = Temp.entries.getOrNull(p.getInt("unitTemp", -1)) ?: if (us) Temp.F else Temp.C
    }

    fun setDist(ctx: Context, v: Dist) { dist = v; prefs(ctx).edit().putInt("unitDist", v.ordinal).apply() }
    fun setSpeed(ctx: Context, v: Speed) { speed = v; prefs(ctx).edit().putInt("unitSpeed", v.ordinal).apply() }
    fun setHeight(ctx: Context, v: Height) { height = v; prefs(ctx).edit().putInt("unitHeight", v.ordinal).apply() }
    fun setTemp(ctx: Context, v: Temp) { temp = v; prefs(ctx).edit().putInt("unitTemp", v.ordinal).apply() }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("squall", Context.MODE_PRIVATE)

    // ---- Distance (input km)

    fun distValue(km: Double) = km * dist.perKm
    /** "12 mi"; [decimals] for short distances such as the measuring tool. */
    fun dist(km: Double, decimals: Int = 0) = "%.${decimals}f %s".format(distValue(km), dist.label)

    // ---- Height (input ft)

    fun heightValue(ft: Double) = ft * height.perFt
    /** "12,500 ft" or "3,810 m". */
    fun height(ft: Double) = "%,.0f %s".format(heightValue(ft), height.label)

    // ---- Speed (input kt)

    fun speedValue(kt: Double) = kt * speed.perKt

    // ---- Temperature (input °C)

    fun temp(c: Double) = when (temp) {
        Temp.F -> "%.0f °F".format(c * 9 / 5 + 32)
        Temp.C -> "%.1f °C".format(c)
    }

    // ---- Radar products whose native unit we can convert

    /** Converts a product value from its native unit (VEL kt, ET kft) to the chosen one. */
    fun productValue(kind: ProductKind, v: Float): Float = when (kind) {
        ProductKind.VEL -> (v * speed.perKt).toFloat()
        ProductKind.ET -> if (height == Height.M) (v * 0.3048).toFloat() else v // kft → km
        else -> v
    }

    fun productUnit(p: Product): String = when (p.kind) {
        ProductKind.VEL -> speed.label
        ProductKind.ET -> if (height == Height.M) "km" else "kft"
        else -> p.unit
    }

    /** Legend tick marks as (position in native units, label in chosen units). */
    fun legendTicks(p: Product): List<Pair<Float, String>> {
        val native = p.legendTicks.map { it to "%.0f".format(it) }
        val step = when (p.kind) {
            ProductKind.VEL -> when (speed) { Speed.KT -> return native; Speed.MPH -> 50f; Speed.MS -> 25f; Speed.KMH -> 100f }
            ProductKind.ET -> if (height == Height.M) 3f else return native
            else -> return native
        }
        val factor = productValue(p.kind, 1f)
        val lo = p.legendMin * factor; val hi = p.legendMax * factor
        val out = ArrayList<Pair<Float, String>>()
        var t = Math.ceil((lo / step).toDouble()).toFloat() * step
        while (t <= hi) {
            // Keep the ends clear of the unit label and the bar's edge.
            if (t > lo + step * 0.3f && t < hi - step * 0.3f) out += (t / factor) to "%.0f".format(t)
            t += step
        }
        return out
    }
}
