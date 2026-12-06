package dev.squall

import dev.squall.data.Crop
import dev.squall.data.Laea
import dev.squall.data.Opera
import dev.squall.data.FrameRef
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Decodes a saved OPERA composite; skipped unless -Dopera.file points at one. */
class OperaCheck {
    @Test fun projection() {
        val p = Laea(55.0, 10.0)
        // Grid corners from the file's own metadata land on the grid's corners.
        val ul = p.fwd(67.0228327624372, -39.5357864125034)
        assertEquals(-1_950_000.0, ul[0], 1.0); assertEquals(2_100_000.0, ul[1], 1.0)
        val lr = p.fwd(31.987650276733, 29.421038635578)
        assertEquals(1_850_000.0, lr[0], 1.0); assertEquals(-2_300_000.0, lr[1], 1.0)
        val back = p.inv(lr[0], lr[1])
        assertEquals(31.987650276733, back[0], 1e-6); assertEquals(29.421038635578, back[1], 1e-6)
    }

    @Test fun decode() {
        val path = System.getProperty("opera.file") ?: System.getenv("OPERA_FILE")
        assumeTrue(path != null && File(path).exists())
        val b = File(path!!).readBytes()
        for (crop in listOf(Crop(0, 0, 3800, 4400, 4, intArrayOf(0, 0, 3800, 4400)), Crop(1500, 2000, 2300, 2800, 1, intArrayOf(1500, 2000, 2300, 2800)))) {
            val t = System.nanoTime()
            val f = Opera.unpack(b, FrameRef("x", 0), crop)
            val n = f.data.count { it.toInt() != 0 }
            val ms = (System.nanoTime() - t) / 1e6
            println("crop ${crop.id}: ${f.nBins}x${f.nRadials}, $n cells with echo, ${"%.0f".format(ms)} ms, centre ${f.lat},${f.lon}")
            assert(n > 0)
        }
    }
}
