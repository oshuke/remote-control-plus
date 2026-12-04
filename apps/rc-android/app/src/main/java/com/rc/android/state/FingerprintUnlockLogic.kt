package com.rc.android.state

internal fun fingerprintPromptAlreadyHandled(enabled: Boolean, prompted: Boolean): Boolean =
    enabled || prompted

internal fun shouldEnterRemotePassword(
    biometricOk: Boolean,
    hasPassword: Boolean,
    locked: Boolean,
): Boolean = biometricOk && hasPassword && locked
