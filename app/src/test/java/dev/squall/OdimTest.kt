package dev.squall

import dev.squall.data.ArraySource
import dev.squall.data.Hdf5
import dev.squall.data.Odim
import dev.squall.data.Products
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class OdimTest {
    private fun res(n: String) = javaClass.classLoader!!.getResourceAsStream(n)!!.readBytes()

    private fun sum(d: Hdf5.Data): Long { var s = 0L; for (i in 0 until d.count) s += d.int(i); return s }

    @Test fun dwdReflectivity() {
        val h = Hdf5(ArraySource(res("dwd_pcp_z.h5")))
        assertEquals("DBZH", h.attrs("dataset1/data1/what")["quantity"])
        val d = h.dataset("dataset1/data1/data")
        assertEquals(360L, d.dims[0]); assertEquals(720L, d.dims[1])
        assertEquals(658328L, sum(d)) // matches h5py
        val f = Odim.decode(h, "dataset1", "dataset1/data1", "k", Products.REF, 0)
        assertEquals(51.3112, f.lat, 1e-3)
        assertEquals(180.0, f.maxRangeKm.toDouble(), 0.5)
        assertEquals(0.8f, f.elevation, 0.05f)
        assertTrue(f.timeMs > 1_700_000_000_000L)
    }

    @Test fun dwdVelocity() {
        val h = Hdf5(ArraySource(res("dwd_vol_v.h5")))
        assertEquals(261479L, sum(h.dataset("dataset1/data1/data")))
        val f = Odim.decode(h, "dataset1", "dataset1/data1", "k", Products.VEL, 0)
        val vals = f.data.map { it.toInt() and 0xFF }.filter { it > 1 }.map { f.values[it] }
        println("DWD VEL n=${vals.size} ${vals.minOrNull()}..${vals.maxOrNull()} kt")
        assertTrue(vals.isNotEmpty())
    }

    /** Full FMI volume, when a local copy is given with -Dfmi.sample=path (too large to keep in the repo). */
    @Test fun fmiVolume() {
        val file = File(System.getProperty("fmi.sample") ?: return)
        if (!file.exists()) return
        val h = Hdf5(ArraySource(file.readBytes()))
        val sweeps = Odim.sweeps(h)
        assertEquals(13, sweeps.size)
        assertEquals("dataset1/data2", sweeps[0].data["DBZH"])
        assertEquals(3997176989L, sum(h.dataset("dataset1/data2/data")))
        assertEquals(1059197681L, sum(h.dataset("dataset9/data3/data")))
        val f = Odim.decode(h, "dataset1", "dataset1/data2", "k", Products.REF, 0)
        val vals = f.data.map { it.toInt() and 0xFF }.filter { it > 1 }.map { f.values[it] }
        println("FMI REF range=${f.maxRangeKm} n=${vals.size} max=${vals.maxOrNull()}")
        assertEquals(250.0, f.maxRangeKm.toDouble(), 1.0)
    }
}
