package dev.squall

import dev.squall.data.Glm
import dev.squall.data.Level3
import dev.squall.data.Products
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DecodeTest {
    private fun res(n: String) = javaClass.classLoader!!.getResourceAsStream(n)!!.readBytes()

    @Test fun reflectivity() {
        val f = Level3.decode(res("n0b.bin"), "TLX_N0B", Products.REF, 0)
        assertEquals(720, f.nRadials); assertEquals(1840, f.nBins)
        assertEquals(35.333, f.lat, 1e-3); assertEquals(0.5f, f.elevation)
        assertEquals(-32f, f.values[2], 1e-3f)
        assertTrue((0 until 3600).all { f.azIndex[it] >= 0 })
        val used = f.data.count { (it.toInt() and 0xFF) >= 2 }
        println("REF gates with data: $used, max dBZ ${f.data.maxOf { f.values[it.toInt() and 0xFF].takeIf { v -> !v.isNaN() } ?: -99f }}")
    }

    @Test fun velocityAndVil() {
        val v = Level3.decode(res("n0g.bin"), "TLX_N0G", Products.VEL, 0)
        assertEquals(1200, v.nBins); assertTrue(v.folded[1])
        assertEquals(-63.5f * 1.943844f, v.values[2], 0.01f)
        val d = Level3.decode(res("dvl.bin"), "TLX_DVL", Products.VIL, 0)
        assertEquals(460, d.nBins); assertEquals(1f, d.binKm)
        println("VIL level 20 -> ${d.values[20]}  level 100 -> ${d.values[100]}  level 254 -> ${d.values[254]}")
    }

    @Test fun glm() {
        val t0 = Glm.startTimeMs("OR_GLM-L2-LCFA_G19_s20263392219200_e20263392219400_c20263392219417.nc")!!
        val fl = Glm.parse(res("glm.nc"), t0)
        println("GLM flashes: ${fl.size}, first ${fl[0].lat},${fl[0].lon} dt=${(fl[0].timeMs - t0) / 1000.0}s")
        assertEquals(34.48518f, fl[0].lat, 1e-4f)
        assertEquals(-100.12255f, fl[0].lon, 1e-4f)
        assertTrue(fl.all { it.timeMs - t0 in -6000..21000 })
    }
}

class Level2Test {
    private fun res(n: String) = javaClass.classLoader!!.getResourceAsStream(n)!!.readBytes()

    @Test fun chunkAndSweep() {
        val b = res("l2chunk.bin")
        val ref = dev.squall.data.Level2.parseChunk(b, dev.squall.data.Level2.encodingFor(dev.squall.data.ProductKind.REF)!!)
        val cc = dev.squall.data.Level2.parseChunk(b, dev.squall.data.Level2.encodingFor(dev.squall.data.ProductKind.CC)!!)
        val zdr = dev.squall.data.Level2.parseChunk(b, dev.squall.data.Level2.encodingFor(dev.squall.data.ProductKind.ZDR)!!)
        assertEquals(120, ref.size); assertEquals(120, cc.size); assertEquals(120, zdr.size)
        assertEquals(1832, ref[0].codes.size); assertEquals(2125, ref[0].firstGateM)
        assertEquals(35.333, ref[0].lat, 1e-3); assertEquals(212, ref[0].vcp)
        val t = java.util.Date(ref[0].timeMs)
        println("L2 first radial az=${ref[0].az} elev=${ref[0].elevAngle} time=$t height=${ref[0].heightFt}ft")
        // Seed from Level 3 then paint live radials over it.
        val l3 = dev.squall.data.Level3.decode(res("n0b.bin"), "TLX_N0B", dev.squall.data.Products.REF, 1_000L)
        val sweep = dev.squall.data.LiveSweep(dev.squall.data.Products.REF, 0.5f)
        sweep.seed(l3)
        assertEquals(1f, sweep.filledFraction(), 0.01f)
        assertTrue(sweep.add(ref))
        val f = sweep.toFrame(l3.values, l3.folded, l3.palette)
        // The same location must read similar values in the live frame and the Level 3 frame.
        var same = 0; var both = 0
        for (az in listOf(100.2, 200.7, 300.1)) for (r in 20..200 step 10) {
            val a = l3.levelAt(r.toDouble(), az); val c = f.levelAt(r.toDouble(), az)
            if (a >= 2 && c >= 2) { both++; if (kotlin.math.abs(a - c) <= 1) same++ }
        }
        println("seeded vs L3 agreement: $same / $both")
        assertTrue(both == 0 || same == both)
    }
}
