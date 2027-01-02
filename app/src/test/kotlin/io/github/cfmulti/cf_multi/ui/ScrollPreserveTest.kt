package io.github.cfmulti.cf_multi.ui

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper

/**
 * Slice C fold/scroll regression: tapping a collapsed note used to
 * rebuild the page with a fresh ScrollView at scrollY=0 (and the
 * few post{} restores drew one frame at the top first). These pin
 * the anchor math plus the three restore paths: rebuild scrollY,
 * rebuild anchor (accordion closing the section above), in-place
 * toggle, and the real Settings 安全说明 fold end to end.
 */
@RunWith(RobolectricTestRunner::class)
class ScrollPreserveTest {

    private fun spacer(activity: Activity, height: Int): View =
        View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(1, height)
        }

    private fun tallScroll(
        activity: Activity,
        vararg children: View,
    ): ScrollView {
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            children.forEach { addView(it) }
        }
        return ScrollView(activity).apply {
            addView(body, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun layout(root: View, height: Int = 1000) {
        root.measure(
            View.MeasureSpec.makeMeasureSpec(
                1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(
                height, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 1080, height)
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun anchorCalcClampsAndRestoresOffset() {
        assertEquals(3000, ScrollAnchorCalc.maxScrollY(4000, 1000))
        assertEquals(0, ScrollAnchorCalc.maxScrollY(800, 1000))
        // Saved position beyond the shrunken content clamps to the
        // bottom, never back to the top.
        assertEquals(500, ScrollAnchorCalc.clampScrollY(2400, 1500, 1000))
        assertEquals(0, ScrollAnchorCalc.clampScrollY(-50, 4000, 1000))
        assertEquals(1200, ScrollAnchorCalc.clampScrollY(1200, 4000, 1000))
        // Header tapped 200px below the viewport top, then the
        // section above it closes (header top 2000 -> 500): scroll
        // follows so the header stays 200px below the top.
        val offset = ScrollAnchorCalc.anchorOffset(2000, 1800)
        assertEquals(200, offset)
        assertEquals(300, ScrollAnchorCalc.restoreYForAnchor(
            500, offset, contentHeight = 2600, viewportHeight = 1000))
        // Collapse so far the offset is unreachable: bottom clamp.
        assertEquals(100, ScrollAnchorCalc.restoreYForAnchor(
            500, offset, contentHeight = 1100, viewportHeight = 1000))
    }

    @Test
    fun rebuildRestoreKeepsScrollY() {
        val activity = UiTestSupport.activity()
        val root = FrameLayout(activity)
        val first = tallScroll(activity, spacer(activity, 4000))
        root.addView(first)
        activity.setContentView(root)
        layout(root)
        first.scrollTo(0, 1200)
        assertEquals(1200, first.scrollY)

        // Simulate refresh(): whole tree replaced, fresh ScrollView.
        val saved = ScrollPreserve.capture(root)
        root.removeAllViews()
        val second = tallScroll(activity, spacer(activity, 4000))
        root.addView(second)
        ScrollPreserve.restoreIn(root, saved)
        layout(root)
        assertEquals(1200, second.scrollY)
    }

    @Test
    fun rebuildAnchorRestoreFollowsShiftedHeader() {
        val activity = UiTestSupport.activity()
        val root = FrameLayout(activity)
        val header = spacer(activity, 100).apply { tag = "fold-header" }
        val first = tallScroll(
            activity, spacer(activity, 2000), header, spacer(activity, 2000))
        root.addView(first)
        activity.setContentView(root)
        layout(root)
        first.scrollTo(0, 1800)
        val anchor = ScrollPreserve.captureAnchor(header)
        assertNotNull(anchor)
        assertEquals(200, anchor!!.offsetFromViewportTop)

        // Accordion: section above closes, header moves up 1500px.
        root.removeAllViews()
        val newHeader = spacer(activity, 100).apply { tag = "fold-header" }
        val second = tallScroll(
            activity, spacer(activity, 500), newHeader, spacer(activity, 2000))
        root.addView(second)
        ScrollPreserve.restoreAnchor(root, anchor)
        layout(root)
        assertEquals(300, second.scrollY)
    }

    @Test
    fun inPlaceToggleKeepsScrollY() {
        val activity = UiTestSupport.activity()
        val header = spacer(activity, 100)
        val foldContent = spacer(activity, 900).apply { visibility = View.GONE }
        val scroll = tallScroll(
            activity, spacer(activity, 1500), header, foldContent, spacer(activity, 2000))
        val root = FrameLayout(activity).apply { addView(scroll) }
        activity.setContentView(root)
        layout(root)
        scroll.scrollTo(0, 1300)

        ScrollPreserve.toggleInPlace(header) {
            foldContent.visibility = View.VISIBLE
        }
        layout(root)
        assertEquals(1300, scroll.scrollY)

        ScrollPreserve.toggleInPlace(header) {
            foldContent.visibility = View.GONE
        }
        layout(root)
        assertEquals(1300, scroll.scrollY)
    }

    @Test
    fun settingsSecurityFoldKeepsScrollAndStaysOutOfTreeCollapsed() {
        val activity = UiTestSupport.activity()
        val page = SettingsPage(
            activity, FakeSettingsGateway(),
            paletteProvider = { CfTheme.palette(false) },
            version = "0.2.0")
        activity.setContentView(page)
        // Short viewport so the page definitely scrolls.
        layout(page, height = 800)
        val scroll = ScrollPreserve.firstScrollView(page)
        assertNotNull(scroll)
        scroll!!.scrollTo(0, 600)
        layout(page, height = 800)
        val before = scroll.scrollY
        assertTrue("page scrolls: before=$before", before > 0)
        assertNull(UiTestSupport.findTextContaining(
            page, "每个账号的 Cookie 与网页存储互相隔离"))

        val toggle = UiTestSupport.findByTag(
            page, SettingsPage.TAG_SECURITY_TOGGLE)
        assertNotNull(toggle)
        assertTrue(toggle!!.performClick())
        layout(page, height = 800)
        assertNotNull(UiTestSupport.findTextContaining(
            page, "每个账号的 Cookie 与网页存储互相隔离"))
        assertEquals(
            "expand keeps scrollY", before, scroll.scrollY)

        assertTrue(toggle.performClick())
        layout(page, height = 800)
        assertNull(UiTestSupport.findTextContaining(
            page, "每个账号的 Cookie 与网页存储互相隔离"))
        assertTrue(
            "collapse does not jump to top: ${scroll.scrollY}",
            scroll.scrollY > 0)
    }
}
