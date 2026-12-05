package com.rc.android.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.PointerIcon
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import com.rc.android.model.CursorGlyph
import com.rc.android.model.HostCursor
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val TEXT_POINTER_DURATION_MS = 2_000L

internal data class MouseTextTarget(
    val local: Offset,
    val remote: Offset,
    val expiresAtMs: Long,
) {
    fun matches(cursor: HostCursor): Boolean = cursor.visible &&
        abs(cursor.normX - remote.x) <= 0.005f && abs(cursor.normY - remote.y) <= 0.005f
}

internal fun windowsPointerIcon(glyph: CursorGlyph?): PointerIcon {
    if (glyph != null) {
        val bitmap = glyph.bitmap.asAndroidBitmap()
        val displayWidth = glyph.displayWidth.coerceAtLeast(1)
        val displayHeight = glyph.displayHeight.coerceAtLeast(1)
        val scale = (96f / maxOf(displayWidth, displayHeight)).coerceAtMost(1f)
        val width = (displayWidth * scale).roundToInt().coerceAtLeast(1)
        val height = (displayHeight * scale).roundToInt().coerceAtLeast(1)
        val rendered = Bitmap.createScaledBitmap(bitmap, width, height, true)
        val hotX = (glyph.hotX * (width.toFloat() / bitmap.width)).coerceIn(0f, width - 1f)
        val hotY = (glyph.hotY * (height.toFloat() / bitmap.height)).coerceIn(0f, height - 1f)
        return PointerIcon.create(rendered, hotX, hotY)
    }

    val bitmap = Bitmap.createBitmap(24, 32, Bitmap.Config.ARGB_8888)
    val arrow = Path().apply {
        moveTo(1.5f, 1.5f)
        lineTo(1.5f, 25.5f)
        lineTo(8.5f, 19.5f)
        lineTo(13.5f, 30.5f)
        lineTo(17.5f, 28.5f)
        lineTo(12.5f, 18.5f)
        lineTo(22.5f, 18.5f)
        close()
    }
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    val canvas = Canvas(bitmap)
    canvas.drawPath(arrow, paint)
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = 1.5f
    paint.color = Color.BLACK
    canvas.drawPath(arrow, paint)
    return PointerIcon.create(bitmap, 1.5f, 1.5f)
}

internal class MouseMotion(
    private val onMove: (Float, Float) -> Unit,
    private val onButton: (Int, Boolean) -> Unit,
    private val onWheel: (Int, Boolean) -> Unit,
) {
    private val buttons = HardwareMouseButtonTracker()
    private var remoteButtons = 0
    val hasRemoteButtons: Boolean get() = remoteButtons != 0

    fun handle(
        action: Int,
        buttonState: Int,
        actionButton: Int,
        vertical: Int = 0,
        horizontal: Int = 0,
        mapAtPointer: (clampToStream: Boolean) -> Pair<Float, Float>?,
    ) {
        val dragging = remoteButtons != 0
        if (!dragging && action == MotionEvent.ACTION_HOVER_MOVE && buttonState == 0) return

        val changes = buttons.update(action, buttonState, actionButton)
        val scroll = vertical != 0 || horizontal != 0
        if (!dragging && !scroll && changes.none { it.down }) return

        val position = mapAtPointer(dragging)
        if (position != null) onMove(position.first, position.second)
        for (change in changes) {
            val buttonMask = 1 shl change.button
            if (change.down && position != null) {
                remoteButtons = remoteButtons or buttonMask
                onButton(change.button, true)
            } else if (!change.down && (remoteButtons and buttonMask) != 0) {
                remoteButtons = remoteButtons and buttonMask.inv()
                onButton(change.button, false)
            }
        }
        if (position != null) {
            if (vertical != 0) onWheel(vertical, false)
            if (horizontal != 0) onWheel(horizontal, true)
        }
    }

    fun reset() {
        buttons.reset()
        remoteButtons = 0
    }
}
