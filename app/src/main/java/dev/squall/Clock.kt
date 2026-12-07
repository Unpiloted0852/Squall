package dev.squall

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * How every clock time in the app is shown: 12 or 24 hour, in the phone's time zone, the
 * selected radar's time zone, or UTC. Compose state, so the screen redraws when a setting changes.
 */
object Clock {
    enum class Zone(val label: String) { PHONE("Phone"), STATION("Radar"), UTC("UTC") }

    var use24 by mutableStateOf(false); private set
    var zone by mutableStateOf(Zone.PHONE); private set
    /** IANA time zone of the selected radar, e.g. America/Chicago. */
    var stationTz by mutableStateOf<String?>(null)

    private var loaded = false

    fun init(ctx: Context) {
        if (loaded) return
        loaded = true
        val p = prefs(ctx)
        use24 = if (p.contains("clock24")) p.getBoolean("clock24", false) else android.text.format.DateFormat.is24HourFormat(ctx)
        zone = Zone.entries.getOrNull(p.getInt("clockZone", 0)) ?: Zone.PHONE
    }

    fun set24(ctx: Context, on: Boolean) { use24 = on; prefs(ctx).edit().putBoolean("clock24", on).apply() }
    fun setZone(ctx: Context, z: Zone) { zone = z; prefs(ctx).edit().putInt("clockZone", z.ordinal).apply() }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("squall", Context.MODE_PRIVATE)

    private fun zoneId(): ZoneId = when (zone) {
        Zone.UTC -> ZoneOffset.UTC
        Zone.STATION -> stationTz?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneId.systemDefault()
        Zone.PHONE -> ZoneId.systemDefault()
    }

    /** Which zone the times are in, for a suffix: "Z" or "UTC", the radar's zone abbreviation, or nothing. */
    private fun suffix(ms: Long, z: ZoneId): String = when (zone) {
        Zone.UTC -> if (use24) "Z" else " UTC"
        Zone.STATION -> " " + abbrev(ms, z)
        Zone.PHONE -> ""
    }

    /** "CST", "CET"; Android has no US abbreviation for many zones, so try British, then fall back to "UTC+1". */
    private fun abbrev(ms: Long, z: ZoneId): String {
        val t = Instant.ofEpochMilli(ms)
        for (loc in arrayOf(Locale.US, Locale.UK)) {
            val a = DateTimeFormatter.ofPattern("zzz", loc).withZone(z).format(t)
            if (!a.startsWith("GMT") && !a.startsWith("UTC") && a.length <= 5) return a
        }
        val sec = z.rules.getOffset(t).totalSeconds
        if (sec == 0) return "UTC"
        val h = kotlin.math.abs(sec) / 3600; val m = kotlin.math.abs(sec) % 3600 / 60
        return "UTC" + (if (sec < 0) "−" else "+") + h + (if (m > 0) ":%02d".format(m) else "")
    }

    private fun fmt(ms: Long, datePart: String, seconds: Boolean, withZone: Boolean): String {
        val z = zoneId()
        val t = if (use24) (if (seconds) "HH:mm:ss" else "HH:mm") else (if (seconds) "h:mm:ss a" else "h:mm a")
        val s = DateTimeFormatter.ofPattern(datePart + t, Locale.US).withZone(z).format(Instant.ofEpochMilli(ms))
        return when {
            withZone -> s + suffix(ms, z)
            // Even where space is tight, mark UTC so it can't be mistaken for local time.
            zone == Zone.UTC -> s + if (use24) "Z" else " Z"
            else -> s
        }
    }

    /** "11:04 PM", "23:04", "05:04Z" or "11:04 PM CST". [withZone] = false leaves off the zone for tight spots. */
    fun time(ms: Long, seconds: Boolean = false, withZone: Boolean = true) = fmt(ms, "", seconds, withZone)
    /** "Sat 11:04 PM". */
    fun dayTime(ms: Long) = fmt(ms, "EEE ", false, true)
    /** The time, with the weekday in front when it isn't today: "6:00 AM" or "Mon 6:00 AM". */
    fun timeSoon(ms: Long, withZone: Boolean = false): String {
        val z = zoneId()
        val sameDay = Instant.ofEpochMilli(ms).atZone(z).toLocalDate() == Instant.now().atZone(z).toLocalDate()
        return fmt(ms, if (sameDay) "" else "EEE ", false, withZone)
    }
    /** "Dec 5, 11:04 PM". */
    fun dateTime(ms: Long) = fmt(ms, "MMM d, ", false, true)
}
