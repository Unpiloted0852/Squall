package dev.squall

import dev.squall.data.Product
import dev.squall.data.Products

/** Rules for split view: two products side by side, divided by a line the user drags. */
object SplitView {
    /** The divider stays far enough from the edges that both sides remain visible and its handle reachable. */
    const val MIN = 0.08f
    const val MAX = 0.92f

    fun clamp(f: Float): Float = if (f.isNaN()) 0.5f else f.coerceIn(MIN, MAX)

    /**
     * The product for the right-hand side: [choice] when the radar publishes it and it differs from
     * [main]; otherwise velocity, then reflectivity, then the first other product it publishes.
     * Null when the radar has nothing besides [main] (Canada's reflectivity-only feed).
     */
    fun productFor(choice: Product, main: Product, supported: (Product) -> Boolean): Product? {
        if (choice != main && supported(choice)) return choice
        return (listOf(Products.VEL, Products.REF) + Products.all).firstOrNull { it != main && supported(it) }
    }

    /**
     * Index in [times] (ascending) of the frame to pair with a frame at [target]: the nearest in time,
     * the earlier one on a tie. -1 when [times] is empty.
     */
    fun matchIndex(times: List<Long>, target: Long): Int {
        if (times.isEmpty()) return -1
        var best = 0
        var bestD = Long.MAX_VALUE
        for ((i, t) in times.withIndex()) {
            val d = kotlin.math.abs(t - target)
            if (d < bestD) { best = i; bestD = d }
        }
        return best
    }
}
