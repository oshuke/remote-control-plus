package com.rc.android.ui

import android.content.Context
import java.util.Locale

/**
 * Persisted position of the fullscreen floating capsule (item 27).
 *
 * Fractions are normalized over the drag travel area (0..1 on each axis, top-left
 * origin); the default is top-center. Stored as a tiny `h=..;v=..` string so the
 * codec stays JVM-testable like `VirtualGamepadLayoutConfig`.
 */
internal data class FullscreenCapsulePosition(
    val horizontal: Float,
    val vertical: Float,
) {
    fun toJson(): String = String.format(
        Locale.US,
        "h=%.5f;v=%.5f",
        horizontal.coerceIn(0f, 1f),
        vertical.coerceIn(0f, 1f),
    )

    companion object {
        /** Default dock position: horizontally centered, flush with the top. */
        val TOP_CENTER = FullscreenCapsulePosition(horizontal = 0.5f, vertical = 0f)

        fun fromJson(raw: String?): FullscreenCapsulePosition {
            if (raw.isNullOrBlank()) return TOP_CENTER
            var horizontal = TOP_CENTER.horizontal
            var vertical = TOP_CENTER.vertical
            for (entry in raw.split(';')) {
                val eq = entry.indexOf('=')
                if (eq <= 0) continue
                val value = entry.substring(eq + 1).trim().toFloatOrNull() ?: continue
                when (entry.substring(0, eq).trim()) {
                    "h" -> horizontal = value.coerceIn(0f, 1f)
                    "v" -> vertical = value.coerceIn(0f, 1f)
                }
            }
            return FullscreenCapsulePosition(horizontal, vertical)
        }
    }
}

/** SharedPreferences wrapper; the codec above carries the round-trip logic. */
internal object FullscreenCapsuleStore {
    private const val PREFS_NAME = "rc_fullscreen_capsule"
    private const val KEY_POSITION = "position_v1"

    fun load(context: Context): FullscreenCapsulePosition {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return FullscreenCapsulePosition.fromJson(prefs.getString(KEY_POSITION, null))
    }

    fun save(context: Context, position: FullscreenCapsulePosition) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_POSITION, position.toJson())
            .apply()
    }
}
