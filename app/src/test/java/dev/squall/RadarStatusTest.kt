package dev.squall

import dev.squall.data.RadarStatus
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.time.OffsetDateTime

class RadarStatusTest {
    private fun station(id: String, last: String?, status: String = "Operate") = """
        {"properties": {"id": "$id", "latency": ${if (last == null) "null" else """{"levelTwoLastReceivedTime": "$last"}"""},
         "rda": {"properties": {"status": "$status"}}}}"""

    @Test fun silentRadarsAreDown() {
        val now = OffsetDateTime.parse("2026-12-16T05:00:00+00:00").toInstant().toEpochMilli()
        val json = """{"features": [${listOf(
            station("KOK", "2026-12-16T04:58:00+00:00"),
            // Says it's operating, but nothing for 11 hours.
            station("KJKL", "2026-12-15T18:00:00+00:00"),
            station("KTLH", "2026-12-16T00:00:00+00:00", "Start-Up"),
            station("RODN", null),
        ).joinToString(",")}]}"""
        assertEquals(setOf("KJKL", "KTLH"), RadarStatus.parse(json, now))
    }

    @Test fun learnedOutagesExpire() {
        RadarStatus.markNoData("NLDHL", now = 1_000)
        assertEquals(true, "NLDHL" in RadarStatus.down(now = 2_000))
        assertEquals(false, "NLDHL" in RadarStatus.down(now = 1_000 + 21 * 60_000))
        RadarStatus.markNoData("NLDHL", now = 1_000); RadarStatus.markOk("NLDHL")
        assertEquals(false, "NLDHL" in RadarStatus.down(now = 2_000))
    }

    /** RADARS_JSON=/path/to/radar/stations.json (from api.weather.gov) */
    @Test fun realList() {
        val f = System.getenv("RADARS_JSON"); assumeTrue(f != null)
        println("down: " + RadarStatus.parse(File(f!!).readText(), System.currentTimeMillis()).sorted())
    }
}
