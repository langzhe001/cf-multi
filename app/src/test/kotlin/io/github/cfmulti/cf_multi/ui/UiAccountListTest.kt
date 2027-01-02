package io.github.cfmulti.cf_multi.ui

import android.app.Activity
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import io.github.cfmulti.cf_multi.core.LoginState
import io.github.cfmulti.cf_multi.core.OpenMode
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
    private val resourcesOpened = mutableListOf<AccountUi>()
    private val deletedProfiles = mutableListOf<String>()
    private var deleteProfileError: Exception? = null

    @Before
    fun setUp() {
        activity = UiTestSupport.activity()
        gateway = FakeAccountGateway()
        opened = null
        resourcesOpened.clear()
        deletedProfiles.clear()
        deleteProfileError = null
        page = AccountListPage(activity, gateway,
            paletteProvider = { CfTheme.palette(false) },
            onOpenAccount = { opened = it },
            onDeleteAccountData = { account ->
                deleteProfileError?.let { throw it }
                deletedProfiles.add(account.id)
            },
            onOpenResources = { resourcesOpened.add(it) })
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
        assertEquals(6, fields.size) // name/email/cfId/note/group/customUrl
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
        // Card final: no 当前 word on the card; selection is the
        // blue border + glow (isSelected + elevation on the card).
        assertNull(UiTestSupport.findText(page, "当前"))
        val selectedCard = UiTestSupport.findByTag(page,
            "account-card-${b.id}")!!
        assertTrue(selectedCard.isSelected)
        assertTrue(selectedCard.elevation > 0f)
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
    fun cardResourcesButtonInvokesCallbackWithFreshAccount() {
        val a = gateway.seed("账号甲")
        val b = gateway.seed("账号乙")
        page.refresh()
        UiTestSupport.layout(page)

        val buttons = UiTestSupport.findAllByDescription(page, "资源与额度")
        assertEquals(2, buttons.size)
        // A background edit after render (e.g. saved CF account id)
        // must be what the callback receives, not the card snapshot.
        gateway.update(b.copy(
            cfAccountId = "0123456789abcdef0123456789abcdef"))
        assertTrue(buttons[1].performClick())
        assertEquals(1, resourcesOpened.size)
        assertEquals(b.id, resourcesOpened[0].id)
        assertEquals("0123456789abcdef0123456789abcdef",
            resourcesOpened[0].cfAccountId)
        // Opening resources neither opens the dashboard nor switches.
        assertNull(opened)
        assertNull(gateway.activeAccountId())
        assertEquals(a.id, gateway.accounts()[0].id)
    }

    @Test
    fun menuResourcesRowInvokesCallback() {
        val a = gateway.seed("资源账号",
            cfAccountId = "abcdef0123456789abcdef0123456789")
        page.refresh()
        UiTestSupport.layout(page)
        UiTestSupport.findByDescription(page, "更多操作")?.performClick()
        val sheet = UiTestSupport.dialogRoot()
        assertNotNull(UiTestSupport.findText(sheet, "资源与额度"))
        assertTrue(UiTestSupport.clickText(sheet, "资源与额度"))
        assertEquals(1, resourcesOpened.size)
        assertEquals(a.id, resourcesOpened[0].id)
        assertEquals("abcdef0123456789abcdef0123456789",
            resourcesOpened[0].cfAccountId)
        assertNull(opened)
    }

    @Test
    fun loginBadgesRenderAllStates() {
        // Card final: 已登录 / 未登录 chips stay; the 未检测 badge is
        // deleted and an expired login shows exactly one 登录已过期
        // badge (+ 重新登录), never the duplicate 失效需重登 chip.
        gateway.seed("甲", loginState = LoginState.LOGGED_IN)
        val expired = gateway.seed("乙", loginState = LoginState.EXPIRED)
        gateway.seed("丙", loginState = LoginState.LOGGED_OUT)
        gateway.seed("丁", loginState = LoginState.UNKNOWN)
        gateway.seed("戊", loginState = LoginState.LOGIN_PENDING)
        gateway.seed("己", loginState = LoginState.ERROR)
        page.refresh()
        UiTestSupport.layout(page)
        listOf("已登录", "未登录", "登录已过期", "重新登录").forEach {
            assertNotNull(it, UiTestSupport.findText(page, it))
        }
        listOf("未检测", "失效需重登").forEach {
            assertNull(it, UiTestSupport.findText(page, it))
        }
        assertEquals(1, UiTestSupport.texts(page)
            .count { it == "登录已过期" })
        assertNotNull(UiTestSupport.findByTag(page,
            "login-expired-badge-${expired.id}"))
        assertNotNull(UiTestSupport.findByTag(page,
            "relogin-${expired.id}"))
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
    // ---- Slice D: note / open-page (items 6+2 UI) ---------------------

    /** Note-aware scored search mirroring the assumed core contract
     *  (note matches outrank label, which outranks email/id); the page
     *  must render gateway.search order verbatim. */
    private class NoteScoringGateway : AccountGateway {
        private val items = mutableListOf<AccountUi>()
        private var active: String? = null
        override fun accounts(): List<AccountUi> =
            items.sortedBy { it.sortOrder }
        override fun byId(id: String): AccountUi? =
            items.firstOrNull { it.id == id }
        override fun activeAccountId(): String? = active
        override fun add(name: String, colorValue: Int, emailHint: String?,
                         cfAccountId: String?): AccountUi {
            val created = AccountUi(id = "acct-${items.size}", name = name,
                colorValue = colorValue, sortOrder = items.size,
                emailHint = emailHint, cfAccountId = cfAccountId)
            items.add(created)
            return created
        }
        override fun update(account: AccountUi) {
            val i = items.indexOfFirst { it.id == account.id }
            if (i >= 0) items[i] = account
        }
        override fun delete(id: String) { items.removeAll { it.id == id } }
        override fun reorder(orderedIds: List<String>) {
            val byId = items.associateBy { it.id }
            items.clear()
            items.addAll(orderedIds.mapNotNull { byId[it] }
                .mapIndexed { i, a -> a.copy(sortOrder = i) })
        }
        override fun setActive(id: String?) { active = id }
        override fun search(query: String): List<AccountUi> {
            val q = query.trim().lowercase()
            fun score(a: AccountUi): Int {
                val note = a.note?.trim()?.lowercase().orEmpty()
                val name = a.name.lowercase()
                return when {
                    note == q -> 100
                    note.startsWith(q) -> 80
                    note.contains(q) -> 60
                    name.startsWith(q) -> 50
                    name.contains(q) -> 40
                    a.emailHint?.lowercase()?.contains(q) == true -> 20
                    a.cfAccountId?.lowercase()?.contains(q) == true -> 10
                    else -> 0
                }
            }
            return accounts().map { it to score(it) }
                .filter { it.second > 0 }
                .sortedWith(compareByDescending<Pair<AccountUi, Int>> {
                    it.second
                }.thenBy { it.first.sortOrder })
                .map { it.first }
        }
        fun seed(name: String, note: String? = null,
                 emailHint: String? = null): AccountUi =
            add(name, CfTheme.AVATAR_CHOICES[items.size % 8], emailHint, null)
                .also { update(it.copy(note = note)) }
    }

    @Test
    fun noteBecomesCardTitleLabelMovesToSubtitleAvatarFollowsNote() {
        val a = gateway.seed("主标签", emailHint = "main@example.com",
            cfAccountId = "0123456789abcdef0123456789abcdef")
        gateway.update(a.copy(note = "客户备注"))
        gateway.seed("无备注账号", emailHint = "plain@example.com")
        page.refresh()
        UiTestSupport.layout(page)

        // Title = note (displayName); subtitle = label · email · ID.
        assertNotNull(UiTestSupport.findText(page, "客户备注"))
        assertNotNull(UiTestSupport.findText(page,
            "主标签 · main@example.com · ID 0123456789abcdef0123456789abcdef"))
        // Avatar initial comes from the note, not the label.
        assertNotNull(UiTestSupport.findText(page, "客"))
        assertNull(UiTestSupport.findText(page, "主"))
        // No note: label stays the title and is not repeated below.
        assertNotNull(UiTestSupport.findText(page, "无备注账号"))
        assertNotNull(UiTestSupport.findText(page, "plain@example.com"))
    }

    @Test
    fun searchRendersScoredOrderNoteBeforeLabel() {
        val scored = NoteScoringGateway()
        val labelHit = scored.seed("云服务甲")
        val notePrefix = scored.seed("乙账号", note = "云端客户")
        val noteContains = scored.seed("丙账号", note = "我的云")
        scored.seed("丁账号", emailHint = "ding@example.com")
        val scoredPage = AccountListPage(activity, scored,
            paletteProvider = { CfTheme.palette(false) },
            onOpenAccount = {})
        activity.setContentView(scoredPage)
        UiTestSupport.layout(scoredPage)

        val search = UiTestSupport.findByTag(scoredPage,
            AccountListPage.TAG_SEARCH) as EditText
        search.setText("云")
        val cardIds = UiTestSupport.walk(scoredPage)
            .mapNotNull { it.tag as? String }
            .filter { it.startsWith("account-card-") }
            .map { it.removePrefix("account-card-") }
        assertEquals(listOf(notePrefix.id, noteContains.id, labelHit.id),
            cardIds)
        // Note titles render in that order too.
        assertNotNull(UiTestSupport.findText(scoredPage, "云端客户"))
        assertNotNull(UiTestSupport.findText(scoredPage, "我的云"))
    }

    @Test
    fun editSaveNoteCounterCapAndOpenModeLast() {
        val a = gateway.seed("旧标签")
        page.refresh()
        UiTestSupport.layout(page)
        UiTestSupport.findByDescription(page, "更多操作")?.performClick()
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "重命名 / 编辑"))

        val root = UiTestSupport.dialogRoot()
        val note = UiTestSupport.findByTag(root, AccountListPage.TAG_NOTE)
            as EditText
        val counter = UiTestSupport.findByTag(root,
            AccountListPage.TAG_NOTE_COUNTER)
        assertNotNull(counter)
        // Multiline note is capped at 200 chars with a live counter.
        note.setText("备".repeat(250))
        assertEquals(200, note.text.length)
        assertNotNull(UiTestSupport.findText(root, "200/200"))
        note.setText("新备注\n第二行")
        assertNotNull(UiTestSupport.findText(root, "7/200"))

        // Custom URL field stays disabled until 自定义 is selected.
        val url = UiTestSupport.findByTag(root,
            AccountListPage.TAG_CUSTOM_URL) as EditText
        assertFalse(url.isEnabled)
        UiTestSupport.findByTag(root, "segment-1")?.performClick()
        assertFalse(url.isEnabled)

        assertTrue(UiTestSupport.clickText(root, "保存"))
        val saved = gateway.byId(a.id)!!
        assertEquals("新备注\n第二行", saved.note)
        assertEquals(OpenMode.LAST, saved.openMode)
        assertNull(saved.customOpenUrl)
        assertNotNull(UiTestSupport.findText(page, "新备注\n第二行"))
        assertNotNull(UiTestSupport.findText(page, "旧标签"))
    }

    @Test
    fun menuOpenPageInvalidCustomBlockedRedThenValidSaves() {
        val a = gateway.seed("页面账号")
        page.refresh()
        UiTestSupport.layout(page)
        UiTestSupport.findByDescription(page, "更多操作")?.performClick()
        val sheet = UiTestSupport.dialogRoot()
        assertNotNull(UiTestSupport.findText(sheet, "打开页面"))
        assertTrue(UiTestSupport.clickText(sheet, "打开页面"))

        val root = UiTestSupport.dialogRoot()
        assertNotNull(UiTestSupport.findText(root, "打开页面"))
        val url = UiTestSupport.findByTag(root,
            AccountListPage.TAG_CUSTOM_URL) as EditText
        assertFalse(url.isEnabled)
        UiTestSupport.findByTag(root, "segment-2")?.performClick()
        assertTrue(url.isEnabled)

        // Realtime red validation for a non-Cloudflare host…
        url.setText("https://evil.example.com/")
        val error = UiTestSupport.findByTag(root,
            AccountListPage.TAG_CUSTOM_URL_ERROR)
            as android.widget.TextView
        assertEquals(View.VISIBLE, error.visibility)
        assertEquals("仅支持 https://*.cloudflare.com 地址",
            error.text.toString())
        assertEquals(CfTheme.palette(false).error, error.currentTextColor)
        // …and for plain http on a Cloudflare host.
        url.setText("http://dash.cloudflare.com/")
        assertEquals(View.VISIBLE, error.visibility)

        // Save is blocked: dialog stays, record untouched.
        assertTrue(UiTestSupport.clickText(root, "保存"))
        assertTrue(UiTestSupport.latestDialog()!!.isShowing)
        assertEquals(OpenMode.HOME, gateway.byId(a.id)!!.openMode)
        assertNull(gateway.byId(a.id)!!.customOpenUrl)

        url.setText("https://dash.cloudflare.com/abc123")
        assertEquals(View.GONE, error.visibility)
        assertTrue(UiTestSupport.clickText(root, "保存"))
        val saved = gateway.byId(a.id)!!
        assertEquals(OpenMode.CUSTOM, saved.openMode)
        assertEquals("https://dash.cloudflare.com/abc123",
            saved.customOpenUrl)
        assertNotNull(UiTestSupport.findText(decor(), "已保存打开页面设置"))
    }

    @Test
    fun addAccountPersistsNoteAndCustomOpenUrl() {
        assertTrue(UiTestSupport.clickText(page, "添加账号"))
        val root = UiTestSupport.dialogRoot()
        dialogFields()[0].setText("新账号标签")
        (UiTestSupport.findByTag(root, AccountListPage.TAG_NOTE)
            as EditText).setText("添加备注")
        UiTestSupport.findByTag(root, "segment-2")?.performClick()
        (UiTestSupport.findByTag(root, AccountListPage.TAG_CUSTOM_URL)
            as EditText).setText("https://dash.cloudflare.com/")
        assertTrue(UiTestSupport.clickText(root, "添加"))

        assertEquals(1, gateway.accounts().size)
        val created = gateway.accounts()[0]
        assertEquals("添加备注", created.note)
        assertEquals(OpenMode.CUSTOM, created.openMode)
        assertEquals("https://dash.cloudflare.com/", created.customOpenUrl)
        assertNotNull(UiTestSupport.findText(page, "添加备注"))
        assertNotNull(UiTestSupport.findText(page, "新账号标签"))
    }

}
