package com.rc.android.ui

/** The host renders at a smaller desktop size so the same UI text occupies more screen pixels. */
internal fun hostedContentSize(width: UInt, percent: Int): UInt {
    val factor = percent.coerceIn(100, 200).toUInt()
    return (width * 100u / factor).coerceAtLeast(1u)
}

internal fun contentScaleCap(width: UInt, percent: Int): UInt = hostedContentSize(width, percent)
