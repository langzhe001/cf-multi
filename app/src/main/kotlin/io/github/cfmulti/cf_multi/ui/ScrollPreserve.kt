package io.github.cfmulti.cf_multi.ui

import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ScrollView

/**
 * Pure scroll-anchor arithmetic (no Android types), so the
 * fold/scroll regression tests can pin the math without a device.
 *
 * Coordinates are content pixels: an anchor's top inside the
 * ScrollView's single child, and scrollY as the viewport's top in
 * the same space. Keeping the tapped fold header at the same
 * viewport offset means `desired = anchorTop - offset`, clamped to
 * the scrollable range — when collapsing shrinks the content so far
 * that the offset is physically unreachable, the clamp lands at the
 * bottom instead of snapping to the top.
 */
object ScrollAnchorCalc {
    /** Largest legal scrollY for [contentHeight] in [viewportHeight]. */
    fun maxScrollY(contentHeight: Int, viewportHeight: Int): Int =
        (contentHeight - viewportHeight).coerceAtLeast(0)

    /** [savedScrollY] clamped into the new content's range. */
    fun clampScrollY(
        savedScrollY: Int,
        contentHeight: Int,
        viewportHeight: Int,
    ): Int = savedScrollY.coerceIn(
        0, maxScrollY(contentHeight, viewportHeight))

    /** Anchor's offset from the viewport top before a toggle. */
    fun anchorOffset(anchorTopInContent: Int, scrollY: Int): Int =
        anchorTopInContent - scrollY

    /**
     * scrollY that puts the anchor (now at [anchorTopInContent]
     * after expand/collapse/rebuild) back at [offsetFromViewportTop].
     */
    fun restoreYForAnchor(
        anchorTopInContent: Int,
        offsetFromViewportTop: Int,
        contentHeight: Int,
        viewportHeight: Int,
    ): Int = clampScrollY(
        anchorTopInContent - offsetFromViewportTop,
        contentHeight, viewportHeight)
}

/**
 * Fold/scroll preservation for the whole app (Slice C).
 *
 * Root cause of "tap a collapsed note, page jumps to the top,
 * jittery": most pages rebuild their whole tree in `refresh()` —
 * including a brand-new [ScrollView] whose scrollY starts at 0 —
 * and the few places that restored scroll did so in `post {}`,
 * after a frame at the top had already drawn.
 *
 * Two fixes, in order of preference:
 *  1. [toggleInPlace] — the fold flips/adds/removes only its own
 *     content inside the existing ScrollView; the tapped header is
 *     the anchor and is put back at the same viewport offset after
 *     layout, before draw.
 *  2. [capture]/[restoreIn] (or [restore] on a known ScrollView) —
 *     where a rebuild is unavoidable (import-method accordion,
 *     theme/external refresh), the old scrollY (or a tagged
 *     anchor's offset, [captureAnchor]/[restoreAnchor]) is restored
 *     on the first global-layout / pre-draw pass, i.e. after the
 *     new content is measured but before it is drawn, so no
 *     top-of-page frame is ever shown. A `post {}` fallback covers
 *     trees that never go through a draw traversal (tests, GONE
 *     pages); it is a no-op once the pre-draw restore has run.
 */
object ScrollPreserve {

    /** First [ScrollView] at or under [root] (page scroll), if any. */
    fun firstScrollView(root: View?): ScrollView? {
        if (root == null) return null
        if (root is ScrollView) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                firstScrollView(root.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    /** Nearest enclosing [ScrollView] of [view], if any. */
    fun scrollAncestor(view: View): ScrollView? {
        var parent = view.parent
        while (parent != null) {
            if (parent is ScrollView) return parent
            parent = (parent as? View)?.parent
        }
        return null
    }

    /** Current page scrollY under [root]; 0 when there is none. */
    fun capture(root: View?): Int = firstScrollView(root)?.scrollY ?: 0

    /**
     * Restore [savedScrollY] on the first ScrollView under [root]
     * (call after a rebuild). No-op for 0: a fresh tree already
     * starts at the top, and forcing it would fight autofocus.
     */
    fun restoreIn(root: View?, savedScrollY: Int) {
        if (savedScrollY <= 0) return
        val scroll = firstScrollView(root) ?: return
        restore(scroll, savedScrollY)
    }

    /**
     * Restore [savedScrollY] on [scroll] before the next draw.
     * Unlike [restoreIn], 0 is honoured (explicit scroll-to-top,
     * e.g. Resources account switch) so it also beats the old
     * `post { scrollTo(0, 0) }` one-frame flash.
     */
    fun restore(scroll: ScrollView, savedScrollY: Int) {
        scheduleRestore(scroll) { contentHeight, viewportHeight ->
            ScrollAnchorCalc.clampScrollY(
                savedScrollY, contentHeight, viewportHeight)
        }
    }

    /** A tagged anchor's viewport offset, captured pre-rebuild. */
    class Anchor(val tag: String, val offsetFromViewportTop: Int)

    /**
     * Capture [anchor]'s offset from its ScrollView's viewport top.
     * Null when the anchor is not inside a ScrollView (nothing to
     * preserve) or has not been laid out yet.
     */
    fun captureAnchor(anchor: View): Anchor? {
        val tag = anchor.tag as? String ?: return null
        val scroll = scrollAncestor(anchor) ?: return null
        val top = anchorTopInContent(anchor, scroll) ?: return null
        return Anchor(
            tag, ScrollAnchorCalc.anchorOffset(top, scroll.scrollY))
    }

    /**
     * After a rebuild, scroll the first ScrollView under [root] so
     * the view tagged [Anchor.tag] sits at its captured offset.
     * This is what an accordion needs when opening a lower method
     * closes the one above it: plain scrollY restore would leave
     * the tapped header shifted up by the closed body's height.
     * Falls back to leaving scroll untouched if the anchor is gone.
     */
    fun restoreAnchor(root: View?, anchor: Anchor?) {
        if (root == null || anchor == null) return
        val scroll = firstScrollView(root) ?: return
        scheduleRestore(scroll) { contentHeight, viewportHeight ->
            val target = findByTag(root, anchor.tag)
                ?: return@scheduleRestore null
            val top = anchorTopInContent(target, scroll)
                ?: return@scheduleRestore null
            ScrollAnchorCalc.restoreYForAnchor(
                top, anchor.offsetFromViewportTop,
                contentHeight, viewportHeight)
        }
    }

    /**
     * Run [toggle] (visibility flip / add / remove of fold content)
     * in place, then put [anchor] — the tapped header — back at
     * the same viewport offset after layout, before draw. When the
     * content change is entirely below the header this is a no-op;
     * when collapsing clamps scrollY, the header stays as close to
     * its tapped position as the shorter content allows instead of
     * the page snapping around.
     */
    fun toggleInPlace(anchor: View, toggle: () -> Unit) {
        val scroll = scrollAncestor(anchor)
        val topBefore = scroll?.let { anchorTopInContent(anchor, it) }
        toggle()
        if (scroll == null || topBefore == null) return
        val offset = ScrollAnchorCalc.anchorOffset(
            topBefore, scroll.scrollY)
        scheduleRestore(scroll) { contentHeight, viewportHeight ->
            val top = anchorTopInContent(anchor, scroll)
                ?: return@scheduleRestore null
            ScrollAnchorCalc.restoreYForAnchor(
                top, offset, contentHeight, viewportHeight)
        }
    }

    /** Anchor top in the ScrollView child's coordinate space. */
    internal fun anchorTopInContent(
        anchor: View,
        scroll: ScrollView,
    ): Int? {
        var top = 0
        var view: View = anchor
        while (true) {
            val parent = view.parent as? ViewGroup ?: return null
            top += view.top
            if (parent === scroll) return top
            view = parent
        }
    }

    private fun findByTag(root: View, tag: String): View? {
        if (root.tag == tag) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findByTag(root.getChildAt(i), tag)?.let { return it }
            }
        }
        return null
    }

    /**
     * Apply the scrollY computed by [desiredY] (null = give up,
     * anchor gone) as soon as the new content is laid out, before
     * it draws. Immediate attempt first (already-laid-out trees),
     * then one-shot global-layout + pre-draw listeners, then a
     * post fallback; whichever runs first with a measured content
     * height wins and the rest become no-ops.
     */
    private fun scheduleRestore(
        scroll: ScrollView,
        desiredY: (contentHeight: Int, viewportHeight: Int) -> Int?,
    ) {
        var done = false
        fun attempt(): Boolean {
            if (done) return true
            val content = if (scroll.childCount > 0) {
                scroll.getChildAt(0)
            } else {
                null
            }
            val contentHeight = content?.height ?: 0
            val viewportHeight = scroll.height -
                scroll.paddingTop - scroll.paddingBottom
            // Not laid out yet: wait for the layout/pre-draw pass
            // instead of clamping against a zero height (that clamp
            // to 0 is exactly the jump-to-top being fixed).
            if (contentHeight <= 0 || viewportHeight <= 0) return false
            // Rebuilt children report stale height / top=0 until
            // the next layout pass; restoring against that geometry
            // would clamp to the wrong place and mark done.
            if (content?.isLayoutRequested == true ||
                scroll.isLayoutRequested) return false
            val y = desiredY(contentHeight, viewportHeight)
            done = true
            if (y != null && y != scroll.scrollY) scroll.scrollTo(0, y)
            return true
        }
        if (attempt()) return
        val observer = scroll.viewTreeObserver
        if (observer.isAlive) {
            val layoutListener =
                object : ViewTreeObserver.OnGlobalLayoutListener {
                    override fun onGlobalLayout() {
                        if (attempt() && observer.isAlive) {
                            observer.removeOnGlobalLayoutListener(this)
                        }
                    }
                }
            observer.addOnGlobalLayoutListener(layoutListener)
            val preDrawListener =
                object : ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        if (attempt() && observer.isAlive) {
                            observer.removeOnPreDrawListener(this)
                        }
                        return true
                    }
                }
            observer.addOnPreDrawListener(preDrawListener)
        }
        // Fallback for trees with no draw traversal (Robolectric
        // manual layout, GONE page): by post time the content is
        // measured in tests; on device the pre-draw restore above
        // has normally already run and this is a no-op.
        scroll.post { attempt() }
    }
}
