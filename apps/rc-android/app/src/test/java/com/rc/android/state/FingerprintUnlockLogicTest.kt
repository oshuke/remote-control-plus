package com.rc.android.state

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FingerprintUnlockLogicTest {
    @Test
    fun firstLockPromptIsShownOnlyOnceUntilEnabled() {
        assertFalse(fingerprintPromptAlreadyHandled(enabled = false, prompted = false))
        assertTrue(fingerprintPromptAlreadyHandled(enabled = false, prompted = true))
        assertTrue(fingerprintPromptAlreadyHandled(enabled = true, prompted = false))
    }

    @Test
    fun passwordIsEnteredOnlyAfterSuccessfulBiometricAndSavedCredential() {
        assertTrue(shouldEnterRemotePassword(biometricOk = true, hasPassword = true, locked = true))
        assertFalse(shouldEnterRemotePassword(biometricOk = false, hasPassword = true, locked = true))
        assertFalse(shouldEnterRemotePassword(biometricOk = true, hasPassword = false, locked = true))
        assertFalse(shouldEnterRemotePassword(biometricOk = true, hasPassword = true, locked = false))
    }
}
