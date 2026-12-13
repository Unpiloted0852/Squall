package dev.squall

import dev.squall.data.DwdFeed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class DwdFeedTest {
    private fun cap(severity: String = "Moderate", expires: String = "2099-01-01T00:00:00+01:00", msgType: String = "Alert") = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <alert xmlns="urn:oasis:names:tc:emergency:cap:1.2">
          <identifier>2.49.0.0.276.0.DWD.PVW.1.test.ENG</identifier>
          <status>Actual</status>
          <msgType>$msgType</msgType>
          <info>
            <event>gale-force gusts</event>
            <severity>$severity</severity>
            <eventCode><valueName>GROUP</valueName><value>WIND</value></eventCode>
            <eventCode><valueName>AREA_COLOR</valueName><value>251 140 0</value></eventCode>
            <expires>$expires</expires>
            <headline>Official WARNING of GALE-FORCE GUSTS</headline>
            <description>Gusts up to 70 km/h &gt; ridges.</description>
            <instruction>Watch for falling branches.</instruction>
            <parameter><valueName>gusts</valueName><value>60-70 [km/h]</value></parameter>
            <area>
              <areaDesc>polygonal event area</areaDesc>
              <polygon>53.0,11.0 53.0,12.0 54.0,12.0 54.0,11.0 53.0,11.0</polygon>
            </area>
            <area>
              <polygon>50.0,8.0 50.0,10.0 52.0,10.0 52.0,8.0 50.0,8.0</polygon>
              <geocode><valueName>EXCLUDE_POLYGON</valueName><value>50.8,8.8 50.8,9.2 51.2,9.2 51.2,8.8 50.8,8.8</value></geocode>
            </area>
          </info>
        </alert>
    """.trimIndent()

    @Test fun parsesAWarning() {
        val a = DwdFeed.parse(cap())
        assertNotNull(a); a!!
        assertEquals("Gale-force gusts", a.event)
        assertEquals(2, a.level)
        assertEquals("WIND", a.group)
        assertEquals(0xFFFB8C00.toInt(), a.argb)
        assertEquals(listOf("Gusts 60-70 km/h"), a.tags)
        assertEquals("Gusts up to 70 km/h > ridges.", a.description)
        assertEquals(3, a.rings.size)
    }

    @Test fun holesAreLeftOut() {
        val a = DwdFeed.parse(cap())!!
        assertTrue(alertsAt(listOf(a), 50.5, 8.5).isNotEmpty())
        assertTrue(alertsAt(listOf(a), 51.0, 9.0).isEmpty())
        assertTrue(alertsAt(listOf(a), 53.5, 9.0).isEmpty())
        assertTrue(alertsAt(listOf(a), 53.5, 11.5).isNotEmpty())
    }

    @Test fun skipsExpiredAndCancelled() {
        assertNull(DwdFeed.parse(cap(expires = "2001-01-01T00:00:00+01:00")))
        assertNull(DwdFeed.parse(cap(msgType = "Cancel")))
    }

    @Test fun ranksByLevel() {
        val minor = DwdFeed.parse(cap(severity = "Minor"))!!
        val severe = DwdFeed.parse(cap(severity = "Severe"))!!
        val h = hazardsAt(listOf(minor, severe), null, null, 50.5, 8.5)
        assertEquals(listOf(3, 1), h.map { (it.ref as dev.squall.data.Alert).level })
    }

    /** Against a real file: DWD_ZIP=/path/to/Z_CAP_..._EN.zip */
    @Test fun realZip() {
        val path = System.getenv("DWD_ZIP")
        assumeTrue(path != null)
        val list = DwdFeed.parseZip(File(path!!).readBytes(), now = 0)
        println("DWD: ${list.size} warnings; " + list.groupingBy { "${it.event} L${it.level}" }.eachCount())
        assertTrue(list.isNotEmpty())
        assertTrue(list.all { it.rings.isNotEmpty() && it.level in 1..4 })
    }
}


class AlertPrefsTest {
    @Test fun kindsAndLevels() {
        val p = AlertPrefs(setOf(AlertKind.COLD), minLevel = 2)
        assertTrue(p.wants(AlertKind.WIND, 2))
        assertTrue(!p.wants(AlertKind.WIND, 1))
        assertTrue(!p.wants(AlertKind.COLD, 3))
        // NWS warnings carry no level: only the kind counts.
        assertTrue(p.wants(AlertKind.of("Tornado Warning", null), 0))
        assertEquals(AlertKind.COLD, AlertKind.of("frost", "FROST"))
        assertEquals(AlertKind.THUNDER, AlertKind.of(null, "HAIL"))
        // Anything unmapped still alerts, by level.
        assertTrue(p.wants(AlertKind.of("x", "OTHER"), 3))
    }
}
