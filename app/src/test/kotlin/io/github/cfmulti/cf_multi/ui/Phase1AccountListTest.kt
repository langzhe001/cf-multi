package io.github.cfmulti.cf_multi.ui

import android.app.Activity
import android.os.Looper
import android.view.View
import android.widget.EditText
import android.widget.TextView
import io.github.cfmulti.cf_multi.core.QuotaHealth
import io.github.cfmulti.cf_multi.core.QuotaMetric
import io.github.cfmulti.cf_multi.core.QuotaSummary
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * Phase 1 account list: card quota summary, sort-by-usage toggle,
 * group sections. Core summary types are slice A's contract
 * (core/QuotaSummary.kt): remaining / remainingPercent are computed
 * from used/limit/percent; sortByUsage orders highest worst-percent
 * first with no-summary accounts last. Not run locally (no Android
 * toolchain); CI runs Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
class Phase1AccountListTest {

    /** Gateway fake with the Phase 1 surface overridden. */
    private class Phase1Gateway : AccountGateway {
        private val items = mutableListOf<AccountUi>()
        private var active: String? = null
        private var counter = 0
        var summaries: Map<String, QuotaSummary?> = emptyMap()
        var sortUsage: Boolean = false
        var collapsed: Set<String> = emptySet()
        val refreshedGroups = mutableListOf<List<String>>()

        override fun accounts(): List<AccountUi> =
            items.sortedBy { it.sortOrder }
        override fun byId(id: String): AccountUi? =
            items.firstOrNull { it.id == id }
        override fun activeAccountId(): String? = active
        override fun add(name: String, colorValue: Int,
                         emailHint: String?,
                         cfAccountId: String?): AccountUi {
            val created = AccountUi(
                id = "acct-${counter++}", name = name.trim(),
                colorValue = colorValue, sortOrder = items.size,
                emailHint = emailHint?.trim()?.ifEmpty { null },
                cfAccountId = cfAccountId?.trim()?.ifEmpty { null })
            items.add(created)
            return created
        }
        override fun update(account: AccountUi) {
            val i = items.indexOfFirst { it.id == account.id }
            if (i >= 0) items[i] = account
        }
        override fun delete(id: String) {
            items.removeAll { it.id == id }
            if (active == id) active = null
        }
        override fun reorder(orderedIds: List<String>) {
            val byId = items.associateBy { it.id }
            val next = orderedIds.mapNotNull { byId[it] }
            items.clear()
            items.addAll(next.mapIndexed { i, a ->
                a.copy(sortOrder = i) })
        }
        override fun setActive(id: String?) { active = id }
        override fun search(query: String): List<AccountUi> {
            val q = query.trim().lowercase()
            if (q.isEmpty()) return accounts()
            return accounts().filter {
                it.name.lowercase().contains(q) ||
                    (it.note?.lowercase()?.contains(q) ?: false) ||
                    (it.group?.lowercase()?.contains(q) ?: false) ||
                    (it.emailHint?.lowercase()?.contains(q) ?: false) ||
                    (it.cfAccountId?.lowercase()?.contains(q) ?: false)
            }
        }
        override fun quotaSummaries(): Map<String, QuotaSummary?> =
            summaries
        override fun sortByUsage(): Boolean = sortUsage
        override fun setSortByUsage(v: Boolean) { sortUsage = v }
        override fun collapsedGroups(): Set<String> = collapsed
        override fun setCollapsedGroups(groups: Set<String>) {
            collapsed = groups
        }
        override fun refreshGroup(accountIds: List<String>) {
            refreshedGroups.add(accountIds)
        }

        fun seed(name: String, group: String? = null): AccountUi =
            add(name, CfTheme.AVATAR_CHOICES[items.size % 8], null, null)
                .also { update(it.copy(group = group)) }
    }

    private lateinit var activity: Activity
    private lateinit var gateway: Phase1Gateway
    private lateinit var page: AccountListPage
    private var opened: AccountUi? = null

    @Before
    fun setUp() {
        activity = UiTestSupport.activity()
        gateway = Phase1Gateway()
        opened = null
        page = AccountListPage(activity, gateway,
            paletteProvider = { CfTheme.palette(false) },
            onOpenAccount = { opened = it })
        activity.setContentView(page)
        UiTestSupport.layout(page)
    }

    private fun decor(): View = activity.window.decorView

    private fun metric(name: String, used: Long, limit: Long,
                       percent: Double, health: QuotaHealth,
                       bytes: Boolean = false): QuotaMetric =
        QuotaMetric(name = name, used = used, limit = limit,
            percent = percent, health = health, bytes = bytes)

    private fun summary(workers: QuotaMetric,
                        dots: List<QuotaMetric> = emptyList(),
                        health: QuotaHealth = workers.health,
                        fetchedAt: Long = System.currentTimeMillis() -
                            5 * 60_000L): QuotaSummary =
        QuotaSummary(fetchedAtMillis = fetchedAt, workers = workers,
            dots = dots, worstPercent = workers.percent, health = health)

    private fun cardIds(): List<String> = UiTestSupport.walk(page)
        .mapNotNull { it.tag as? String }
        .filter { it.startsWith("account-card-") }
        .map { it.removePrefix("account-card-") }

    private fun headerTags(): List<String> = UiTestSupport.walk(page)
        .mapNotNull { it.tag as? String }
        .filter { it.startsWith("group-header-") }

    @Test
    fun quotaCardRendersDotBarPercentDotsWithoutRemainingWord() {
        val a = gateway.seed("账号甲")
        val b = gateway.seed("账号乙")
        gateway.summaries = mapOf(a.id to summary(
            workers = metric("Workers", 18_000, 100_000, 18.0,
                QuotaHealth.GREEN),
            dots = listOf(
                metric("KV 读", 12_345, 100_000, 12.0, QuotaHealth.GREEN),
                metric("KV 存储", 150_000_000, 1_000_000_000, 15.0,
                    QuotaHealth.YELLOW, bytes = true),
            )))
        page.refresh()
        UiTestSupport.layout(page)

        val dot = UiTestSupport.findByTag(page, "quota-dot-${a.id}")
        assertNotNull(dot)
        assertEquals("额度正常", dot!!.contentDescription)
        assertNotNull(UiTestSupport.findByTag(page, "quota-bar-${a.id}"))
        val percent = UiTestSupport.findByTag(page,
            "quota-percent-${a.id}") as TextView
        assertEquals("82%", percent.text.toString())
        assertNotNull(UiTestSupport.findByTag(page, "quota-dots-${a.id}"))
        assertNotNull(UiTestSupport.findByTag(page,
            "quota-dotitem-${a.id}-0"))
        assertNotNull(UiTestSupport.findByTag(page,
            "quota-dotitem-${a.id}-1"))
        // No 剩余 wording and no visible metric labels anywhere.
        assertTrue(UiTestSupport.texts(page)
            .none { it.contains("剩余") })
        assertNull(UiTestSupport.findText(page, "KV 读"))
        assertNull(UiTestSupport.findText(page, "KV 存储"))

        // No summary = no quota views at all for that card.
        assertNull(UiTestSupport.findByTag(page, "quota-dot-${b.id}"))
        assertNull(UiTestSupport.findByTag(page, "quota-bar-${b.id}"))
        assertNull(UiTestSupport.findByTag(page,
            "quota-percent-${b.id}"))
        assertNull(UiTestSupport.findByTag(page, "quota-dots-${b.id}"))
    }

    @Test
    fun quotaTapSwapsPercentToRemainingAndTimeThenReverts() {
        val a = gateway.seed("账号甲")
        gateway.summaries = mapOf(a.id to summary(
            workers = metric("Workers", 18_000, 100_000, 18.0,
                QuotaHealth.GREEN)))
        page.refresh()
        UiTestSupport.layout(page)

        val area = UiTestSupport.findByTag(page, "quota-area-${a.id}")
        assertNotNull(area)
        assertTrue(area!!.performClick())
        // Tap must not open the account.
        assertNull(opened)
        val percent = UiTestSupport.findByTag(page,
            "quota-percent-${a.id}") as TextView
        assertEquals("82,000 · 5分钟前", percent.text.toString())

        shadowOf(Looper.getMainLooper())
            .idleFor(3, TimeUnit.SECONDS)
        assertEquals("82%", percent.text.toString())
    }

    @Test
    fun dotTapSnacksMetricDetailWithoutOpening() {
        val a = gateway.seed("账号甲")
        gateway.summaries = mapOf(a.id to summary(
            workers = metric("Workers", 18_000, 100_000, 18.0,
                QuotaHealth.GREEN),
            dots = listOf(
                metric("KV 读", 12_345, 100_000, 12.0, QuotaHealth.GREEN),
                metric("KV 存储", 150_000_000, 1_000_000_000, 15.0,
                    QuotaHealth.YELLOW, bytes = true),
            )))
        page.refresh()
        UiTestSupport.layout(page)

        UiTestSupport.findByTag(page, "quota-dotitem-${a.id}-0")
            ?.performClick()
        assertNull(opened)
        assertNotNull(UiTestSupport.findText(decor(),
            "KV 读 已用 12,345 / 100,000（12%）"))

        UiTestSupport.findByTag(page, "quota-dotitem-${a.id}-1")
            ?.performClick()
        assertNull(opened)
        assertNotNull(UiTestSupport.findText(decor(),
            "KV 存储 已用 150 MB / 1 GB（15%）"))
    }

    @Test
    fun groupSectionsCollapseRefreshAndSearchForcesExpanded() {
        val a = gateway.seed("甲", group = "客户组")
        val b = gateway.seed("乙", group = "客户组")
        val c = gateway.seed("丙", group = "个人组")
        val d = gateway.seed("丁")
        page.refresh()
        UiTestSupport.layout(page)

        // Named groups in first-appearance order, ungrouped last.
        assertEquals(listOf("group-header-客户组", "group-header-个人组",
            "group-header-未分组"), headerTags())
        assertEquals(listOf(a.id, b.id, c.id, d.id), cardIds())
        assertNotNull(UiTestSupport.findText(page, "2"))

        // Refresh one group: gateway gets exactly its account ids.
        UiTestSupport.findByTag(page, "group-refresh-个人组")
            ?.performClick()
        assertEquals(listOf(listOf(c.id)), gateway.refreshedGroups)
        assertNotNull(UiTestSupport.findText(decor(),
            "正在刷新「个人组」分组"))
        UiTestSupport.findByTag(page, "group-refresh-未分组")
            ?.performClick()
        assertEquals(listOf(d.id), gateway.refreshedGroups.last())
        assertNotNull(UiTestSupport.findTextContaining(decor(),
            "正在刷新未分组账号"))

        // Collapse persists and hides the section's cards.
        UiTestSupport.findByTag(page, "group-header-客户组")
            ?.performClick()
        assertEquals(setOf("客户组"), gateway.collapsed)
        assertEquals(listOf(c.id, d.id), cardIds())

        // Searching forces the collapsed section expanded (group is
        // part of search), clearing restores the collapse.
        val search = UiTestSupport.findByTag(page,
            AccountListPage.TAG_SEARCH) as EditText
        assertTrue(search.hint.toString().contains("分组"))
        search.setText("客户组")
        assertEquals(listOf(a.id, b.id), cardIds())
        search.setText("")
        assertEquals(listOf(c.id, d.id), cardIds())

        // Expand again.
        UiTestSupport.findByTag(page, "group-header-客户组")
            ?.performClick()
        assertTrue(gateway.collapsed.isEmpty())
        assertEquals(listOf(a.id, b.id, c.id, d.id), cardIds())

        // The ungrouped section collapses too, under the sentinel
        // key core normalization will not drop.
        UiTestSupport.findByTag(page, "group-header-未分组")
            ?.performClick()
        assertEquals(setOf(AccountListPage.UNGROUPED_KEY),
            gateway.collapsed)
        assertEquals(listOf(a.id, b.id, c.id), cardIds())
        UiTestSupport.findByTag(page, "group-header-未分组")
            ?.performClick()
        assertEquals(listOf(a.id, b.id, c.id, d.id), cardIds())
    }

    @Test
    fun noGroupsFlatListWithoutHeaders() {
        val a = gateway.seed("甲")
        val b = gateway.seed("乙")
        page.refresh()
        UiTestSupport.layout(page)
        assertTrue(headerTags().isEmpty())
        assertEquals(listOf(a.id, b.id), cardIds())
    }

    @Test
    fun sortByUsageToggleOrdersAndDisablesReorder() {
        val a = gateway.seed("甲")
        val b = gateway.seed("乙")
        val c = gateway.seed("丙")
        gateway.summaries = mapOf(
            a.id to summary(metric("Workers", 10_000, 100_000, 10.0,
                QuotaHealth.GREEN)),
            b.id to summary(metric("Workers", 95_000, 100_000, 95.0,
                QuotaHealth.RED)),
        )
        page.refresh()
        UiTestSupport.layout(page)
        assertEquals(listOf(a.id, b.id, c.id), cardIds())
        assertNotNull(UiTestSupport.findByDescription(page, "调整顺序"))

        val toggle = UiTestSupport.findByTag(page,
            AccountListPage.TAG_SORT_USAGE)
        assertNotNull(toggle)
        assertTrue(toggle!!.performClick())
        assertTrue(gateway.sortUsage)
        // Highest usage first, no-summary last; manual order stored
        // in the gateway is untouched.
        assertEquals(listOf(b.id, a.id, c.id), cardIds())
        assertEquals(listOf(a.id, b.id, c.id),
            gateway.accounts().map { it.id })
        // Reorder affordance gone while usage sort is on.
        assertNull(UiTestSupport.findByDescription(page, "调整顺序"))

        // Persisted across refresh, then toggled back to manual.
        page.refresh()
        assertEquals(listOf(b.id, a.id, c.id), cardIds())
        UiTestSupport.findByTag(page, AccountListPage.TAG_SORT_USAGE)
            ?.performClick()
        assertTrue(!gateway.sortUsage)
        assertEquals(listOf(a.id, b.id, c.id), cardIds())
        assertNotNull(UiTestSupport.findByDescription(page, "调整顺序"))
    }

    @Test
    fun reorderModeIsFlatAndHidesQuota() {
        val a = gateway.seed("甲", group = "客户组")
        val b = gateway.seed("乙", group = "客户组")
        gateway.summaries = mapOf(a.id to summary(
            metric("Workers", 18_000, 100_000, 18.0, QuotaHealth.GREEN)))
        page.refresh()
        UiTestSupport.layout(page)
        assertEquals(listOf("group-header-客户组"), headerTags())
        assertNotNull(UiTestSupport.findByTag(page, "quota-dot-${a.id}"))

        UiTestSupport.findByDescription(page, "调整顺序")?.performClick()
        assertTrue(headerTags().isEmpty())
        assertNull(UiTestSupport.findByTag(page, "quota-dot-${a.id}"))
        assertNull(UiTestSupport.findByTag(page, "quota-bar-${a.id}"))
        assertEquals(listOf(a.id, b.id), cardIds())

        UiTestSupport.findByDescription(page, "完成排序")?.performClick()
        assertEquals(listOf("group-header-客户组"), headerTags())
        assertNotNull(UiTestSupport.findByTag(page, "quota-dot-${a.id}"))
    }

    @Test
    fun editGroupFieldChipsCapClearAndAddFlow() {
        val a = gateway.seed("甲", group = "客户组")
        val b = gateway.seed("乙")
        page.refresh()
        UiTestSupport.layout(page)

        // Edit the ungrouped account: empty field, quick-pick chip.
        val menus = UiTestSupport.findAllByDescription(page, "更多操作")
        assertEquals(2, menus.size)
        menus[1].performClick()
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "重命名 / 编辑"))
        var root = UiTestSupport.dialogRoot()
        assertNotNull(UiTestSupport.findText(root, "分组（可选）"))
        var groupField = UiTestSupport.findByTag(root,
            AccountListPage.TAG_GROUP) as EditText
        assertEquals("", groupField.text.toString())
        val chip = UiTestSupport.findByTag(root, "group-chip-客户组")
        assertNotNull(chip)
        assertTrue(chip!!.performClick())
        assertEquals("客户组", groupField.text.toString())
        assertTrue(UiTestSupport.clickText(root, "保存"))
        assertEquals("客户组", gateway.byId(b.id)!!.group)

        // Edit a grouped account: initial value, 40-char cap, clearing
        // the field saves ungrouped (null).
        UiTestSupport.findAllByDescription(page, "更多操作")[0]
            .performClick()
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "重命名 / 编辑"))
        root = UiTestSupport.dialogRoot()
        groupField = UiTestSupport.findByTag(root,
            AccountListPage.TAG_GROUP) as EditText
        assertEquals("客户组", groupField.text.toString())
        groupField.setText("组".repeat(50))
        assertEquals(40, groupField.text.length)
        groupField.setText("   ")
        assertTrue(UiTestSupport.clickText(root, "保存"))
        assertNull(gateway.byId(a.id)!!.group)

        // Add flow persists the group too and the section appears.
        assertTrue(UiTestSupport.clickText(page, "添加账号"))
        root = UiTestSupport.dialogRoot()
        UiTestSupport.walk(root).filterIsInstance<EditText>()[0]
            .setText("新账号")
        (UiTestSupport.findByTag(root, AccountListPage.TAG_GROUP)
            as EditText).setText("新组")
        assertTrue(UiTestSupport.clickText(root, "添加"))
        val created = gateway.accounts().first { it.name == "新账号" }
        assertEquals("新组", created.group)
        assertTrue(headerTags().contains("group-header-新组"))
    }
}
