package com.rc.android.ui

import android.view.KeyEvent
import android.view.InputDevice
import android.view.MotionEvent
import com.rc.android.model.TouchMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HardwareInputLogicTest {
    @Test
    fun externalMouseAndTouchpadSourcesAreRecognizedIndependently() {
        assertTrue(isExternalPointerSource(InputDevice.SOURCE_MOUSE))
        assertTrue(isExternalPointerSource(InputDevice.SOURCE_MOUSE_RELATIVE))
        assertTrue(isExternalPointerSource(InputDevice.SOURCE_TOUCHPAD))
        assertTrue(!isExternalPointerSource(InputDevice.SOURCE_TOUCHSCREEN))
    }

    @Test
    fun mouseButtonsMapToWindowsButtonsAndReleaseInOrder() {
        val tracker = HardwareMouseButtonTracker()
        assertEquals(
            listOf(HardwareMouseButtonChange(0, true)),
            tracker.update(MotionEvent.ACTION_DOWN, MotionEvent.BUTTON_PRIMARY, 0),
        )
        assertEquals(
            listOf(HardwareMouseButtonChange(0, false), HardwareMouseButtonChange(1, true)),
            tracker.update(
                MotionEvent.ACTION_MOVE,
                MotionEvent.BUTTON_SECONDARY,
                0,
            ),
        )
        assertEquals(
            listOf(HardwareMouseButtonChange(1, false)),
            tracker.update(MotionEvent.ACTION_UP, 0, 0),
        )
    }

    @Test
    fun mouseDownAndUpUseButtonStateWhenActionButtonIsEmpty() {
        val tracker = HardwareMouseButtonTracker()
        assertEquals(
            listOf(HardwareMouseButtonChange(0, true)),
            tracker.update(MotionEvent.ACTION_DOWN, MotionEvent.BUTTON_PRIMARY, 0),
        )
        assertEquals(
            listOf(HardwareMouseButtonChange(0, false)),
            tracker.update(MotionEvent.ACTION_UP, 0, 0),
        )
    }

    @Test
    fun mouseDownWithoutButtonMetadataStillClicksPrimary() {
        val tracker = HardwareMouseButtonTracker()
        assertEquals(
            listOf(HardwareMouseButtonChange(0, true)),
            tracker.update(MotionEvent.ACTION_DOWN, 0, 0),
        )
        assertEquals(
            listOf(HardwareMouseButtonChange(0, false)),
            tracker.update(MotionEvent.ACTION_UP, 0, 0),
        )
    }

    @Test
    fun sideButtonsAndMultipleButtonsAreSupported() {
        val tracker = HardwareMouseButtonTracker()
        assertEquals(
            listOf(HardwareMouseButtonChange(3, true)),
            tracker.update(MotionEvent.ACTION_DOWN, MotionEvent.BUTTON_BACK, MotionEvent.BUTTON_BACK),
        )
        assertEquals(
            listOf(
                HardwareMouseButtonChange(3, false),
                HardwareMouseButtonChange(4, true),
            ),
            tracker.update(
                MotionEvent.ACTION_MOVE,
                MotionEvent.BUTTON_FORWARD,
                MotionEvent.BUTTON_FORWARD,
            ),
        )
    }

    @Test
    fun buttonPressAndReleaseActionsSupportTouchpadHardware() {
        val tracker = HardwareMouseButtonTracker()
        assertEquals(
            listOf(HardwareMouseButtonChange(1, true)),
            tracker.update(MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.BUTTON_SECONDARY, MotionEvent.BUTTON_SECONDARY),
        )
        assertEquals(
            listOf(HardwareMouseButtonChange(1, false)),
            tracker.update(MotionEvent.ACTION_BUTTON_RELEASE, 0, MotionEvent.BUTTON_SECONDARY),
        )
    }

    @Test
    fun wheelAndRelativeAxesUseWindowsDeltaUnits() {
        assertEquals(120, hardwareWheelDelta(1f))
        assertEquals(-120, hardwareWheelDelta(-1f))
        assertEquals(60, hardwareWheelDelta(0.5f))
        assertEquals(0, hardwareWheelDelta(0f))
        assertEquals(5, hardwareRelativeDelta(4f))
    }

    @Test
    fun multitouchTouchpadEventsAreRoutedToGestureHandling() {
        assertTrue(!shouldHandleTouchAsHardwareMouse(InputDevice.SOURCE_TOUCHPAD))
        assertTrue(shouldHandleTouchAsHardwareMouse(InputDevice.SOURCE_MOUSE))
        assertTrue(shouldHandleTouchAsHardwareMouse(InputDevice.SOURCE_MOUSE_RELATIVE))
    }

    @Test
    fun hardwareKeyboardMapsRightModifiersNumpadAndNavigation() {
        assertEquals(0x1D, androidKeyToWindowsScan(KeyEvent.KEYCODE_CTRL_LEFT))
        assertEquals(0xE01D, androidKeyToWindowsScan(KeyEvent.KEYCODE_CTRL_RIGHT))
        assertEquals(0xE038, androidKeyToWindowsScan(KeyEvent.KEYCODE_ALT_RIGHT))
        assertEquals(0xE05B, androidKeyToWindowsScan(KeyEvent.KEYCODE_META_LEFT))
        assertEquals(0xE05C, androidKeyToWindowsScan(KeyEvent.KEYCODE_META_RIGHT))
        assertEquals(0xE05B, androidKeyToWindowsScan(KeyEvent.KEYCODE_ALL_APPS))
        assertEquals(0xE047, androidKeyToWindowsScan(KeyEvent.KEYCODE_HOME))
        assertEquals(0x52, androidKeyToWindowsScan(KeyEvent.KEYCODE_NUMPAD_0))
        assertEquals(0xE01C, androidKeyToWindowsScan(KeyEvent.KEYCODE_NUMPAD_ENTER))
        assertEquals(0xE035, androidKeyToWindowsScan(KeyEvent.KEYCODE_NUMPAD_DIVIDE))
        assertEquals(0xE037, androidKeyToWindowsScan(KeyEvent.KEYCODE_SYSRQ))
        assertEquals(0xE05D, androidKeyToWindowsScan(KeyEvent.KEYCODE_MENU))
        assertTrue(androidKeyToWindowsScan(KeyEvent.KEYCODE_UNKNOWN) == 0)
    }

    @Test
    fun windowsKeyIsRecognizedEvenWhenAndroidReportsItAsHome() {
        assertEquals(0xE05B, windowsShellKeyScan(KeyEvent.KEYCODE_WINDOW, 0))
        assertEquals(0xE05B, windowsShellKeyScan(KeyEvent.KEYCODE_ALL_APPS, 0))
        assertEquals(0xE05B, windowsShellKeyScan(KeyEvent.KEYCODE_META_LEFT, 0))
        assertEquals(0xE05C, windowsShellKeyScan(KeyEvent.KEYCODE_META_RIGHT, 0))
        assertEquals(0xE05B, windowsShellKeyScan(KeyEvent.KEYCODE_HOME, 125))
        assertEquals(0xE05C, windowsShellKeyScan(KeyEvent.KEYCODE_HOME, 126))
        assertEquals(0, windowsShellKeyScan(KeyEvent.KEYCODE_HOME, 102))
        // Bluetooth keyboards that report the Windows key as Home without a
        // Linux scan code still map to Meta, while a real Home key (scan 102)
        // stays Home even on an external keyboard.
        assertEquals(0xE05B, windowsShellKeyScan(KeyEvent.KEYCODE_HOME, 0))
        assertEquals(0, windowsShellKeyScan(KeyEvent.KEYCODE_HOME, 102, externalKeyboard = true))
        assertTrue(isWindowsShellKey(KeyEvent.KEYCODE_HOME, 125))
        assertTrue(!isWindowsShellKey(KeyEvent.KEYCODE_HOME, 102))
    }

    @Test
    fun relativePointerAxesArePreferredForEveryExternalMouse() {
        assertTrue(shouldUseRelativePointerAxes(InputDevice.SOURCE_MOUSE, true, true))
        assertTrue(shouldUseRelativePointerAxes(InputDevice.SOURCE_MOUSE_RELATIVE, false, false))
        assertTrue(shouldUseRelativePointerAxes(InputDevice.SOURCE_TOUCHPAD, false, false))
        assertTrue(!shouldUseRelativePointerAxes(InputDevice.SOURCE_MOUSE, false, false))
    }

    @Test
    fun touchscreenModesCycleBetweenDirectAndTrackpad() {
        assertEquals(TouchMode.Trackpad, nextTouchMode(TouchMode.Direct))
        assertEquals(TouchMode.Direct, nextTouchMode(TouchMode.Trackpad))
    }

    @Test
    fun combinedMouseAndKeyboardMustHaveLetterKeysToHideSoftKeyboard() {
        val sources = InputDevice.SOURCE_MOUSE or InputDevice.SOURCE_KEYBOARD
        assertFalse(isPeripheralKeyboard("USB receiver", sources, false, 4, false))
        assertTrue(isPeripheralKeyboard("USB receiver", sources, false, 4, true))
        assertFalse(isPeripheralKeyboard("USB mouse", InputDevice.SOURCE_MOUSE, false, 4, true))
        assertFalse(isPeripheralKeyboard("Virtual keyboard", sources, true, 4, true))
    }

    @Test
    fun externalPeripheralDetectionSkipsBuiltInAndVirtualDevices() {
        assertTrue(
            isPeripheralInputDevice(
                "Bluetooth Keyboard",
                InputDevice.SOURCE_KEYBOARD,
                isVirtual = false,
                deviceId = 3,
            )
        )
        assertTrue(
            isPeripheralInputDevice(
                "USB Mouse",
                InputDevice.SOURCE_MOUSE,
                isVirtual = false,
                deviceId = 4,
            )
        )
        assertTrue(
            isPeripheralInputDevice(
                "Precision Touchpad",
                InputDevice.SOURCE_TOUCHPAD,
                isVirtual = false,
                deviceId = 5,
            )
        )
        assertTrue(
            !isPeripheralInputDevice(
                "gpio-keys",
                InputDevice.SOURCE_KEYBOARD,
                isVirtual = false,
                deviceId = 1,
            )
        )
        assertTrue(
            !isPeripheralInputDevice(
                "touchscreen",
                InputDevice.SOURCE_TOUCHSCREEN,
                isVirtual = false,
                deviceId = 2,
            )
        )
        assertTrue(
            !isPeripheralInputDevice(
                "virtual keyboard",
                InputDevice.SOURCE_KEYBOARD,
                isVirtual = true,
                deviceId = 6,
            )
        )
        assertTrue(
            !isPeripheralInputDevice(
                "tablet buttons",
                InputDevice.SOURCE_KEYBOARD,
                isVirtual = false,
                deviceId = 7,
                hasAlphabeticKeys = false,
            )
        )
    }

    @Test
    fun externalTouchpadMovesRelativelyAndTapsClick() {
        val moves = mutableListOf<Pair<Int, Int>>()
        val buttons = mutableListOf<Pair<Int, Boolean>>()
        val tracker = HardwareTouchpadTracker(
            onMove = { dx, dy -> moves += dx to dy },
            onButton = { button, down -> buttons += button to down },
            onWheel = { _, _ -> },
        )
        tracker.handle(MotionEvent.ACTION_DOWN, 1, 100f, 100f, 0, 0, 1_000L)
        tracker.handle(MotionEvent.ACTION_MOVE, 1, 103f, 102f, 0, 0, 1_010L)
        tracker.handle(MotionEvent.ACTION_MOVE, 1, 105f, 103f, 0, 0, 1_020L)
        assertTrue(moves.isNotEmpty())
        assertTrue(moves.sumOf { it.first } > 0)
        assertTrue(moves.sumOf { it.second } > 0)
        tracker.handle(MotionEvent.ACTION_UP, 1, 105f, 103f, 0, 0, 1_030L)
        assertEquals(listOf(0 to true, 0 to false), buttons)
    }

    @Test
    fun externalTouchpadTwoFingerScrollAndTapRightClick() {
        val wheels = mutableListOf<Pair<Int, Boolean>>()
        val buttons = mutableListOf<Pair<Int, Boolean>>()
        val tracker = HardwareTouchpadTracker(
            onMove = { _, _ -> },
            onButton = { button, down -> buttons += button to down },
            onWheel = { delta, horizontal -> wheels += delta to horizontal },
        )
        tracker.handle(MotionEvent.ACTION_DOWN, 1, 100f, 100f, 0, 0, 2_000L)
        tracker.handle(MotionEvent.ACTION_POINTER_DOWN, 2, 100f, 100f, 0, 0, 2_010L)
        tracker.handle(MotionEvent.ACTION_MOVE, 2, 100f, 140f, 0, 0, 2_020L)
        assertTrue(wheels.any { !it.second && it.first > 0 })
        tracker.handle(MotionEvent.ACTION_POINTER_UP, 2, 100f, 140f, 0, 0, 2_030L)
        tracker.handle(MotionEvent.ACTION_UP, 1, 100f, 140f, 0, 0, 2_040L)
        // A scroll gesture must not turn into a right click on lift.
        assertTrue(buttons.isEmpty())

        tracker.handle(MotionEvent.ACTION_DOWN, 1, 100f, 100f, 0, 0, 2_100L)
        tracker.handle(MotionEvent.ACTION_POINTER_DOWN, 2, 101f, 100f, 0, 0, 2_110L)
        tracker.handle(MotionEvent.ACTION_POINTER_UP, 2, 101f, 100f, 0, 0, 2_120L)
        tracker.handle(MotionEvent.ACTION_UP, 1, 101f, 100f, 0, 0, 2_130L)
        assertEquals(listOf(1 to true, 1 to false), buttons)
    }

    @Test
    fun externalTouchpadFingerLiftDoesNotJumpTheCursor() {
        val moves = mutableListOf<Pair<Int, Int>>()
        val tracker = HardwareTouchpadTracker(
            onMove = { dx, dy -> moves += dx to dy },
            onButton = { _, _ -> },
            onWheel = { _, _ -> },
        )
        tracker.handle(MotionEvent.ACTION_DOWN, 1, 100f, 100f, 0, 0, 1_000L)
        tracker.handle(MotionEvent.ACTION_POINTER_DOWN, 2, 150f, 100f, 0, 0, 1_010L)
        tracker.handle(MotionEvent.ACTION_POINTER_UP, 1, 100f, 100f, 0, 0, 1_020L)
        tracker.handle(MotionEvent.ACTION_MOVE, 1, 105f, 100f, 0, 0, 1_030L)
        assertEquals(listOf(11 to 0), moves)
    }

    @Test
    fun touchpadPhysicalClickButtonsBypassTapDetection() {
        val buttons = mutableListOf<Pair<Int, Boolean>>()
        val tracker = HardwareTouchpadTracker(
            onMove = { _, _ -> },
            onButton = { button, down -> buttons += button to down },
            onWheel = { _, _ -> },
        )
        tracker.handle(MotionEvent.ACTION_DOWN, 1, 50f, 50f, 0, 0, 3_000L)
        tracker.handle(
            MotionEvent.ACTION_BUTTON_PRESS,
            1,
            50f,
            50f,
            MotionEvent.BUTTON_SECONDARY,
            MotionEvent.BUTTON_SECONDARY,
            3_010L,
        )
        tracker.handle(
            MotionEvent.ACTION_BUTTON_RELEASE,
            1,
            50f,
            50f,
            0,
            MotionEvent.BUTTON_SECONDARY,
            3_020L,
        )
        tracker.handle(MotionEvent.ACTION_UP, 1, 50f, 50f, 0, 0, 3_030L)
        assertEquals(listOf(1 to true, 1 to false), buttons)
    }
}
