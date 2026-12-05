package dev.squall

import dev.squall.data.Level2
import dev.squall.data.LiveRadarFeed
import dev.squall.data.ProductKind
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Network check, run on demand with -Dsquall.live=1: follows KTLX's live stream for 25 s. */
class LiveStreamCheck {
    @Test fun followsStream() {
        assumeTrue(System.getProperty("squall.live") == "1")
        val t0 = System.currentTimeMillis()
        var chunks = 0; var radials = 0; var newestLag = Long.MAX_VALUE
        runBlocking {
            withTimeoutOrNull(25_000) {
                LiveRadarFeed.stream("KTLX", Level2.encodingFor(ProductKind.REF)!!) { rad, _ ->
                    chunks++; radials += rad.size
                    rad.maxOfOrNull { it.timeMs }?.let { newestLag = System.currentTimeMillis() - it }
                    println("chunk +${(System.currentTimeMillis() - t0) / 1000}s: ${rad.size} REF radials, elev ${rad.firstOrNull()?.elevAngle}, newest radial ${newestLag / 1000.0}s old")
                }
            }
        }
        println("TOTAL chunks=$chunks radials=$radials")
        assert(chunks > 0)
    }
}
