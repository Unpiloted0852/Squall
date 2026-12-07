package dev.squall

import dev.squall.data.StormProducts
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Decodes saved NWS storm products; skipped unless STORM_DIR points at them. */
class StormCheck {
    @Test fun decode() {
        val dir = System.getenv("STORM_DIR")?.let(::File)
        assumeTrue(dir != null && dir.isDirectory)
        fun f(n: String) = File(dir, n).takeIf { it.exists() }?.readBytes()
        val s = StormProducts.decode("KLVX", f("tg_klvx_58sti")!!, f("tg_klvx_p59hi"), f("TLX_NMD_2024_05_06_23_23_14"), f("LZK_NTV_2022_03_30_18_19_39"), now = 0L)!!
        println("cells ${s.cells.size}")
        s.cells.take(5).forEach { c -> println("CELL ${c.id} %.3f,%.3f past ${c.past.size} fcst ${c.forecast.size} motion ${c.motionFromDeg}/${c.motionKt} dbz ${c.maxDbz}@${c.maxDbzHeightKft} hail ${c.posh}/${c.poh} ${c.hailSize}".format(c.pos.first, c.pos.second)) }
        s.mesos.forEach { println("MESO ${it.id} sr ${it.strengthRank} storm ${it.stormId} %.3f,%.3f".format(it.pos.first, it.pos.second)) }
        println("TVS ${s.tvs.size}")
    }
}
