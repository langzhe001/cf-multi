package io.github.cfmulti.cf_multi.ui

import android.app.Activity
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import io.github.cfmulti.cf_multi.core.LoginState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Every tappable path on the account list, pumping real views.
 *  Not run locally (no Kotlin/Android toolchain); CI runs Robolectric. */
@RunWith(RobolectricTestRunner::class)
class UiAccountListTest {

    private lateinit var activity: Activity
    private lateinit var gateway: FakeAccountGateway
    private lateinit var page: AccountListPage
    private var opened: AccountUi? = null
    private val deletedProfiles = mutableListOf<String>()
    private var deleteProfileError: Exception? = null

    @Before
    fun setUp() {
        activity = UiTestSupport.activity()
        gateway = FakeAccountGateway()
        opened = null
        deletedProfiles.clear()
        deleteProfileError = null
        page = AccountListPage(activity, gateway,
            paletteProvider = { CfTheme.palette(false) },
            onOpenAccount = { opened = it },
            onDeleteAccountData = { account ->
                deleteProfileError?.let { throw it }
                deletedProfiles.add(account.id)
            })
        activity.setContentView(page)
        UiTestSupport.layout(page)
    }

    private fun decor(): View = activity.window.decorView

    private fun dialogFields(): List<EditText> =
        UiTestSupport.walk(UiTestSupport.dialogRoot())
            .filterIsInstance<EditText>()

    @Test
    fun emptyStateAndAddFlowWithInlineNameError() {
        assertNotNull(UiTestSupport.findText(page, "还没有账号"))
        assertNotNull(UiTestSupport.findTextContaining(page, "互相隔离"))
        assertTrue(UiTestSupport.clickText(page, "添加账号"))

        // Empty name: inline error, dialog stays open.
        assertTrue(UiTestSupport.clickText(UiTestSupport.dialogRoot(), "添加"))
        assertNotNull(UiTestSupport.findText(
            UiTestSupport.dialogRoot(), "请填写账号名称"))
        assertTrue(UiTestSupport.latestDialog()!!.isShowing)
        assertTrue(gateway.accounts().isEmpty())

        val fields = dialogFields()
        assertEquals(3, fields.size)
        fields[0].setText("主账号")
        fields[1].setText("a@example.com")
        fields[2].setText("0123456789abcdef0123456789abcdef")
        // Pick the second avatar colour.
        val color = CfTheme.AVATAR_CHOICES[1]
        UiTestSupport.findByTag(UiTestSupport.dialogRoot(), "color-$color")
            ?.performClick()
        assertTrue(UiTestSupport.clickText(UiTestSupport.dialogRoot(), "添加"))

        assertEquals(1, gateway.accounts().size)
        val created = gateway.accounts()[0]
        assertEquals("主账号", created.name)
        assertEquals(color, created.colorValue)
        assertEquals("a@example.com", created.emailHint)
        assertNotNull(UiTestSupport.findText(page, "主账号"))
        assertNotNull(UiTestSupport.findTextContaining(page, "ID 0123"))
        assertNotNull(UiTestSupport.findText(decor(), "已添加账号：主账号，点开即可登录"))
    }

    @Test
    fun searchFiltersAndClears() {
        gateway.seed("主账号", emailHint = "main@example.com")
        gateway.seed("客户 A", cfAccountId = "abcdef0123456789abcdef0123456789")
        page.refresh()
        UiTestSupport.layout(page)

        val search = UiTestSupport.findByTag(page, AccountListPage.TAG_SEARCH)
            as EditText
        search.setText("客户")
        assertNull(UiTestSupport.findText(page, "主账号"))
        assertNotNull(UiTestSupport.findText(page, "客户 A"))

        search.setText("不存在")
        assertNotNull(UiTestSupport.findText(page, "没有匹配的账号"))
        assertNotNull(UiTestSupport.findTextContaining(page, "换个关键词"))

        UiTestSupport.findByDescription(page, "清除搜索")?.performClick()
        assertEquals("", search.text.toString())
        assertNotNull(UiTestSupport.findText(page, "主账号"))
        assertNotNull(UiTestSupport.findText(page, "客户 A"))
    }

    @Test
    fun fastSwitchMarksActiveWithoutOpening() {
        val a = gateway.seed("账号甲")
        val b = gateway.seed("账号乙")
        page.refresh()
        UiTestSupport.layout(page)

        val switches = UiTestSupport.findAllByDescription(
            page, "快速切换为当前账号")
        assertEquals(2, switches.size)
        assertTrue(switches[1].performClick())
        assertEquals(b.id, gateway.activeAccountId())
        assertNull(opened)
        assertNotNull(UiTestSupport.findText(page, "当前"))
        assertNotNull(UiTestSupport.findText(decor(), "已切换为当前账号：账号乙"))
        // Now-active button is disabled with the exact tooltip.
        assertNotNull(UiTestSupport.findByDescription(page, "已是当前账号"))
        assertEquals(a.id, gateway.accounts()[0].id)
    }

    @Test
    fun tapCardOpensAndSetsActive() {
        val a = gateway.seed("账号甲", loginState = LoginState.LOGGED_IN)
        page.refresh()
        UiTestSupport.layout(page)
        assertNotNull(UiTestSupport.findText(page, "已登录"))
        assertTrue(UiTestSupport.clickText(page, "账号甲"))
        assertEquals(a.id, opened?.id)
        assertEquals(a.id, gateway.activeAccountId())
    }

    @Test
    fun loginBadgesRenderAllStates() {
        gateway.seed("甲", loginState = LoginState.LOGGED_IN)
        gateway.seed("乙", loginState = LoginState.EXPIRED)
        gateway.seed("丙", loginState = LoginState.LOGGED_OUT)
        gateway.seed("丁", loginState = LoginState.UNKNOWN)
        page.refresh()
        UiTestSupport.layout(page)
        listOf("已登录", "失效需重登", "未登录", "未检测").forEach {
            assertNotNull(it, UiTestSupport.findText(page, it))
        }
    }

    @Test
    fun menuEditRenamesAccount() {
        gateway.seed("旧名字", emailHint = "old@example.com")
        page.refresh()
        UiTestSupport.layout(page)
        UiTestSupport.findByDescription(page, "更多操作")?.performClick()
        val sheet = UiTestSupport.dialogRoot()
        listOf("打开控制台", "快速切换为当前账号", "重命名 / 编辑", "删除账号")
            .forEach { assertNotNull(it, UiTestSupport.findText(sheet, it)) }
        assertTrue(UiTestSupport.clickText(sheet, "重命名 / 编辑"))

        assertNotNull(UiTestSupport.findText(
            UiTestSupport.dialogRoot(), "编辑账号"))
        val fields = dialogFields()
        assertEquals("旧名字", fields[0].text.toString())
        assertEquals("old@example.com", fields[1].text.toString())
        fields[0].setText("新名字")
        fields[1].setText("")
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "保存"))
        assertEquals("新名字", gateway.accounts()[0].name)
        assertNull(gateway.accounts()[0].emailHint)
        assertNotNull(UiTestSupport.findText(page, "新名字"))
    }

    @Test
    fun deleteCancelThenConfirmWipesProfileFirst() {
        val a = gateway.seed("待删账号")
        page.refresh()
        UiTestSupport.layout(page)

        UiTestSupport.findByDescription(page, "更多操作")?.performClick()
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "删除账号"))
        assertNotNull(UiTestSupport.findTextContaining(
            UiTestSupport.dialogRoot(), "无法恢复"))
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "取消"))
        assertEquals(1, gateway.accounts().size)
        assertTrue(deletedProfiles.isEmpty())

        UiTestSupport.findByDescription(page, "更多操作")?.performClick()
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "删除账号"))
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "删除"))
        assertEquals(listOf(a.id), deletedProfiles)
        assertTrue(gateway.accounts().isEmpty())
        assertNotNull(UiTestSupport.findText(decor(), "已删除账号：待删账号"))
    }

    @Test
    fun deleteProfileFailureKeepsRecord() {
        gateway.seed("保留账号")
        deleteProfileError = IllegalStateException("profile busy")
        page.refresh()
        UiTestSupport.layout(page)
        UiTestSupport.findByDescription(page, "更多操作")?.performClick()
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "删除账号"))
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "删除"))
        assertEquals(1, gateway.accounts().size)
        assertNotNull(UiTestSupport.findTextContaining(
            decor(), "删除失败，账号记录保留"))
    }

    @Test
    fun reorderModeUpDownButtonsAndDone() {
        gateway.seed("甲")
        gateway.seed("乙")
        gateway.seed("丙")
        page.refresh()
        UiTestSupport.layout(page)

        UiTestSupport.findByDescription(page, "调整顺序")?.performClick()
        assertNotNull(UiTestSupport.findTextContaining(page, "用上下箭头"))
        // First up / last down are disabled.
        val ups = UiTestSupport.findAllByDescription(page, "上移")
        val downs = UiTestSupport.findAllByDescription(page, "下移")
        assertEquals(3, ups.size)
        assertFalse(ups[0].isClickable)
        assertFalse(downs[2].isClickable)

        assertTrue(ups[2].performClick()) // 丙 up
        assertEquals(listOf("甲", "丙", "乙"),
            gateway.accounts().map { it.name })
        val downsAfter = UiTestSupport.findAllByDescription(page, "下移")
        assertTrue(downsAfter[0].performClick()) // 甲 down
        assertEquals(listOf("丙", "甲", "乙"),
            gateway.accounts().map { it.name })

        UiTestSupport.findByDescription(page, "完成排序")?.performClick()
        assertNull(UiTestSupport.findTextContaining(page, "用上下箭头"))
    }

    @Test
    fun reorderLongPressDragMovesCard() {
        gateway.seed("甲")
        gateway.seed("乙")
        gateway.seed("丙")
        page.refresh()
        UiTestSupport.layout(page)
        UiTestSupport.findByDescription(page, "调整顺序")?.performClick()
        UiTestSupport.layout(page)

        val handle = UiTestSupport.findByTag(page, "drag-handle-2")
        assertNotNull(handle)
        handle!!.dispatchTouchEvent(
            MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 10f, 10f, 0))
        assertTrue(handle.performLongClick())
        handle.dispatchTouchEvent(
            MotionEvent.obtain(0, 50, MotionEvent.ACTION_MOVE, 10f, -600f, 0))
        handle.dispatchTouchEvent(
            MotionEvent.obtain(0, 100, MotionEvent.ACTION_UP, 10f, -600f, 0))
        assertEquals("丙", gateway.accounts()[0].name)
    }

    @Test
    fun saveFailureSurfacesExactCopy() {
        gateway.failNext = IllegalStateException("disk full")
        assertTrue(UiTestSupport.clickText(page, "添加账号"))
        dialogFields()[0].setText("会失败")
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "添加"))
        assertTrue(gateway.accounts().isEmpty())
        assertNotNull(UiTestSupport.findTextContaining(decor(), "保存失败"))
    }
}
