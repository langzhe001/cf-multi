package io.github.cfmulti.cf_multi.ui

import android.app.Activity
import android.graphics.Color
import android.os.Build
import android.os.Looper
import android.view.View
import android.widget.TextView
import io.github.cfmulti.cf_multi.core.LoginState
import io.github.cfmulti.cf_multi.core.QuotaHealth
import io.github.cfmulti.cf_multi.core.QuotaMetric
import io.github.cfmulti.cf_multi.core.QuotaSummary
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * Card final layout contract (Slice A): avatar top-left on the name
 * row, health dot immediately after the name, note/ID sub-row, right
 * resources/switch/more icon row, no 未检测 badge, no 当前 word, no
 * blue vertical bar (selected = blue border + subtle glow), Workers
 * bar full width with bare remaining percent and the five metric dots
 * right-aligned on the same row, expired = exactly one 登录已过期
 * badge + 重新登录 with no duplicate status chip, and no data = no
 * quota layout at all. Group sections / sort-by-usage / reorder drag
 * stay covered by Phase1AccountListTest + UiAccountListTest; this
 * file pins the card geometry and badge rules in both themes.
 * Not run locally (no Android toolchain); CI runs Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
class CardFinalLayoutTest {

    private class CardGateway : AccountGateway {
        private val items = mutableListOf<AccountUi>()
        private var active: String? = null
        private var counter = 0
        var summaries: Map<String, QuotaSummary?> = emptyMap()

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
                    (it.emailHint?.lowercase()?.contains(q) ?: false) ||
                    (it.cfAccountId?.lowercase()?.contains(q) ?: false)
            }
        }
        override fun quotaSummaries(): Map<String, QuotaSummary?> =
            summaries

        fun seed(name: String,
                 loginState: LoginState = LoginState.UNKNOWN,
                 note: String? = null,
                 emailHint: String? = null,
                 cfAccountId: String? = null): AccountUi =
            add(name, CfTheme.AVATAR_CHOICES[items.size % 8], emailHint,
                cfAccountId).also {
                update(it.copy(loginState = loginState, note = note))
            }
    }

    private lateinit var activity: Activity
    private lateinit var gateway: CardGateway
    private lateinit var page: AccountListPage
    private val opened = mutableListOf<AccountUi>()
    private val relogins = mutableListOf<AccountUi>()
    private var expiredIds: Set<String> = emptySet()

    @Before
    fun setUp() {
        activity = UiTestSupport.activity()
        gateway = CardGateway()
        opened.clear()
        relogins.clear()
        expiredIds = emptySet()
        page = newPage(dark = false)
    }

    private fun newPage(dark: Boolean): AccountListPage {
        val created = AccountListPage(activity, gateway,
            paletteProvider = { CfTheme.palette(dark) },
            onOpenAccount = { opened.add(it) },
            loginExpiredIds = { expiredIds },
            onReloginAccount = { relogins.add(it) })
        activity.setContentView(created)
        UiTestSupport.layout(created)
        return created
    }

    private fun refresh() {
        page.refresh()
        UiTestSupport.layout(page)
    }

    private fun decor(): View = activity.window.decorView

    private fun card(id: String): View =
        UiTestSupport.findByTag(page, "account-card-$id")!!

    private fun tagged(id: String, prefix: String): View? =
        UiTestSupport.findByTag(page, "$prefix-$id")

    private fun dp(value: Int): Int = CfTheme.dp(activity, value)

    // Absolute position inside the laid-out page (parent offsets
    // accumulated), so geometry asserts compare real placement.
    private fun absLeft(view: View): Int {
        var x = view.left
        var parent = view.parent as? View
        while (parent != null) {
            x += parent.left
            parent = parent.parent as? View
        }
        return x
    }

    private fun absTop(view: View): Int {
        var y = view.top
        var parent = view.parent as? View
        while (parent != null) {
            y += parent.top
            parent = parent.parent as? View
        }
        return y
    }

    private fun absRight(view: View): Int = absLeft(view) + view.width
    private fun absBottom(view: View): Int = absTop(view) + view.height
    private fun centerY(view: View): Int = absTop(view) + view.height / 2

    private fun metric(name: String, used: Long, limit: Long,
                       percent: Double,
                       health: QuotaHealth = QuotaHealth.GREEN,
                       bytes: Boolean = false): QuotaMetric =
        QuotaMetric(name = name, used = used, limit = limit,
            percent = percent, health = health, bytes = bytes)

    private fun workersSummary(
        dots: List<QuotaMetric> = emptyList(),
    ): QuotaSummary = QuotaSummary(
        fetchedAtMillis = System.currentTimeMillis() - 5 * 60_000L,
        workers = metric("Workers", 18_000, 100_000, 18.0),
        dots = dots, worstPercent = 18.0, health = QuotaHealth.GREEN)

    private fun fiveDots(): List<QuotaMetric> = listOf(
        metric("KV 读", 12_345, 100_000, 12.0),
        metric("KV 写", 1_000, 1_000, 100.0, QuotaHealth.RED),
        metric("D1 读", 500_000, 5_000_000, 10.0),
        metric("D1 写", 80_000, 100_000, 80.0, QuotaHealth.YELLOW),
        metric("R2 存储", 150_000_000, 1_000_000_000, 15.0,
            bytes = true),
    )

    @Test
    fun avatarNameHealthDotSameTopRowDotFollowsNameSubRowBelow() {
        val a = gateway.seed("主标签", loginState = LoginState.LOGGED_IN,
            note = "客户备注", emailHint = "main@example.com",
            cfAccountId = "0123456789abcdef0123456789abcdef")
        gateway.summaries = mapOf(a.id to workersSummary(fiveDots()))
        refresh()

        val avatar = tagged(a.id, "account-avatar")!!
        val name = tagged(a.id, "account-name") as TextView
        val dot = tagged(a.id, "quota-dot")!!
        val subtitle = tagged(a.id, "account-subtitle") as TextView
        val actions = tagged(a.id, "account-actions")!!
        val cardView = card(a.id)

        assertEquals("客户备注", name.text.toString())
        assertEquals(
            "主标签 · main@example.com · ID 0123456789abcdef0123456789abcdef",
            subtitle.text.toString())
        // Avatar top-left, same row as the name.
        assertTrue(absLeft(avatar) < absLeft(name))
        assertEquals(absTop(avatar), absTop(name))
        assertEquals(absTop(cardView) + dp(14), absTop(avatar))
        // Health dot immediately after the name text, not far right.
        val gap = absLeft(dot) - absRight(name)
        assertTrue("dot gap $gap", gap in dp(4)..dp(10))
        assertTrue(absRight(dot) < absLeft(actions))
        assertEquals("额度正常", dot.contentDescription)
        // Sub-row under the name, aligned with it.
        assertEquals(absLeft(name), absLeft(subtitle))
        assertTrue(absTop(subtitle) >= absBottom(name) - 2)
        // Right icon row kept, in order, on the top row.
        assertEquals(absTop(avatar), absTop(actions))
        assertEquals(
            listOf("资源与额度", "快速切换为当前账号", "更多操作"),
            UiTestSupport.walk(actions)
                .mapNotNull { it.contentDescription?.toString() })
        assertEquals(dp(8), absRight(cardView) - absRight(actions))
    }

    @Test
    fun longNameEllipsizesAndHealthDotStaysAfterIt() {
        val a = gateway.seed("很长的账号名称".repeat(12),
            loginState = LoginState.LOGGED_IN)
        gateway.summaries = mapOf(a.id to workersSummary())
        refresh()

        val name = tagged(a.id, "account-name")!!
        val dot = tagged(a.id, "quota-dot")!!
        val actions = tagged(a.id, "account-actions")!!
        assertEquals(dp(10), dot.width)
        assertTrue(absRight(name) < absLeft(dot))
        assertTrue(absRight(dot) <= absLeft(actions))
        assertTrue(name.width < absLeft(actions) - absLeft(name))
    }

    @Test
    fun undetectedStatesRenderNoStatusBadgeAtAll() {
        val unknown = gateway.seed("甲", LoginState.UNKNOWN)
        val pending = gateway.seed("乙", LoginState.LOGIN_PENDING)
        val error = gateway.seed("丙", LoginState.ERROR)
        refresh()

        listOf(unknown, pending, error).forEach { account ->
            assertNull(tagged(account.id, "account-status"))
            assertTrue(UiTestSupport.texts(card(account.id))
                .none { it.contains("未检测") })
            // No summary either: no quota layout on these cards.
            assertNull(tagged(account.id, "quota-area"))
            assertNull(tagged(account.id, "quota-dot"))
        }
        assertNull(UiTestSupport.findText(page, "未检测"))
    }

    @Test
    fun selectedCardGlowNoCurrentWordNoVerticalBarBothThemes() {
        val a = gateway.seed("账号甲", LoginState.LOGGED_IN)
        val b = gateway.seed("账号乙", LoginState.LOGGED_IN)
        gateway.setActive(b.id)

        listOf(false, true).forEach { dark ->
            page = newPage(dark)
            refresh()
            val palette = CfTheme.palette(dark)
            val selected = card(b.id)
            val plain = card(a.id)

            // No 当前 word anywhere on either card.
            assertTrue(UiTestSupport.texts(selected)
                .none { it == "当前" })
            assertTrue(UiTestSupport.texts(plain).none { it == "当前" })
            // Selected: blue border + subtle primary-tinted glow.
            assertTrue(selected.isSelected)
            assertFalse(plain.isSelected)
            assertEquals(dp(6).toFloat(), selected.elevation, 0.01f)
            assertEquals(0f, plain.elevation, 0.01f)
            if (Build.VERSION.SDK_INT >= 28) {
                // Robolectric may not retain shadow colors (0).
                assertTrue(selected.outlineSpotShadowColor == 0 ||
                    selected.outlineSpotShadowColor ==
                    CfTheme.withAlpha(palette.primary, 0.45f))
                assertTrue(selected.outlineAmbientShadowColor == 0 ||
                    selected.outlineAmbientShadowColor ==
                    CfTheme.withAlpha(palette.primary, 0.35f))
                assertEquals(Color.TRANSPARENT,
                    plain.outlineSpotShadowColor)
            }
            // No blue vertical bar: no accent/vertical tagged view and
            // no narrow-tall bar-shaped view on the selected card.
            val views = UiTestSupport.walk(selected)
            assertTrue(views.none {
                val tag = it.tag as? String ?: ""
                tag.contains("accent") || tag.contains("vertical")
            })
            assertTrue(views.none {
                it.width in 1..dp(6) && it.height >= dp(40)
            })
            // The switch icon still marks the active account.
            assertNotNull(UiTestSupport.findByDescription(
                selected, "已是当前账号"))
        }
    }

    @Test
    fun expiredOnlyOneBadgePlusReloginNoDuplicateChip() {
        val expired = gateway.seed("过期甲", LoginState.EXPIRED)
        // Persisted badge set says expired while core still says
        // logged in: the badge wins, the 已登录 chip must not duplicate.
        val badged = gateway.seed("过期乙", LoginState.LOGGED_IN)
        val loggedOut = gateway.seed("未登丙", LoginState.LOGGED_OUT)
        expiredIds = setOf(badged.id)
        refresh()

        listOf(expired, badged).forEach { account ->
            val texts = UiTestSupport.texts(card(account.id))
            assertEquals(texts.toString(), 1,
                texts.count { it == "登录已过期" })
            assertEquals(1, texts.count { it == "重新登录" })
            assertTrue(texts.none {
                it == "失效需重登" || it == "已登录" || it == "未检测"
            })
            assertNotNull(tagged(account.id, "login-expired-badge"))
            assertNotNull(tagged(account.id, "relogin"))
        }
        // A plain logged-out account keeps only its 未登录 chip.
        val outTexts = UiTestSupport.texts(card(loggedOut.id))
        assertEquals(1, outTexts.count { it == "未登录" })
        assertTrue(outTexts.none { it == "登录已过期" })

        // 重新登录 invokes the relogin callback, never card open.
        assertTrue(tagged(badged.id, "relogin")!!.performClick())
        assertEquals(listOf(badged.id), relogins.map { it.id })
        assertTrue(opened.isEmpty())
    }

    @Test
    fun workersBarFullWidthBarePercentFiveDotsSameRowRightAligned() {
        val a = gateway.seed("账号甲", LoginState.LOGGED_IN)
        gateway.summaries = mapOf(a.id to workersSummary(fiveDots()))
        refresh()

        val avatar = tagged(a.id, "account-avatar")!!
        val header = tagged(a.id, "account-header")!!
        val bar = tagged(a.id, "quota-bar")!!
        val percent = tagged(a.id, "quota-percent") as TextView
        val dots = tagged(a.id, "quota-dots")!!
        val cardView = card(a.id)

        // Bare remaining percent, no 剩余 wording, no metric labels.
        assertEquals("82%", percent.text.toString())
        assertTrue(UiTestSupport.texts(cardView)
            .none { it.contains("剩余") })
        // Five small dots, in builder order.
        assertEquals(5, (0 until 5).count {
            UiTestSupport.findByTag(page,
                "quota-dotitem-${a.id}-$it") != null
        })
        // Same row: bar, percent and dots share a centre line, below
        // the header, in that order.
        assertTrue(absTop(bar) >= absBottom(header))
        assertTrue(kotlin.math.abs(centerY(bar) - centerY(percent)) <= dp(4))
        assertTrue(kotlin.math.abs(centerY(bar) - centerY(dots)) <= dp(4))
        assertTrue(absRight(bar) < absLeft(percent))
        assertTrue(absRight(percent) < absLeft(dots))
        // Bar spans the full card content width (starts under the
        // avatar's left edge, flexes wider than the percent) and the
        // dots are right-aligned at the card's content edge.
        assertEquals(absLeft(avatar), absLeft(bar))
        assertTrue(bar.width > percent.width)
        assertEquals(dp(8), absRight(cardView) - absRight(dots))

        // Dot tap snacks its detail, opens nothing, and does not
        // trigger the quota row's temporary detail.
        UiTestSupport.findByTag(page, "quota-dotitem-${a.id}-0")
            ?.performClick()
        assertTrue(opened.isEmpty())
        assertEquals("82%", percent.text.toString())
        assertNotNull(UiTestSupport.findText(decor(),
            "KV 读 已用 12,345 / 100,000（12%）"))

        // Quota row tap swaps the percent to the temporary detail
        // and reverts; it never opens the account.
        assertTrue(tagged(a.id, "quota-area")!!.performClick())
        assertTrue(opened.isEmpty())
        assertEquals("82,000 · 5分钟前", percent.text.toString())
        shadowOf(Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS)
        assertEquals("82%", percent.text.toString())

        // Card tap still opens.
        assertTrue(cardView.performClick())
        assertEquals(listOf(a.id), opened.map { it.id })
    }

    @Test
    fun noDataNoQuotaLayoutAndDotsOnlyRightAlignedWithoutBar() {
        val noData = gateway.seed("无数据", LoginState.LOGGED_IN)
        val dotsOnly = gateway.seed("仅圆点", LoginState.LOGGED_IN)
        gateway.summaries = mapOf(dotsOnly.id to QuotaSummary(
            fetchedAtMillis = System.currentTimeMillis(),
            workers = null,
            dots = listOf(
                metric("KV 读", 90_000, 100_000, 90.0,
                    QuotaHealth.YELLOW),
                metric("R2 存储", 10, 100, 10.0, bytes = true),
            ),
            worstPercent = 90.0, health = QuotaHealth.YELLOW))
        refresh()

        // No data = no quota layout at all.
        assertNull(tagged(noData.id, "quota-area"))
        assertNull(tagged(noData.id, "quota-bar"))
        assertNull(tagged(noData.id, "quota-percent"))
        assertNull(tagged(noData.id, "quota-dots"))
        assertNull(tagged(noData.id, "quota-dot"))

        // Dots-only: no invented bar/percent, dots right-aligned,
        // health dot still follows the name.
        assertNull(tagged(dotsOnly.id, "quota-bar"))
        assertNull(tagged(dotsOnly.id, "quota-percent"))
        assertNotNull(tagged(dotsOnly.id, "quota-dot"))
        val dots = tagged(dotsOnly.id, "quota-dots")!!
        assertEquals(dp(8), absRight(card(dotsOnly.id)) - absRight(dots))
        UiTestSupport.findByTag(page, "quota-dotitem-${dotsOnly.id}-0")
            ?.performClick()
        assertTrue(opened.isEmpty())
        assertNotNull(UiTestSupport.findText(decor(),
            "KV 读 已用 90,000 / 100,000（90%）"))
    }

    @Test
    fun reorderModeHidesQuotaAndExpiredBadgeKeepsDragControls() {
        val a = gateway.seed("账号甲", LoginState.EXPIRED)
        gateway.seed("账号乙", LoginState.LOGGED_IN)
        gateway.summaries = mapOf(a.id to workersSummary(fiveDots()))
        refresh()
        assertNotNull(tagged(a.id, "quota-area"))
        assertNotNull(tagged(a.id, "login-expired-badge"))

        UiTestSupport.findByDescription(page, "调整顺序")?.performClick()
        UiTestSupport.layout(page)
        assertNull(tagged(a.id, "quota-area"))
        assertNull(tagged(a.id, "quota-dot"))
        assertNull(tagged(a.id, "login-expired-badge"))
        assertNull(tagged(a.id, "relogin"))
        assertTrue(UiTestSupport.texts(card(a.id)).none {
            it == "当前" || it == "未检测" || it == "失效需重登"
        })
        // Drag affordances intact on the card's right row.
        assertNotNull(UiTestSupport.findByTag(page, "drag-handle-0"))
        assertEquals(2,
            UiTestSupport.findAllByDescription(page, "上移").size)
        assertEquals(2,
            UiTestSupport.findAllByDescription(page, "下移").size)
        assertNotNull(tagged(a.id, "account-avatar"))
        assertNotNull(tagged(a.id, "account-name"))

        UiTestSupport.findByDescription(page, "完成排序")?.performClick()
        UiTestSupport.layout(page)
        assertNotNull(tagged(a.id, "quota-area"))
        assertNotNull(tagged(a.id, "login-expired-badge"))
    }
}
