package com.rc.android.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class FullscreenCapsulePositionTest {

    @Test
    fun defaultIsTopCenter() {
        assertEquals(0.5f, FullscreenCapsulePosition.TOP_CENTER.horizontal, 0.0001f)
        assertEquals(0f, FullscreenCapsulePosition.TOP_CENTER.vertical, 0.0001f)
        val parsed = FullscreenCapsulePosition.fromJson(null)
        assertEquals(FullscreenCapsulePosition.TOP_CENTER, parsed)
        assertEquals(FullscreenCapsulePosition.TOP_CENTER, FullscreenCapsulePosition.fromJson(""))
        assertEquals(FullscreenCapsulePosition.TOP_CENTER, FullscreenCapsulePosition.fromJson("garbage"))
    }

    @Test
    fun jsonRoundTripPreservesPositionAndClamps() {
        val moved = FullscreenCapsulePosition(horizontal = 0.23f, vertical = 0.87f)
        val parsed = FullscreenCapsulePosition.fromJson(moved.toJson())
        assertEquals(0.23f, parsed.horizontal, 0.0001f)
        assertEquals(0.87f, parsed.vertical, 0.0001f)

        // Out-of-range and malformed entries clamp or fall back per field.
        val clamped = FullscreenCapsulePosition.fromJson("h=-2.0;v=5.0;junk=1;h=abc")
        assertEquals(0f, clamped.horizontal, 0.0001f)
        assertEquals(1f, clamped.vertical, 0.0001f)

        val partial = FullscreenCapsulePosition.fromJson("v=0.4")
        assertEquals(FullscreenCapsulePosition.TOP_CENTER.horizontal, partial.horizontal, 0.0001f)
        assertEquals(0.4f, partial.vertical, 0.0001f)
    }

    @Test
    fun toJsonClampsBeforeWriting() {
        val wild = FullscreenCapsulePosition(horizontal = 1.7f, vertical = -0.3f)
        val parsed = FullscreenCapsulePosition.fromJson(wild.toJson())
        assertEquals(1f, parsed.horizontal, 0.0001f)
        assertEquals(0f, parsed.vertical, 0.0001f)
    }
}
