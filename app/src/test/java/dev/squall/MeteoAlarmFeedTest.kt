package dev.squall

import dev.squall.data.MeteoAlarmFeed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class MeteoAlarmFeedTest {
    private val areas = mapOf("FR035" to listOf(listOf(45.5 to 6.0, 45.5 to 7.0, 46.5 to 7.0, 46.5 to 6.0, 45.5 to 6.0)))

    private fun entry(title: String, geo: String, cap: String = "https://feeds.meteoalarm.org/api/v1/warnings/feeds-france/abc",
                      expires: String = "2099-01-01T00:00:00+00:00", type: String = "Alert", area: String = "Haute-Savoie") = """
      <entry>
        $geo
        <cap:areaDesc>$area</cap:areaDesc>
        <cap:sent>2026-12-13T05:01:30+00:00</cap:sent>
        <cap:expires>$expires</cap:expires>
        <cap:onset>2026-12-13T23:00:00+00:00</cap:onset>
        <cap:message_type>$type</cap:message_type>
        <cap:status>Actual</cap:status>
        <link type="application/cap+xml" href="$cap"/>
        <title>$title</title>
      </entry>"""

    private val emma = """<link title="Haute-Savoie" href="https://meteoalarm.org?geocode=EMMA_ID:FR035" hreflang="en"/>"""
    private val poly = """<cap:polygon>53.0,4.7 53.2,4.7 53.2,4.9 53.0,4.9 53.0,4.7</cap:polygon>"""

    @Test fun parsesEntries() {
        val xml = "<feed>" + entry("Orange Avalanches Warning issued for France - Haute-Savoie", emma) +
            entry("Yellow Wind Warning issued for The Netherlands - Texel", poly, cap = "x2") +
            entry("Green Wind Warning issued for France - Haute-Savoie", emma, cap = "x3") +
            entry("Red Rain Warning issued for France - Haute-Savoie", emma, cap = "x4", expires = "2001-01-01T00:00:00+00:00") +
            entry("Red Rain Warning issued for France - Haute-Savoie", emma, cap = "x5", type = "Cancel") + "</feed>"
        val list = MeteoAlarmFeed.parse(xml, "France", areas, now = 1_765_000_000_000)
        assertEquals(2, list.size)
        val av = list.first { it.level == 2 }
        assertEquals("Avalanche warning", av.event)
        assertEquals("MA:avalanches", av.group)
        assertEquals(AlertKind.SNOW, AlertKind.of(av))
        assertEquals("Orange Avalanches Warning issued for France", av.headline)
        assertTrue(av.source!!.startsWith("EUMETNET – MeteoAlarm"))
        assertTrue(av.tags.any { it.startsWith("Issued ") })
        assertTrue(av.sentMs > 0)
        assertTrue(alertsAt(list, 46.0, 6.5).isNotEmpty())
        // Its own polygon when it has one.
        assertTrue(alertsAt(list, 53.1, 4.8).any { it.level == 1 })
    }

    @Test fun mergesAreasOfOneWarning() {
        val more = areas + ("FR036" to listOf(listOf(44.0 to 6.0, 44.0 to 7.0, 45.0 to 7.0, 45.0 to 6.0, 44.0 to 6.0)))
        val xml = "<feed>" + entry("Yellow Wind Warning issued for France - A", emma) +
            entry("Yellow Wind Warning issued for France - B", emma.replace("FR035", "FR036"), area = "Hautes-Alpes") + "</feed>"
        val list = MeteoAlarmFeed.parse(xml, "France", more, now = 0)
        assertEquals(1, list.size)
        assertEquals(2, list[0].rings.size)
    }

    @Test fun repeatedAreasDontCancel() {
        val xml = "<feed>" + entry("Yellow Wind Warning issued for France - A", emma) + entry("Yellow Wind Warning issued for France - A", emma, cap = "y") + "</feed>"
        val list = MeteoAlarmFeed.parse(xml, "France", areas, now = 0)
        assertTrue(alertsAt(list, 46.0, 6.5).isNotEmpty())
    }

    @Test fun picksEnglishDetail() {
        val d = MeteoAlarmFeed.parseDetail("""<alert><info><language>nl-NL</language><headline>Code geel</headline><senderName>KNMI</senderName></info>
            <info><language>en-GB</language><headline>Code yellow</headline><description>Strong gusts.</description>
            <instruction>Secure loose items|Stay inside</instruction><senderName>KNMI Royal Netherlands Meteorological Institute</senderName></info></alert>""")!!
        assertEquals("Code yellow", d.headline)
        assertEquals("Secure loose items\nStay inside", d.instruction)
        assertEquals("KNMI Royal Netherlands Meteorological Institute", d.sender)
    }

    @Test fun everyCountryOnTheMap() {
        // A view of the Black Sea coast: Romania, Bulgaria, Moldova and Ukraine are all on screen,
        // even with the centre out at sea, far from Romania.
        val slugs = MeteoAlarmFeed.countriesFor(doubleArrayOf(41.0, 48.0, 25.0, 36.0), emptyList()).map { it.slug }
        assertTrue(slugs.containsAll(listOf("romania", "bulgaria", "moldova", "ukraine")))
        assertTrue("cyprus" !in slugs)
        // Cyprus from the phone's position alone, with no map.
        assertEquals(listOf("cyprus"), MeteoAlarmFeed.countriesFor(null, listOf(35.0 to 33.4)).map { it.slug })
        // All of Europe on screen: capped, nearest the centre first.
        val all = MeteoAlarmFeed.countriesFor(doubleArrayOf(30.0, 72.0, -25.0, 45.0), emptyList())
        assertEquals(10, all.size)
    }

    @Test fun countriesRoundTheMapComeAfterThoseOnIt() {
        // Zoomed in on Bucharest: Romania first, then its neighbours from the margin.
        val view = doubleArrayOf(44.2, 44.7, 25.8, 26.4)
        val ahead = dev.squall.map.Prefetch.expand(view)
        val c = MeteoAlarmFeed.countriesFor(view, emptyList(), ahead = ahead).map { it.slug }
        assertEquals("romania", c.first())
        assertTrue(c.containsAll(listOf("bulgaria", "moldova", "serbia")))
        assertTrue(c.size <= 16)
    }

    @Test fun countriesNearAPoint() {
        assertEquals("netherlands", MeteoAlarmFeed.countriesNear(listOf(52.37 to 4.9)).first().slug)
        assertTrue(MeteoAlarmFeed.countriesNear(listOf(39.0 to -95.0)).isEmpty())
        assertTrue(MeteoAlarmFeed.countries.none { it.slug == "germany" })
    }

    /** The real asset and feeds: MA_DIR=/dir/with/a-<country>.xml */
    @Test fun realFeeds() {
        val dir = System.getenv("MA_DIR"); assumeTrue(dir != null)
        val areas = MeteoAlarmFeed.readAreas(File("src/main/assets/emma.bin").readBytes())
        assertTrue(areas.size > 1500)
        for (f in File(dir!!).listFiles { f -> f.name.startsWith("a-") }!!) {
            val list = MeteoAlarmFeed.parse(f.readText(), f.name, areas, now = 0)
            println("${f.name}: ${list.size} warnings " + list.groupingBy { "${it.event} L${it.level}" }.eachCount())
        }
    }
}

class MeteoAlarmRealNlTest {
    @Test fun texel() {
        val f = System.getenv("MA_NL"); assumeTrue(f != null)
        val areas = MeteoAlarmFeed.readAreas(File("src/main/assets/emma.bin").readBytes())
        val list = MeteoAlarmFeed.parse(File(f!!).readText(), "NL", areas)
        for (a in list) println("${a.event} L${a.level} rings=${a.rings.size} ${a.description.take(80)}")
        for ((la, lo) in listOf(53.4 to 4.3, 52.9 to 4.0, 53.6 to 5.5)) println("$la,$lo -> " + alertsAt(list, la, lo).map { it.description.take(40) })
    }
}
