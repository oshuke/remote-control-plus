package com.rc.android.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ContentScaleLogicTest {
    @Test
    fun contentScaleNeverEnlargesThePicture() {
        assertEquals(4_000u, hostedContentSize(4_000u, 100))
        assertEquals(3_200u, hostedContentSize(4_000u, 125))
        assertEquals(2_000u, hostedContentSize(4_000u, 200))
    }

    @Test
    fun contentScaleAlwaysLeavesRoomForTheLargerPicture() {
        assertEquals(4_000u, contentScaleCap(4_000u, 100))
        assertEquals(3_200u, contentScaleCap(4_000u, 125))
        assertEquals(2_000u, contentScaleCap(4_000u, 200))
    }
}
