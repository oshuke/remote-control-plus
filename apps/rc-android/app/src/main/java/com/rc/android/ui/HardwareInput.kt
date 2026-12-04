package com.rc.android.ui

import android.view.KeyEvent
import android.view.InputDevice
import android.view.MotionEvent
import com.rc.android.model.TouchMode
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** One mouse-button state change from an Android external pointer device. */
internal data class HardwareMouseButtonChange(
    val button: Int,
    val down: Boolean,
)

private val HARDWARE_MOUSE_BUTTONS = intArrayOf(
    MotionEvent.BUTTON_PRIMARY,
    MotionEvent.BUTTON_SECONDARY,
    MotionEvent.BUTTON_TERTIARY,
    MotionEvent.BUTTON_BACK,
    MotionEvent.BUTTON_FORWARD,
)

private const val HARDWARE_MOUSE_BUTTON_MASK =
    MotionEvent.BUTTON_PRIMARY or
        MotionEvent.BUTTON_SECONDARY or
        MotionEvent.BUTTON_TERTIARY or
        MotionEvent.BUTTON_BACK or
        MotionEvent.BUTTON_FORWARD

internal fun isHardwareMouseSource(source: Int): Boolean =
    (source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
        (source and InputDevice.SOURCE_MOUSE_RELATIVE) == InputDevice.SOURCE_MOUSE_RELATIVE

internal fun isExternalPointerSource(source: Int): Boolean =
    isHardwareMouseSource(source) ||
        (source and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD

/**
 * External mice and touchpads commonly report `AXIS_RELATIVE_X/Y` in addition
 * to a system cursor position. The relative axes are the physical movement;
 * using the absolute position makes Android's own pointer acceleration and
 * edge handling leak into the remote desktop, which shows up as jumps.
 */
internal fun shouldUseRelativePointerAxes(
    source: Int,
    hasRelativeX: Boolean,
    hasRelativeY: Boolean,
): Boolean =
    (source and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD ||
        (source and InputDevice.SOURCE_MOUSE_RELATIVE) == InputDevice.SOURCE_MOUSE_RELATIVE ||
        hasRelativeX ||
        hasRelativeY

internal fun shouldHandleTouchAsHardwareMouse(source: Int): Boolean =
    isHardwareMouseSource(source)

private val NON_PERIPHERAL_DEVICE_HINTS = listOf(
    "gpio",
    "virtual",
    "headset",
    "耳机",
    "power button",
    "volume",
)

/**
 * Heuristic for "the tablet has a real external keyboard/mouse/touchpad".
 *
 * Android does not expose a reliable "built-in vs external" flag, so this
 * filters virtual devices and the usual built-in key/button controllers.
 * A magnetic or Bluetooth keyboard, a USB/BT mouse and a precision touchpad
 * all show up as non-virtual devices with KEYBOARD, MOUSE or TOUCHPAD sources.
 */
internal fun isPeripheralInputDevice(
    name: String?,
    sources: Int,
    isVirtual: Boolean,
    deviceId: Int,
    hasAlphabeticKeys: Boolean = true,
): Boolean {
    if (isVirtual || deviceId < 0) return false
    val pointer = isHardwareMouseSource(sources) ||
        (sources and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD
    val keyboard = (sources and InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD
    if (!pointer && !keyboard) return false
    // Keyboard-only devices must expose a real letter key layout; a tablet's
    // built-in power/volume/hall button controller also reports SOURCE_KEYBOARD.
    if (!pointer && keyboard && !hasAlphabeticKeys) return false
    // A pure touch panel is the built-in screen, never a peripheral.
    if (!pointer && (sources and InputDevice.SOURCE_TOUCHSCREEN) == InputDevice.SOURCE_TOUCHSCREEN) {
        return false
    }
    val normalized = name?.lowercase() ?: ""
    return NON_PERIPHERAL_DEVICE_HINTS.none { normalized.contains(it) }
}

/** Touch controls cycle between Direct and Trackpad; Peripheral is automatic. */
internal fun nextTouchMode(mode: TouchMode): TouchMode = when (mode) {
    TouchMode.Direct -> TouchMode.Trackpad
    TouchMode.Trackpad -> TouchMode.Direct
    // Peripheral is an automatic capability, not a user-selectable mode. When
    // it is active, the capsule shows Direct; the next tap therefore moves to
    // Trackpad just like it would from Direct.
    TouchMode.Peripheral -> TouchMode.Trackpad
}

/**
 * Touch-screen gestures keep the familiar Direct-touch behavior in Peripheral
 * mode; the external mouse/keyboard is what makes the mode different.
 */
internal fun touchGestureMode(mode: TouchMode): TouchMode =
    if (mode == TouchMode.Peripheral) TouchMode.Direct else mode

/** Touchscreen scrolling remains available when external mouse/keyboard input is attached. */
internal fun virtualWheelVisible(mode: TouchMode): Boolean = true

/**
 * In Peripheral mode Android must stop drawing its own mouse arrow: the remote
 * Windows cursor (host cursor shape/position) is the only pointer the user
 * should see, exactly like sitting at the PC.
 */
internal fun systemPointerVisible(mode: TouchMode): Boolean = mode != TouchMode.Peripheral

private const val LINUX_SCAN_META_LEFT = 125
private const val LINUX_SCAN_META_RIGHT = 126

/**
 * Windows set-1 scan code for a key that Android may otherwise treat as its
 * own navigation shortcut. Some Bluetooth stacks report the Windows key as
 * `KEYCODE_HOME`; the Linux evdev scan code still identifies the real Meta key.
 */
internal fun windowsShellKeyScan(
    keyCode: Int,
    scanCode: Int = 0,
    externalKeyboard: Boolean = false,
): Int = when {
    keyCode == KeyEvent.KEYCODE_WINDOW ||
        keyCode == KeyEvent.KEYCODE_ALL_APPS ||
        keyCode == KeyEvent.KEYCODE_META_LEFT ||
        (keyCode == KeyEvent.KEYCODE_HOME && scanCode == LINUX_SCAN_META_LEFT) -> 0xE05B
    keyCode == KeyEvent.KEYCODE_META_RIGHT ||
        (keyCode == KeyEvent.KEYCODE_HOME && scanCode == LINUX_SCAN_META_RIGHT) -> 0xE05C
    // Several Bluetooth and magnetic keyboards report the Windows key as
    // KEYCODE_HOME with no Linux scan code at all. A real Home key normally
    // carries KEY_HOME (102). A scan-code-less HOME that reaches the remote
    // fullscreen Activity is therefore the Windows key, even when the OEM
    // omitted the keyboard device metadata.
    keyCode == KeyEvent.KEYCODE_HOME && scanCode == 0 -> 0xE05B
    else -> 0
}

internal fun isWindowsShellKey(
    keyCode: Int,
    scanCode: Int = 0,
    externalKeyboard: Boolean = false,
): Boolean =
    windowsShellKeyScan(keyCode, scanCode, externalKeyboard) != 0

internal fun shouldFollowHostCursor(mode: TouchMode): Boolean =
    mode == TouchMode.Peripheral

/**
 * Converts a precision-touchpad's multi-touch stream into laptop-style input:
 * one finger moves the cursor relative to the previous frame, a tap clicks,
 * a two-finger drag scrolls vertically/horizontally and a two-finger tap is a
 * right click. Physical click buttons are forwarded as real button edges.
 *
 * Android delivers these events as `SOURCE_TOUCHPAD` touch events rather than
 * mouse hover events, so without this tracker they would be treated as finger
 * touches on the video and jump the remote cursor around.
 */
internal class HardwareTouchpadTracker(
    private val onMove: (Int, Int) -> Unit,
    private val onButton: (Int, Boolean) -> Unit,
    private val onWheel: (Int, Boolean) -> Unit,
) {
    private companion object {
        const val TAP_SLOP_PX = 12f
        const val MOVE_GAIN = 2.2f
        const val SCROLL_STEP_PX = 28f
        const val WHEEL_DELTA = 120
    }

    private var active = false
    private var downMs = 0L
    private var lastX = 0f
    private var lastY = 0f
    private var travel = 0f
    private var maxPointers = 0
    private var buttonHandled = false
    private var fracX = 0f
    private var fracY = 0f
    private var wheelAccX = 0f
    private var wheelAccY = 0f

    fun reset() {
        active = false
        travel = 0f
        maxPointers = 0
        buttonHandled = false
        fracX = 0f
        fracY = 0f
        wheelAccX = 0f
        wheelAccY = 0f
    }

    @Suppress("UNUSED_PARAMETER")
    fun handle(
        action: Int,
        pointerCount: Int,
        x: Float,
        y: Float,
        buttonState: Int,
        actionButton: Int,
        nowMs: Long,
    ) {
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                active = true
                downMs = nowMs
                lastX = x
                lastY = y
                travel = 0f
                maxPointers = 1
                buttonHandled = false
                fracX = 0f
                fracY = 0f
                wheelAccX = 0f
                wheelAccY = 0f
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                maxPointers = maxOf(maxPointers, pointerCount)
                lastX = x
                lastY = y
                wheelAccX = 0f
                wheelAccY = 0f
            }
            MotionEvent.ACTION_MOVE -> {
                if (!active) return
                val dx = x - lastX
                val dy = y - lastY
                lastX = x
                lastY = y
                travel += hypot(dx, dy)
                if (pointerCount >= 2) {
                    wheelAccX += dx
                    wheelAccY += dy
                    while (abs(wheelAccY) >= SCROLL_STEP_PX) {
                        val step = if (wheelAccY > 0) WHEEL_DELTA else -WHEEL_DELTA
                        onWheel(step, false)
                        wheelAccY -= if (wheelAccY > 0) SCROLL_STEP_PX else -SCROLL_STEP_PX
                    }
                    while (abs(wheelAccX) >= SCROLL_STEP_PX) {
                        val step = if (wheelAccX > 0) WHEEL_DELTA else -WHEEL_DELTA
                        onWheel(step, true)
                        wheelAccX -= if (wheelAccX > 0) SCROLL_STEP_PX else -SCROLL_STEP_PX
                    }
                } else {
                    fracX += dx * MOVE_GAIN
                    fracY += dy * MOVE_GAIN
                    val ix = fracX.roundToInt()
                    val iy = fracY.roundToInt()
                    if (ix != 0 || iy != 0) {
                        fracX -= ix
                        fracY -= iy
                        onMove(ix, iy)
                    }
                }
            }
            MotionEvent.ACTION_BUTTON_PRESS -> {
                val index = hardwareButtonIndex(actionButton)
                if (index >= 0) {
                    onButton(index, true)
                    buttonHandled = true
                }
            }
            MotionEvent.ACTION_BUTTON_RELEASE -> {
                val index = hardwareButtonIndex(actionButton)
                if (index >= 0) {
                    onButton(index, false)
                    buttonHandled = true
                }
            }
            MotionEvent.ACTION_UP -> {
                if (active && !buttonHandled && travel <= TAP_SLOP_PX && nowMs - downMs <= 320L) {
                    if (maxPointers >= 2) {
                        onButton(1, true)
                        onButton(1, false)
                    } else {
                        onButton(0, true)
                        onButton(0, false)
                    }
                }
                reset()
            }
            MotionEvent.ACTION_CANCEL -> reset()
        }
    }
}

private fun hardwareButtonIndex(button: Int): Int = when (button) {
    MotionEvent.BUTTON_PRIMARY -> 0
    MotionEvent.BUTTON_SECONDARY -> 1
    MotionEvent.BUTTON_TERTIARY -> 2
    MotionEvent.BUTTON_BACK -> 3
    MotionEvent.BUTTON_FORWARD -> 4
    else -> -1
}

/**
 * Turns Android's bitmask based mouse-button state into press/release edges.
 *
 * `ACTION_DOWN` / `ACTION_UP` are the reliable button edge events on Android.
 * Movement events are also diffed so a driver that only updates `buttonState`
 * (and skips a separate down/up event) still releases a held button.
 */
internal class HardwareMouseButtonTracker {
    private var pressedMask = 0

    fun update(action: Int, buttonState: Int, actionButton: Int): List<HardwareMouseButtonChange> {
        val stateMask = buttonState and HARDWARE_MOUSE_BUTTON_MASK
        val actionMask = actionButton and HARDWARE_MOUSE_BUTTON_MASK
        val next = when (action) {
            MotionEvent.ACTION_DOWN -> {
                when {
                    stateMask != 0 -> stateMask
                    actionMask != 0 -> pressedMask or actionMask
                    // A SOURCE_MOUSE ACTION_DOWN without any button metadata
                    // is still the primary button on every Android input stack.
                    else -> pressedMask or MotionEvent.BUTTON_PRIMARY
                }
            }
            MotionEvent.ACTION_BUTTON_PRESS -> {
                pressedMask or if (actionMask != 0) actionMask else stateMask
            }
            MotionEvent.ACTION_UP -> {
                when {
                    stateMask != 0 -> stateMask
                    actionMask != 0 -> pressedMask and actionMask.inv()
                    else -> 0
                }
            }
            MotionEvent.ACTION_BUTTON_RELEASE -> {
                if (stateMask != 0) stateMask else pressedMask and actionMask.inv()
            }
            MotionEvent.ACTION_MOVE,
            MotionEvent.ACTION_HOVER_MOVE,
            MotionEvent.ACTION_HOVER_ENTER,
            MotionEvent.ACTION_HOVER_EXIT,
            -> stateMask
            else -> return emptyList()
        }
        val changed = pressedMask xor next
        pressedMask = next and HARDWARE_MOUSE_BUTTON_MASK
        if (changed == 0) return emptyList()
        return HARDWARE_MOUSE_BUTTONS.asList().mapIndexedNotNull { index, bit ->
            if (changed and bit == 0) null else HardwareMouseButtonChange(index, next and bit != 0)
        }
    }

    fun reset() {
        pressedMask = 0
    }
}

/** Android wheel axis value to Windows WHEEL_DELTA units. */
internal fun hardwareWheelDelta(axisValue: Float): Int =
    (axisValue * 120f).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())

/** Relative mouse-axis pixels, slightly amplified for high-DPI Android touchpads. */
internal fun hardwareRelativeDelta(axisValue: Float, gain: Float = 1.25f): Int =
    (axisValue * gain).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())

/** Windows set-1 scan code for an Android hardware key, or 0 when unsupported. */
internal fun androidKeyToWindowsScan(keyCode: Int): Int = when (keyCode) {
    KeyEvent.KEYCODE_ESCAPE -> 0x01
    KeyEvent.KEYCODE_1 -> 0x02
    KeyEvent.KEYCODE_2 -> 0x03
    KeyEvent.KEYCODE_3 -> 0x04
    KeyEvent.KEYCODE_4 -> 0x05
    KeyEvent.KEYCODE_5 -> 0x06
    KeyEvent.KEYCODE_6 -> 0x07
    KeyEvent.KEYCODE_7 -> 0x08
    KeyEvent.KEYCODE_8 -> 0x09
    KeyEvent.KEYCODE_9 -> 0x0A
    KeyEvent.KEYCODE_0 -> 0x0B
    KeyEvent.KEYCODE_MINUS -> 0x0C
    KeyEvent.KEYCODE_EQUALS -> 0x0D
    KeyEvent.KEYCODE_DEL -> 0x0E
    KeyEvent.KEYCODE_TAB -> 0x0F
    KeyEvent.KEYCODE_Q -> 0x10
    KeyEvent.KEYCODE_W -> 0x11
    KeyEvent.KEYCODE_E -> 0x12
    KeyEvent.KEYCODE_R -> 0x13
    KeyEvent.KEYCODE_T -> 0x14
    KeyEvent.KEYCODE_Y -> 0x15
    KeyEvent.KEYCODE_U -> 0x16
    KeyEvent.KEYCODE_I -> 0x17
    KeyEvent.KEYCODE_O -> 0x18
    KeyEvent.KEYCODE_P -> 0x19
    KeyEvent.KEYCODE_LEFT_BRACKET -> 0x1A
    KeyEvent.KEYCODE_RIGHT_BRACKET -> 0x1B
    KeyEvent.KEYCODE_ENTER -> 0x1C
    KeyEvent.KEYCODE_CTRL_LEFT -> 0x1D
    KeyEvent.KEYCODE_A -> 0x1E
    KeyEvent.KEYCODE_S -> 0x1F
    KeyEvent.KEYCODE_D -> 0x20
    KeyEvent.KEYCODE_F -> 0x21
    KeyEvent.KEYCODE_G -> 0x22
    KeyEvent.KEYCODE_H -> 0x23
    KeyEvent.KEYCODE_J -> 0x24
    KeyEvent.KEYCODE_K -> 0x25
    KeyEvent.KEYCODE_L -> 0x26
    KeyEvent.KEYCODE_SEMICOLON -> 0x27
    KeyEvent.KEYCODE_APOSTROPHE -> 0x28
    KeyEvent.KEYCODE_GRAVE -> 0x29
    KeyEvent.KEYCODE_SHIFT_LEFT -> 0x2A
    KeyEvent.KEYCODE_BACKSLASH -> 0x2B
    KeyEvent.KEYCODE_Z -> 0x2C
    KeyEvent.KEYCODE_X -> 0x2D
    KeyEvent.KEYCODE_C -> 0x2E
    KeyEvent.KEYCODE_V -> 0x2F
    KeyEvent.KEYCODE_B -> 0x30
    KeyEvent.KEYCODE_N -> 0x31
    KeyEvent.KEYCODE_M -> 0x32
    KeyEvent.KEYCODE_COMMA -> 0x33
    KeyEvent.KEYCODE_PERIOD -> 0x34
    KeyEvent.KEYCODE_SLASH -> 0x35
    KeyEvent.KEYCODE_SHIFT_RIGHT -> 0x36
    KeyEvent.KEYCODE_NUMPAD_MULTIPLY -> 0x37
    KeyEvent.KEYCODE_ALT_LEFT -> 0x38
    KeyEvent.KEYCODE_SPACE -> 0x39
    KeyEvent.KEYCODE_CAPS_LOCK -> 0x3A
    KeyEvent.KEYCODE_F1 -> 0x3B
    KeyEvent.KEYCODE_F2 -> 0x3C
    KeyEvent.KEYCODE_F3 -> 0x3D
    KeyEvent.KEYCODE_F4 -> 0x3E
    KeyEvent.KEYCODE_F5 -> 0x3F
    KeyEvent.KEYCODE_F6 -> 0x40
    KeyEvent.KEYCODE_F7 -> 0x41
    KeyEvent.KEYCODE_F8 -> 0x42
    KeyEvent.KEYCODE_F9 -> 0x43
    KeyEvent.KEYCODE_F10 -> 0x44
    KeyEvent.KEYCODE_NUM_LOCK -> 0x45
    KeyEvent.KEYCODE_SCROLL_LOCK -> 0x46
    KeyEvent.KEYCODE_NUMPAD_7 -> 0x47
    KeyEvent.KEYCODE_NUMPAD_8 -> 0x48
    KeyEvent.KEYCODE_NUMPAD_9 -> 0x49
    KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> 0x4A
    KeyEvent.KEYCODE_NUMPAD_4 -> 0x4B
    KeyEvent.KEYCODE_NUMPAD_5 -> 0x4C
    KeyEvent.KEYCODE_NUMPAD_6 -> 0x4D
    KeyEvent.KEYCODE_NUMPAD_ADD -> 0x4E
    KeyEvent.KEYCODE_NUMPAD_1 -> 0x4F
    KeyEvent.KEYCODE_NUMPAD_2 -> 0x50
    KeyEvent.KEYCODE_NUMPAD_3 -> 0x51
    KeyEvent.KEYCODE_NUMPAD_0 -> 0x52
    KeyEvent.KEYCODE_NUMPAD_DOT -> 0x53
    KeyEvent.KEYCODE_F11 -> 0x57
    KeyEvent.KEYCODE_F12 -> 0x58
    KeyEvent.KEYCODE_NUMPAD_ENTER -> 0xE01C
    KeyEvent.KEYCODE_CTRL_RIGHT -> 0xE01D
    KeyEvent.KEYCODE_NUMPAD_DIVIDE -> 0xE035
    KeyEvent.KEYCODE_SYSRQ -> 0xE037
    KeyEvent.KEYCODE_ALT_RIGHT -> 0xE038
    KeyEvent.KEYCODE_MOVE_HOME -> 0xE047
    KeyEvent.KEYCODE_DPAD_UP -> 0xE048
    KeyEvent.KEYCODE_PAGE_UP -> 0xE049
    KeyEvent.KEYCODE_DPAD_LEFT -> 0xE04B
    KeyEvent.KEYCODE_DPAD_RIGHT -> 0xE04D
    KeyEvent.KEYCODE_MOVE_END -> 0xE04F
    KeyEvent.KEYCODE_DPAD_DOWN -> 0xE050
    KeyEvent.KEYCODE_PAGE_DOWN -> 0xE051
    KeyEvent.KEYCODE_INSERT -> 0xE052
    KeyEvent.KEYCODE_FORWARD_DEL -> 0xE053
    KeyEvent.KEYCODE_META_LEFT -> 0xE05B
    KeyEvent.KEYCODE_META_RIGHT -> 0xE05C
    KeyEvent.KEYCODE_HOME -> 0xE047
    KeyEvent.KEYCODE_WINDOW -> 0xE05B
    KeyEvent.KEYCODE_ALL_APPS -> 0xE05B
    KeyEvent.KEYCODE_MENU -> 0xE05D
    else -> 0
}
