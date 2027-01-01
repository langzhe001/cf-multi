package io.github.cfmulti.cf_multi.ui

/**
 * Selection state for a segmented control.
 *
 * Root cause of the vault TOTP bug (digits 6 -> 8 could not switch
 * back to 6, SHA1 -> SHA256/512 could not switch back to SHA1): the
 * click listener captured the build-time `isSel` flag, so the option
 * selected at build time ignored every later tap forever. Selection
 * must live in mutable state consulted at tap time, never in a
 * captured build-time boolean.
 */
internal class SegmentedState(initial: Int) {
    var current: Int = initial
        private set

    /** Select [value]; returns true when the selection changed. */
    fun select(value: Int): Boolean {
        if (value == current) return false
        current = value
        return true
    }

    fun isSelected(value: Int): Boolean = value == current
}

/**
 * Adaptive dialog content cap: never more than [fraction] of the
 * screen, and never so tall that title/actions chrome plus the IME
 * push the window off-screen. Pure logic for unit tests.
 */
internal object DialogCap {
    fun contentCapPx(
        screenHeightPx: Int,
        fraction: Float,
        chromePx: Int,
        imeBottomPx: Int = 0,
        minCapPx: Int = 0,
    ): Int {
        if (screenHeightPx <= 0) return 0
        val byFraction = (screenHeightPx * fraction).toInt()
        val byFit = screenHeightPx - chromePx - imeBottomPx
        return maxOf(minOf(byFraction, byFit), minOf(minCapPx, byFraction))
            .coerceAtLeast(0)
    }
}
