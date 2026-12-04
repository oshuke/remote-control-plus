package com.rc.android.state

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.util.Log
import android.view.KeyEvent
import com.rc.android.ui.windowsShellKeyScan

object RemoteKeyFilterBridge {
    @Volatile
    var handler: ((KeyEvent) -> Boolean)? = null

    @Volatile
    var fullscreenActive: Boolean = false
}

class RemoteKeyFilterService : AccessibilityService() {
    override fun onServiceConnected() {
        serviceInfo = serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        }
        Log.i("RcInput", "system key filter service connected")
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (!RemoteKeyFilterBridge.fullscreenActive) return false
        val scan = windowsShellKeyScan(event.keyCode, event.scanCode, externalKeyboard = true)
        if (scan == 0) return false
        val forwarded = RemoteKeyFilterBridge.handler?.invoke(event) == true
        Log.i(
            "RcInput",
            "system key filter consumed keyCode=${event.keyCode} scan=${event.scanCode} " +
                "mapped=$scan forwarded=$forwarded action=${event.action}",
        )
        // Consume every edge, including repeats and ACTION_UP, so Android's
        // launcher cannot also interpret the same Win/Home key as its dock key.
        return true
    }

    override fun onAccessibilityEvent(event: android.view.accessibility.AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit
}
