package dev.squall

import dev.squall.data.Crop
import dev.squall.data.Mrms
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.zip.GZIPInputStream

/** Decodes a saved MRMS file; skipped unless MRMS_FILE points at one. */
class MrmsCheck {
    @Test fun cropMatchesFull() {
        val path = System.getenv("MRMS_FILE"); assumeTrue(path != null && File(path).exists())
        val m = Mrms.CONUS
        val parse = Mrms::class.java.getDeclaredMethod("parse", ByteArray::class.java, Long::class.javaPrimitiveType).apply { isAccessible = true }
        val raw = parse.invoke(m, GZIPInputStream(File(path!!).inputStream()).readBytes(), 0L) as Mrms.Raw
        val frame = Mrms::class.java.declaredMethods.first { it.name == "frame" && it.parameterCount == 3 }.apply { isAccessible = true }
        fun dec(c: Crop): dev.squall.data.RadarFrame {
            val t = System.nanoTime(); val f = frame.invoke(m, raw, "k", c) as dev.squall.data.RadarFrame
            println("crop ${c.id}: ${"%.0f".format((System.nanoTime() - t) / 1e6)} ms"); return f
        }
        repeat(2) { dec(Crop(0, 0, 7000, 3500, 4, intArrayOf(0, 0, 7000, 3500))) }
        val full = dec(Crop(0, 0, 7000, 3500, 1, intArrayOf(0, 0, 7000, 3500)))
        for (c in listOf(Crop(3000, 1500, 4000, 2200, 1, intArrayOf(0, 0, 0, 0)), Crop(5000, 2600, 6200, 3300, 1, intArrayOf(0, 0, 0, 0)), Crop(100, 40, 900, 700, 1, intArrayOf(0, 0, 0, 0)))) {
            dec(c); val p = dec(c)
            var diff = 0; var echo = 0
            for (y in c.r0 until c.r1) for (x in c.c0 until c.c1) {
                val a = full.data[y * 7000 + x]; val b = p.data[(y - c.r0) * (c.c1 - c.c0) + (x - c.c0)]
                if (a != b) diff++; if (b.toInt() != 0) echo++
            }
            println("  $echo cells with echo, $diff differ"); assertEquals(0, diff)
        }
    }
}
