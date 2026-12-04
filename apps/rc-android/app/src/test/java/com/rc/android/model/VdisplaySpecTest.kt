package com.rc.android.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VdisplaySpecTest {
    @Test fun sizesTheHostRejectsAreRejectedHere() {
        assertFalse(vdisplaySpecValid(680, 1080, 60))
        assertFalse(vdisplaySpecValid(720, 1080, 60))
        assertFalse(vdisplaySpecValid(1280, 600, 60))
        assertFalse(vdisplaySpecValid(4096, 2160, 60))
        assertFalse(vdisplaySpecValid(1920, 1080, 59))
    }

    @Test fun eitherOrientationWorks() {
        assertTrue(vdisplaySpecValid(1080, 1280, 60))
        assertTrue(vdisplaySpecValid(1280, 720, 60))
        assertTrue(vdisplaySpecValid(720, 1280, 60))
        assertTrue(vdisplaySpecValid(1080, 2400, 120))
        assertTrue(vdisplaySpecValid(3840, 2160, 240))
    }

    @Test fun normalizedSpecsPreserveTheCurrentDeviceOrientation() {
        assertEquals(PhoneDisplaySpec(1080, 2400, 120), normalizePhoneDisplaySpec(1080, 2400, 120))
        assertEquals(PhoneDisplaySpec(2400, 1080, 120), normalizePhoneDisplaySpec(2400, 1080, 120))
        assertEquals(PhoneDisplaySpec(1600, 2560, 60), normalizePhoneDisplaySpec(1600, 2560, 60))
    }

    @Test fun remoteVirtualDisplayAlwaysUsesLandscapeAspect() {
        assertEquals(PhoneDisplaySpec(2400, 1080, 120), normalizeLandscapeDisplaySpec(1080, 2400, 120))
        assertEquals(PhoneDisplaySpec(2400, 1080, 120), normalizeLandscapeDisplaySpec(2400, 1080, 120))
        assertEquals(PhoneDisplaySpec(2560, 1600, 60), normalizeLandscapeDisplaySpec(1600, 2560, 60))
    }

    @Test fun normalizedSpecsScaleOutOfRangeDevicesWithOneAspectRatioFactor() {
        val small = normalizePhoneDisplaySpec(600, 1024, 60)
        assertEquals(600f / 1024f, small.width.toFloat() / small.height, 0.002f)
        assertTrue(vdisplaySpecValid(small.width, small.height, small.hz))

        val ultraWide = normalizePhoneDisplaySpec(5120, 1440, 60)
        assertEquals(3840, ultraWide.width)
        assertEquals(1080, ultraWide.height)
        assertTrue(vdisplaySpecValid(ultraWide.width, ultraWide.height, ultraWide.hz))
    }
}
