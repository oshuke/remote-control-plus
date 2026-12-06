package com.rc.android.ui

import android.view.MotionEvent
import androidx.compose.ui.geometry.Offset
import com.rc.android.model.HostCursor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MouseMotionTest {
    @Test
    fun previousHostPositionCannotActivateTextCursorAtNewClick() {
        val target = MouseTextTarget(Offset(100f, 150f), Offset(0.25f, 0.5f), 2_000L)
        assertFalse(target.matches(HostCursor(visible = true, normX = 0.8f, normY = 0.5f)))
        assertFalse(target.matches(HostCursor(visible = false, normX = 0.25f, normY = 0.5f)))
        assertTrue(target.matches(HostCursor(visible = true, normX = 0.249f, normY = 0.501f)))
    }

    private val events = mutableListOf<String>()
    private val mouse = MouseMotion(
        onMove = { x, y -> events += "move $x $y" },
        onButton = { button, down -> events += "button $button $down" },
        onWheel = { delta, horizontal -> events += "wheel $delta $horizontal" },
    )

    @Test
    fun idleHoverSendsPositionWithoutGeneratingButtonOrWheelEvents() {
        mouse.handle(MotionEvent.ACTION_HOVER_MOVE, 0, 0) { 0.4f to 0.6f }
        assertEquals(listOf("move 0.4 0.6"), events)
    }

    @Test
    fun idleHoverMovesPointerBeforeClickAndClickStillTriggers() {
        mouse.handle(MotionEvent.ACTION_HOVER_MOVE, 0, 0) { 0.4f to 0.6f }
        mouse.handle(MotionEvent.ACTION_DOWN, MotionEvent.BUTTON_PRIMARY, 0) { 0.4f to 0.6f }
        mouse.handle(MotionEvent.ACTION_UP, 0, 0) { 0.4f to 0.6f }
        assertEquals(listOf("move 0.4 0.6", "move 0.4 0.6", "button 0 true", "move 0.4 0.6", "button 0 false"), events)
    }

    @Test
    fun dragMapsBeforePressMotionAndRelease() {
        mouse.handle(MotionEvent.ACTION_DOWN, MotionEvent.BUTTON_PRIMARY, 0) { clamp ->
            assertEquals(false, clamp)
            0.2f to 0.3f
        }
        mouse.handle(MotionEvent.ACTION_MOVE, MotionEvent.BUTTON_PRIMARY, 0) { clamp ->
            assertEquals(true, clamp)
            1f to 0.4f
        }
        mouse.handle(MotionEvent.ACTION_UP, 0, 0) { 1f to 0.5f }
        assertEquals(listOf("move 0.2 0.3", "button 0 true", "move 1.0 0.4", "move 1.0 0.5", "button 0 false"), events)
    }

    @Test
    fun wheelMapsBeforeSendingScrollAndIgnoresLetterbox() {
        mouse.handle(MotionEvent.ACTION_SCROLL, 0, 0, vertical = 120) { null }
        mouse.handle(MotionEvent.ACTION_SCROLL, 0, 0, vertical = 120, horizontal = -120) { 0.4f to 0.5f }
        assertEquals(listOf("move 0.4 0.5", "wheel 120 false", "wheel -120 true"), events)
    }

    @Test
    fun ignoredPressNeverBecomesARemoteDragAndReleaseDoesNotRequireLayout() {
        mouse.handle(MotionEvent.ACTION_DOWN, MotionEvent.BUTTON_PRIMARY, 0) { null }
        mouse.handle(MotionEvent.ACTION_MOVE, MotionEvent.BUTTON_PRIMARY, 0) { error("ignored drag mapped") }
        mouse.handle(MotionEvent.ACTION_UP, 0, 0) { error("ignored release mapped") }
        assertEquals(emptyList<String>(), events)
        mouse.handle(MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.BUTTON_SECONDARY, MotionEvent.BUTTON_SECONDARY) { 0.5f to 0.6f }
        mouse.handle(MotionEvent.ACTION_BUTTON_RELEASE, 0, MotionEvent.BUTTON_SECONDARY) { null }
        assertEquals(listOf("move 0.5 0.6", "button 1 true", "button 1 false"), events)
    }

    @Test
    fun pointerMappingRespectsLetterboxAndCurrentZoom() {
        assertNull(mapScreenToStream(Offset(50f, 300f), 1000f, 600f, 800, 800, 1f, 0f, 0f, clampToStream = false))
        assertEquals(0f to 0.5f, mapScreenToStream(Offset(50f, 300f), 1000f, 600f, 800, 800, 1f, 0f, 0f))
        assertEquals(0.375f to 0.5f, mapScreenToStream(Offset(450f, 300f), 1000f, 600f, 800, 800, 2f, 100f, 0f, clampToStream = false))
    }
}
