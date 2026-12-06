package dev.squall

import dev.squall.map.FillKind
import dev.squall.map.LabelKind
import dev.squall.map.LineKind
import dev.squall.map.TileBuilder
import dev.squall.map.TileId
import org.junit.Assert.assertTrue
import org.junit.Test

class TileTest {
    private fun res(n: String) = javaClass.classLoader!!.getResourceAsStream(n)!!.readBytes()

    @Test fun z10() {
        val t = TileBuilder.build(TileId(10, 234, 403), res("z10.pbf"))
        println("z10 fills=" + t.fills.mapValues { it.value.size / 6 } + " lines=" + t.lines.mapValues { it.value.size / 4 })
        println("labels=" + t.labels.take(12).map { "${it.kind}:${it.text}" })
        assertTrue((t.lines[LineKind.MOTORWAY]?.size ?: 0) > 100)
        assertTrue((t.lines[LineKind.RAMP]?.size ?: 0) > 0)
        assertTrue((t.fills[FillKind.WATER]?.size ?: 0) > 0)
        assertTrue(t.labels.any { it.kind == LabelKind.CITY })
        // Every vertex inside the tile's buffer zone.
        t.lines.values.forEach { a -> a.forEach { assertTrue(it in -0.2f..1.2f) } }
    }

    @Test fun z14() {
        val t = TileBuilder.build(TileId(14, 3753, 6463), res("z14.pbf"))
        println("z14 fills=" + t.fills.mapValues { it.value.size / 6 } + " lines=" + t.lines.mapValues { it.value.size / 4 })
        assertTrue((t.fills[FillKind.BUILDING]?.size ?: 0) > 0)
        assertTrue((t.lines[LineKind.MINOR]?.size ?: 0) > 0)
    }
}
