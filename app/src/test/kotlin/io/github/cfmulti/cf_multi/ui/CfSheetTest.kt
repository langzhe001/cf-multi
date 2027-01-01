package io.github.cfmulti.cf_multi.ui

import android.graphics.Insets
import android.provider.Settings
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.cfmulti.cf_multi.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import android.os.Looper

/** CfSheet pump: rows/trailing/danger/disabled, row click order,
 *  scrim/back/dismiss, replace, scroll cap, insets, animator scale. */
@RunWith(RobolectricTestRunner::class)
class CfSheetTest {

    private fun host(): Pair<android.app.Activity, FrameLayout> {
        val activity = UiTestSupport.activity()
        val parent = FrameLayout(activity)
        activity.setContentView(parent)
        UiTestSupport.layout(parent)
        return activity to parent
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test
    fun rowsPumpWithCheckDotDangerAndDisabled() {
        val (activity, parent) = host()
        val p = CfTheme.palette(false)
        var clicked = ""
        val sheet = CfSheet(activity, p)
        sheet.show(parent, "账号操作", listOf(
            CfSheet.Row(R.drawable.ic_edit, "重命名 / 编辑", "副标题",
                trailingCheck = true, residentDot = true) { clicked = "edit" },
            CfSheet.Row(null, "纯文本行") { clicked = "plain" },
            CfSheet.Row(R.drawable.ic_delete, "删除账号", danger = true) {
                clicked = "delete"
            },
            CfSheet.Row(R.drawable.ic_lock, "不可用", enabled = false) {
                clicked = "disabled"
            },
        ))
        idle()
        assertTrue(sheet.isShowing)
        assertNotNull(UiTestSupport.findByTag(parent, CfSheet.TAG_OVERLAY))
        assertNotNull(UiTestSupport.findByTag(parent, CfSheet.TAG_SCRIM))
        assertNotNull(UiTestSupport.findByTag(parent, CfSheet.TAG_GRABBER))
        assertNotNull(UiTestSupport.findText(parent, "账号操作"))
        assertNotNull(UiTestSupport.findText(parent, "副标题"))
        assertNotNull(UiTestSupport.findByTag(parent, CfSheet.TAG_CHECK))
        assertNotNull(UiTestSupport.findByTag(parent, CfSheet.TAG_DOT))
        assertEquals(p.error,
            UiTestSupport.findText(parent, "删除账号")!!.currentTextColor)

        val disabled = UiTestSupport.findByTag(parent, "cf-sheet-row-3")!!
        assertFalse(disabled.isClickable)
        assertEquals(0.38f, disabled.alpha, 0.001f)
        disabled.performClick()
        assertEquals("", clicked)
        assertTrue(sheet.isShowing)

        // Enabled row: sheet is already dismissed when onClick runs.
        sheet.dismiss()
        idle()
        var showingDuringClick = true
        val sheet2 = CfSheet(activity) { p }
        sheet2.show(parent, "t", listOf(
            CfSheet.Row(null, "动作") { showingDuringClick = sheet2.isShowing },
        ))
        UiTestSupport.findByTag(parent, "cf-sheet-row-0")!!.performClick()
        idle()
        assertFalse(showingDuringClick)
        assertFalse(sheet2.isShowing)
        assertNull(UiTestSupport.findByTag(parent, CfSheet.TAG_OVERLAY))
    }

    @Test
    fun scrimAndBackCloseSheetTapDoesNot() {
        val (activity, parent) = host()
        val sheet = CfSheet(activity, CfTheme.palette(true))
        assertFalse(sheet.onBackPressed()) // not showing: host proceeds

        sheet.show(parent, "菜单", listOf(CfSheet.Row(null, "行") {}))
        idle()
        UiTestSupport.findByTag(parent, CfSheet.TAG_SHEET)!!.performClick()
        assertTrue(sheet.isShowing)

        UiTestSupport.findByTag(parent, CfSheet.TAG_SCRIM)!!.performClick()
        assertFalse(sheet.isShowing)
        assertEquals(0, parent.childCount)
        sheet.dismiss() // idempotent

        sheet.show(parent, "菜单", listOf(CfSheet.Row(null, "行") {}))
        assertTrue(sheet.onBackPressed())
        assertFalse(sheet.isShowing)
        assertEquals(0, parent.childCount)
        assertFalse(sheet.onBackPressed())
    }

    @Test
    fun showReplacesAndRowsScrollUnderCap() {
        val (activity, parent) = host()
        val sheet = CfSheet(activity, CfTheme.palette(false))
        sheet.show(parent, "旧", listOf(CfSheet.Row(null, "旧行") {}))
        sheet.show(parent, "新", (0 until 30).map { i ->
            CfSheet.Row(R.drawable.ic_person, "行$i") {}
        })
        idle()
        UiTestSupport.layout(parent)
        assertNull(UiTestSupport.findText(parent, "旧行"))
        assertNotNull(UiTestSupport.findText(parent, "行29"))
        assertEquals(1, UiTestSupport.walk(parent)
            .count { it.tag == CfSheet.TAG_OVERLAY })
        val scroll = UiTestSupport.findByTag(parent, CfSheet.TAG_SCROLL)
            as ScrollView
        // Parent laid out 1920 tall: scroll area capped at 72%.
        assertTrue(scroll.measuredHeight in 1..(1920 * 0.72f).toInt())
        assertTrue(scroll.getChildAt(0).measuredHeight > scroll.measuredHeight)
    }

    @Test
    fun navInsetsBecomeBottomPadding() {
        val (activity, parent) = host()
        val sheet = CfSheet(activity, CfTheme.palette(false))
        sheet.show(parent, "菜单", listOf(CfSheet.Row(null, "行") {}))
        val sheetView = UiTestSupport.findByTag(parent, CfSheet.TAG_SHEET)!!
        val insets = WindowInsets.Builder()
            .setInsets(WindowInsets.Type.systemBars(),
                Insets.of(0, 0, 0, 48))
            .build()
        sheetView.dispatchApplyWindowInsets(insets)
        assertEquals(CfTheme.dp(activity, 8) + 48, sheetView.paddingBottom)
    }

    @Test
    fun animatorScaleZeroShowsImmediately() {
        val (activity, parent) = host()
        val resolver = activity.contentResolver
        val before = Settings.Global.getFloat(resolver,
            Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        try {
            Settings.Global.putFloat(resolver,
                Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
            val sheet = CfSheet(activity, CfTheme.palette(false))
            sheet.show(parent, "菜单", listOf(CfSheet.Row(null, "行") {}))
            val overlay = UiTestSupport.findByTag(parent, CfSheet.TAG_OVERLAY)!!
            assertEquals(1f, overlay.alpha, 0.001f)
            val sheetView = UiTestSupport.findByTag(parent, CfSheet.TAG_SHEET)!!
            assertEquals(0f, sheetView.translationY, 0.001f)
            assertTrue(sheet.isShowing)
        } finally {
            Settings.Global.putFloat(resolver,
                Settings.Global.ANIMATOR_DURATION_SCALE, before)
        }
    }

    @Test
    fun blankTitleAndEmptyRowsStillShow() {
        val (activity, parent) = host()
        val sheet = CfSheet(activity, CfTheme.palette(false))
        sheet.show(parent, "", emptyList())
        idle()
        assertTrue(sheet.isShowing)
        assertNotNull(UiTestSupport.findByTag(parent, CfSheet.TAG_GRABBER))
        assertTrue(UiTestSupport.walk(parent)
            .filterIsInstance<TextView>().isEmpty())
        assertTrue(sheet.onBackPressed())
    }
}
