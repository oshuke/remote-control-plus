package com.rc.android.model

import org.junit.Assert.assertEquals
import org.junit.Test

class OrientationPolicyTest {
    @Test
    fun deviceListFollowsHardwareOrientation() {
        assertEquals(
            ScreenOrientationPolicy.FollowDevice,
            orientationPolicyForLayer(AppLayer.Devices),
        )
    }

    @Test
    fun remoteLayersAreLandscape() {
        assertEquals(
            ScreenOrientationPolicy.Landscape,
            orientationPolicyForLayer(AppLayer.Hub),
        )
        assertEquals(
            ScreenOrientationPolicy.Landscape,
            orientationPolicyForLayer(AppLayer.Fullscreen),
        )
    }
}
