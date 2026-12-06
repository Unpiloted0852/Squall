package dev.squall

import dev.squall.data.Level3
import dev.squall.data.Products
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TdwrTest {
    private fun res(n: String) = javaClass.classLoader!!.getResourceAsStream(n)!!.readBytes()

    @Test fun reflectivity() {
        val f = Level3.decode(res("tz0.bin"), "OKC_TZ0", Products.REF, 0)
        println("TZ0 bins=${f.nBins} binKm=${f.binKm} range=${f.maxRangeKm} elev=${f.elevation} max=${f.data.maxOf { it.toInt() and 0xFF }.let { f.values[it] }}")
        assertEquals(35.276, f.lat, 0.001)
        assertEquals(88.8, f.maxRangeKm.toDouble(), 1.0)
        assertTrue(f.values[2] < -30f && f.values[200] > 60f)
    }

    @Test fun velocity() {
        val f = Level3.decode(res("tv0.bin"), "OKC_TV0", Products.VEL, 0)
        val vals = f.data.map { it.toInt() and 0xFF }.filter { it > 1 }.map { f.values[it] }
        println("TV0 n=${vals.size} min=${vals.min()} max=${vals.max()} kt")
        assertTrue(f.folded[1])
        assertTrue(vals.max() < 130f && vals.min() > -130f)
    }

    @Test fun longRange() {
        val f = Level3.decode(res("tzl.bin"), "OKC_TZL", Products.REF, 0)
        assertEquals(417.0, f.maxRangeKm.toDouble(), 2.0)
    }

    @Test fun codes() {
        assertEquals("TZ0", Products.l3Code(Products.REF, "N0", true))
        assertEquals("TV2", Products.l3Code(Products.VEL, "N1", true))
        assertEquals(null, Products.l3Code(Products.CC, "N0", true))
        assertEquals(null, Products.l3Code(Products.REF, "NB", true))
        assertEquals("N0B", Products.l3Code(Products.REF, "N0", false))
    }
}
