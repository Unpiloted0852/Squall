package dev.squall

import dev.squall.data.ProductKind
import dev.squall.data.Products
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SplitViewTest {
    @Test fun keepsTheChosenProductWhenThereIsOne() {
        assertEquals(Products.CC, SplitView.productFor(Products.CC, Products.REF) { true })
    }

    @Test fun neverShowsTheSameProductOnBothSides() {
        assertEquals(Products.VEL, SplitView.productFor(Products.REF, Products.REF) { true })
        assertEquals(Products.REF, SplitView.productFor(Products.VEL, Products.VEL) { true })
    }

    @Test fun fallsBackToWhatTheRadarPublishes() {
        val tdwr = { p: dev.squall.data.Product -> Products.tdwrSupports(p) }
        // A TDWR showing velocity on the left: dual-pol isn't there, so reflectivity goes right.
        assertEquals(Products.REF, SplitView.productFor(Products.CC, Products.VEL, tdwr))
        assertEquals(Products.VEL, SplitView.productFor(Products.KDP, Products.REF, tdwr))
    }

    @Test fun nothingWhenTheRadarHasOneProduct() {
        assertNull(SplitView.productFor(Products.VEL, Products.REF) { it.kind == ProductKind.REF })
    }

    @Test fun pairsFramesByNearestTime() {
        val t = listOf(1_000L, 5_000L, 9_000L)
        assertEquals(-1, SplitView.matchIndex(emptyList(), 4_000))
        assertEquals(0, SplitView.matchIndex(t, 0))
        assertEquals(1, SplitView.matchIndex(t, 5_200))
        assertEquals(1, SplitView.matchIndex(t, 6_900))
        assertEquals(2, SplitView.matchIndex(t, 20_000))
        // Halfway between two scans: the earlier one.
        assertEquals(0, SplitView.matchIndex(t, 3_000))
    }

    @Test fun dividerStaysOnScreen() {
        assertEquals(SplitView.MIN, SplitView.clamp(-0.4f))
        assertEquals(SplitView.MAX, SplitView.clamp(1.3f))
        assertEquals(0.3f, SplitView.clamp(0.3f))
        assertEquals(0.5f, SplitView.clamp(Float.NaN))
    }
}
