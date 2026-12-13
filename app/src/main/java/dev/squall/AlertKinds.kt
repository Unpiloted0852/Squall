package dev.squall

import android.content.SharedPreferences
import dev.squall.data.Alert

/** The kinds of warning a user can choose to be alerted for, whoever issued them. */
enum class AlertKind(val label: String) {
    TORNADO("Tornado"),
    THUNDER("Thunderstorms and hail"),
    WIND("Wind"),
    RAIN("Heavy rain and floods"),
    SNOW("Snow, ice and avalanches"),
    COLD("Frost and cold"),
    HEAT("Heat and wildfire"),
    FOG("Fog"),
    MARINE("Coast and sea"),
    ;

    companion object {
        /** NWS event name, or the issuer's hazard group (DWD, MeteoAlarm), to a kind; null for anything else. */
        fun of(event: String?, group: String?): AlertKind? = when (group) {
            null -> when (event) {
                "Tornado Warning" -> TORNADO
                "Severe Thunderstorm Warning" -> THUNDER
                "Flash Flood Warning" -> RAIN
                "Snow Squall Warning" -> SNOW
                "Extreme Wind Warning" -> WIND
                "Special Marine Warning" -> MARINE
                else -> null
            }
            "TORNADO" -> TORNADO
            "THUNDERSTORM", "HAIL" -> THUNDER
            "WIND", "POWERLINEVIBRATION" -> WIND
            "RAIN", "THAW" -> RAIN
            "SNOWFALL", "GLAZE", "SLIPPERINESS" -> SNOW
            "FROST" -> COLD
            "HEAT", "UV" -> HEAT
            "FOG" -> FOG
            // MeteoAlarm's awareness types.
            "MA:wind" -> WIND
            "MA:thunderstorm" -> THUNDER
            "MA:rain", "MA:flooding", "MA:rain-flood" -> RAIN
            "MA:snow-ice", "MA:avalanches" -> SNOW
            "MA:low-temperature" -> COLD
            "MA:high-temperature", "MA:forest-fire", "MA:drought" -> HEAT
            "MA:fog" -> FOG
            "MA:coastalevent", "MA:marine-hazard" -> MARINE
            else -> null
        }

        fun of(a: Alert) = of(a.event, a.group)
    }
}

/**
 * Which warnings sound an alert: the kinds turned off, and for warnings ranked by colour (Europe)
 * the lowest level that counts. NWS warnings are all short-fuse and severe, so only kind applies.
 */
class AlertPrefs(val off: Set<AlertKind>, val minLevel: Int) {
    fun wants(kind: AlertKind?, level: Int): Boolean =
        (kind == null || kind !in off) && (level == 0 || level >= minLevel)

    fun wants(a: Alert) = wants(AlertKind.of(a), a.level)

    companion object {
        const val OFF = "alertKindsOff"
        const val MIN_LEVEL = "alertMinLevel"
        /** Orange and up: yellow warnings (frost, light snow) can stand for days. */
        const val DEFAULT_MIN_LEVEL = 2

        fun read(p: SharedPreferences) = AlertPrefs(
            p.getStringSet(OFF, emptySet())!!.mapNotNull { n -> AlertKind.entries.firstOrNull { it.name == n } }.toSet(),
            p.getInt(MIN_LEVEL, DEFAULT_MIN_LEVEL),
        )
    }
}
