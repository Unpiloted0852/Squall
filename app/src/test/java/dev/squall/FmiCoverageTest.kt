package dev.squall

import dev.squall.data.Fmi
import dev.squall.map.Coverage
import dev.squall.map.Site
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FmiCoverageTest {
    @Test fun readsStrikesInTheNordicArea() {
        val xml = """
            <BsWfs:BsWfsElement gml:id="a"><BsWfs:Location><gml:Point><gml:pos>60.17000 24.94000 </gml:pos></gml:Point></BsWfs:Location>
            <BsWfs:Time>2026-07-15T12:17:18Z</BsWfs:Time><BsWfs:ParameterName>peak_current</BsWfs:ParameterName><BsWfs:ParameterValue>-12</BsWfs:ParameterValue></BsWfs:BsWfsElement>
            <BsWfs:BsWfsElement gml:id="b"><BsWfs:Location><gml:Point><gml:pos>51.37280 18.85510</gml:pos></gml:Point></BsWfs:Location>
            <BsWfs:Time>2026-07-15T12:17:20Z</BsWfs:Time><BsWfs:ParameterName>peak_current</BsWfs:ParameterName><BsWfs:ParameterValue>174</BsWfs:ParameterValue></BsWfs:BsWfsElement>
        """
        val f = Fmi.parse(xml)
        // The Polish strike is outside where the network detects well: Meteosat covers it.
        assertEquals(1, f.size)
        assertEquals(60.17f, f[0].lat, 1e-4f); assertEquals(24.94f, f[0].lon, 1e-4f)
        assertEquals(1_784_117_838_000L, f[0].timeMs)
    }

    @Test fun nordicArea() {
        assertTrue(Fmi.covers(60.2, 24.9))   // Helsinki
        assertTrue(Fmi.covers(59.3, 18.1))   // Stockholm
        assertFalse(Fmi.covers(52.5, 13.4))  // Berlin
        assertTrue(Fmi.near(52.5, 13.4))     // ...but near enough to fetch
        assertFalse(Fmi.near(41.9, 12.5))    // Rome
    }

    @Test fun coverageFollowsTheRadars() {
        val tlx = Site("KTLX", "Oklahoma City", "OK", 35.33, -97.28, 1200.0)
        val de = Site("DEESS", "Essen", "", 51.41, 6.97, 600.0)
        val sites = listOf(tlx, de)
        assertTrue(Coverage.covered(sites, 39.0, -95.0))   // Kansas, inside NEXRAD's reach
        assertFalse(Coverage.covered(sites, 45.0, -95.0))  // well beyond it
        assertTrue(Coverage.covered(sites, 50.9, 4.4))     // Brussels from Essen
        assertFalse(Coverage.covered(sites, 48.9, 2.35))   // Paris: too far for Essen
        // 72 triangles of 3 points per radar.
        assertEquals(2 * 72 * 6, Coverage.triangles(sites).size)
    }
}
