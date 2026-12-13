package dev.squall

import dev.squall.data.Mtg
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MtgTest {
    @Test fun coversEuropeButLeavesTheAmericasToGoes() {
        assertTrue(Mtg.covers(48.1, 11.6))   // Munich
        assertTrue(Mtg.covers(-1.3, 36.8))   // Nairobi
        assertFalse(Mtg.covers(39.0, -95.0)) // Kansas
        assertFalse(Mtg.covers(35.7, 139.7)) // Tokyo
    }

    @Test fun tilesSnapToTwentyDegrees() {
        assertEquals(40 to 0, Mtg.tileOf(48.1, 11.6))
        assertEquals(-20 to 20, Mtg.tileOf(-1.3, 36.8))
        assertEquals(setOf(40 to 0), Mtg.tilesAround(listOf(48.1 to 11.6)))
        // Near a corner, 6° out each way reaches the neighbours too.
        assertEquals(setOf(20 to 0, 20 to -20, 40 to 0, 40 to -20), Mtg.tilesAround(listOf(41.0 to 2.0)))
        assertTrue(Mtg.tilesAround(listOf(39.0 to -95.0)).isEmpty())
    }

    @Test fun litCellsBecomeOneFlashPerBlock() {
        val px = IntArray(Mtg.PX * Mtg.PX)
        px[0] = 0xFFFFF9BD.toInt()                          // north-west corner
        px[Mtg.PX + 1] = 0xFFFFF9BD.toInt()                 // same block: no second flash
        px[(Mtg.PX - 1) * Mtg.PX + 10] = 0xFF800026.toInt() // south edge
        px[50] = 0x10FFFFFF                                 // nearly transparent: nothing
        val start = 1_000_000_000L
        val f = Mtg.flashes(px, 40, 0, start, start + 3_600_000L).sortedByDescending { it.lat }
        assertEquals(2, f.size)
        assertTrue(f[0].lat in 59.9f..60f && f[0].lon in 0f..0.1f)
        assertEquals(40.02f, f[1].lat, 0.001f); assertEquals(0.42f, f[1].lon, 0.001f)
        f.forEach { assertTrue(it.timeMs in start until start + Mtg.STEP_MS) }
        // A window still under way never puts a flash in the future.
        Mtg.flashes(px, 40, 0, start, start + 1000).forEach { assertTrue(it.timeMs <= start + 1000) }
    }

    @Test fun lateMapsCountFromWhenTheyArrived() {
        val m = Mtg.STEP_MS
        val lag = 11 * 60_000L
        // A window that ended 11 minutes ago came out just now; one still to come is capped at now.
        assertEquals(20 * m + m + lag, Mtg.publishedMs(20 * m, lag, 30 * m))
        assertEquals(25 * m, Mtg.publishedMs(24 * m, lag, 25 * m))
        val px = IntArray(Mtg.PX * Mtg.PX).also { it[0] = -1 }
        val f = Mtg.flashes(px, 40, 0, 20 * m, 30 * m, shownMs = 23 * m).single()
        assertEquals(23 * m, f.showMs)
        assertEquals(23 * m, f.seenMs)
        // A GOES flash is seen when it happened.
        assertEquals(5L, dev.squall.data.Flash(0f, 0f, 5L).seenMs)
    }

    @Test fun tilesRoundTheMapAreLoadedToo() {
        // Zoomed in on Rome: Rome's tile first, its neighbours from the margin next.
        val box = dev.squall.map.Prefetch.expand(doubleArrayOf(41.6, 42.2, 12.1, 12.9))
        val t = Mtg.tilesFor(box, emptyList()).toList()
        assertEquals(40 to 0, t.first())
        assertTrue(t.containsAll(listOf(20 to 0, 40 to 20, 20 to 20)))
        // Kansas: GOES covers it, so nothing from Meteosat.
        assertTrue(Mtg.tilesFor(dev.squall.map.Prefetch.expand(doubleArrayOf(38.0, 40.0, -96.0, -94.0)), emptyList()).isEmpty())
        // A map of the whole world still fetches a bounded number.
        assertTrue(Mtg.tilesFor(doubleArrayOf(-85.0, 85.0, -180.0, 180.0), emptyList()).size <= 16)
    }

    @Test fun prefetchMarginGrowsWithTheView() {
        val small = dev.squall.map.Prefetch.expand(doubleArrayOf(50.0, 51.0, 10.0, 11.0))
        assertEquals(42.0, small[0], 1e-9); assertEquals(59.0, small[1], 1e-9)
        assertEquals(2.0, small[2], 1e-9); assertEquals(19.0, small[3], 1e-9)
        val big = dev.squall.map.Prefetch.expand(doubleArrayOf(30.0, 60.0, -10.0, 30.0))
        assertEquals(0.0, big[0], 1e-9); assertEquals(85.0, big[1], 1e-9)
        assertEquals(-50.0, big[2], 1e-9); assertEquals(70.0, big[3], 1e-9)
    }

    @Test fun windowsCoverTheRequestedSpan() {
        val m = Mtg.STEP_MS
        assertEquals(listOf(10 * m, 11 * m, 12 * m), Mtg.steps(10 * m + 1, 12 * m))
        assertEquals(listOf(9 * m, 10 * m), Mtg.steps(10 * m - 1, 10 * m))
        assertTrue(Mtg.steps(0, 0).isEmpty())
    }

    @Test fun readsTheNewestWindowFromCapabilities() {
        val caps = """<Dimension name="time" default="2026-12-13T14:20:00Z" units="ISO8601" nearestValue="1">2025-05-30T15:00:00.000Z/2026-12-13T14:20:00.000Z/PT5M</Dimension>"""
        assertEquals(1_797_120_000_000L + 14 * 3_600_000L + 20 * 60_000L, Mtg.latestFrom(caps))
    }
}
