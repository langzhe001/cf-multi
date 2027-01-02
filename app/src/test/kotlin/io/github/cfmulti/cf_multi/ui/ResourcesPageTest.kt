package io.github.cfmulti.cf_multi.ui

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.view.View
import android.widget.EditText
import android.widget.ScrollView
import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.InMemoryKvStore
import io.github.cfmulti.cf_multi.core.LoginState
import io.github.cfmulti.cf_multi.core.ResourceDnsRecord
import io.github.cfmulti.cf_multi.core.ResourceSection
import io.github.cfmulti.cf_multi.core.ResourceWorkerScript
import io.github.cfmulti.cf_multi.core.ResourceZone
import io.github.cfmulti.cf_multi.core.ResourcesSnapshot
import io.github.cfmulti.cf_multi.core.ResourcesStore
import io.github.cfmulti.cf_multi.core.StoredCredentialKind
import io.github.cfmulti.cf_multi.importing.AccountUsage
import io.github.cfmulti.cf_multi.importing.UsageLine
import io.github.cfmulti.cf_multi.importing.UsageSection
import io.github.cfmulti.cf_multi.importing.UsageWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper

/**
 * Robolectric coverage for the v0.7.0 resources page rewrite:
 * account card （备注最高权重 / ID 复制与填写即时刷新）, Token collapsed
 * by default + in-place expand + delete status, Zones accordion
 * expanding only its own DNS with scroll preserved, in-page account
 * switch, and the quota dashboard hero (remaining / status / trend
 * absent / 7d no-percent). Usage is injected via the page's test
 * seam; snapshot/token state goes through a real [ResourcesStore]
 * over [InMemoryKvStore], so async loads are awaited, not faked.
 */
@RunWith(RobolectricTestRunner::class)
class ResourcesPageTest {

    private fun account(
        id: String,
        label: String = id,
        note: String? = null,
        email: String? = null,
        cfId: String? = null,
        loginState: LoginState = LoginState.UNKNOWN,
    ) = Account(
        id = id, label = label, note = note, email = email,
        cloudflareAccountId = cfId, loginState = loginState,
        createdAtMillis = 1, updatedAtMillis = 1,
    )

    private fun page(
        activity: Activity,
        acct: Account,
        store: ResourcesStore = ResourcesStore(InMemoryKvStore()),
        accounts: List<Account> = listOf(acct),
        provider: (String) -> Account? = { id ->
            accounts.firstOrNull { it.id == id }
        },
        onSaveCfAccountId: (String, String?) -> Unit = { _, _ -> },
    ): ResourcesPage {
        val page = ResourcesPage(
            activity = activity, account = acct, store = store,
            paletteProvider = { CfTheme.palette(false) },
            accountsProvider = { accounts },
            accountProvider = provider,
            onSaveCfAccountId = onSaveCfAccountId,
        )
        activity.setContentView(page)
        UiTestSupport.layout(page)
        return page
    }

    /** Pump the main looper until [condition] holds (async loads). */
    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            if (condition()) return
            Thread.sleep(20)
        }
        fail("timed out waiting for: $what")
    }

    private fun joinedTexts(root: View): String =
        UiTestSupport.texts(root).joinToString("\n")

    @Test
    fun accountCardNoteHighestWeightAndIdCopy() {
        val activity = UiTestSupport.activity()
        val cfId = "0123456789abcdef0123456789abcdef"
        val acct = account(
            "a", label = "label-a", note = "主账号备注",
            email = "a@example.com", cfId = cfId,
            loginState = LoginState.LOGGED_IN,
        )
        val page = page(activity, acct)
        try {
            val note = UiTestSupport.findText(page, "主账号备注")
            assertNotNull("note shown", note)
            // 20sp is the highest-weight text on the account card.
            assertEquals(20f, note!!.textSize /
                activity.resources.displayMetrics.scaledDensity, 0.6f)
            assertNotNull(UiTestSupport.findText(page, "label-a"))
            assertNotNull(UiTestSupport.findText(page, "a@example.com"))
            assertTrue(joinedTexts(page).contains("ID $cfId"))
            assertTrue(joinedTexts(page).contains("已登录"))
            assertTrue(joinedTexts(page).contains("资源与额度"))

            val idLine = UiTestSupport.findByDescription(page, "复制 Account ID")
            assertNotNull(idLine)
            assertTrue(idLine!!.performClick())
            val clipboard = activity.getSystemService(
                Context.CLIPBOARD_SERVICE,
            ) as ClipboardManager
            assertEquals(
                cfId,
                clipboard.primaryClip?.getItemAt(0)?.text?.toString(),
            )
        } finally {
            page.destroy()
        }
    }

    @Test
    fun tokenCollapsedByDefaultExpandAndDeleteStatus() {
        val activity = UiTestSupport.activity()
        val store = ResourcesStore(InMemoryKvStore())
        store.saveToken(
            "a", StoredCredentialKind.API_TOKEN,
            "scoped-read-only-token-a1b2", optIn = true,
        )
        val page = page(
            activity,
            account("a", cfId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"),
            store = store,
        )
        try {
            waitFor("saved token status") {
                joinedTexts(page).contains("已保存 ····a1b2")
            }
            // Collapsed by default: content exists but is not shown,
            // and the full token is never rendered.
            val pull = UiTestSupport.findText(page, "拉取资源")
            assertNotNull(pull)
            assertFalse("token content collapsed", pull!!.isShown)
            assertFalse(joinedTexts(page).contains("scoped-read-only-token"))

            val header = UiTestSupport.findByDescription(page, "API Token 状态")
            assertNotNull(header)
            assertTrue(header!!.performClick())
            UiTestSupport.layout(page)
            assertTrue("token content expanded in place", pull.isShown)
            assertNotNull(
                UiTestSupport.findText(page, "删除已保存的 Token"),
            )

            assertTrue(
                UiTestSupport.clickText(page, "删除已保存的 Token"),
            )
            waitFor("token status flips to 未保存") {
                joinedTexts(page).contains("未保存") &&
                    !joinedTexts(page).contains("已保存 ····a1b2")
            }
        } finally {
            page.destroy()
        }
    }

    @Test
    fun cfIdSaveRefreshesCardImmediately() {
        val activity = UiTestSupport.activity()
        // Mutable provider stands in for the host store: the page
        // must live-re-read it after onSaveCfAccountId, no restart.
        val records = mutableMapOf(
            "a" to account("a", note = "主账号备注", cfId = null),
        )
        var saved: Pair<String, String?>? = null
        val page = page(
            activity, records.getValue("a"),
            accounts = records.values.toList(),
            provider = { records[it] },
            onSaveCfAccountId = { id, cfId ->
                saved = id to cfId
                records[id] = records.getValue(id)
                    .copy(cloudflareAccountId = cfId)
            },
        )
        try {
            assertTrue(joinedTexts(page).contains("ID 未填写 — 点此填写"))
            assertTrue(
                UiTestSupport.clickText(page, "ID 未填写 — 点此填写"),
            )
            ShadowLooper.idleMainLooper()
            val dialog = UiTestSupport.dialogRoot()
            val input = UiTestSupport.walk(dialog)
                .filterIsInstance<EditText>().firstOrNull()
            assertNotNull("cf id input in dialog", input)
            val newId = "fedcba9876543210fedcba9876543210"
            input!!.setText(newId)
            assertTrue(UiTestSupport.clickText(dialog, "保存"))
            ShadowLooper.idleMainLooper()
            assertEquals("a" to newId, saved)
            assertTrue(
                "card shows new ID immediately",
                joinedTexts(page).contains("ID $newId"),
            )
            assertFalse(joinedTexts(page).contains("ID 未填写"))
        } finally {
            page.destroy()
        }
    }

    @Test
    fun zonesExpandOnlyOwnDnsAndScrollPreserved() {
        val activity = UiTestSupport.activity()
        val store = ResourcesStore(InMemoryKvStore())
        store.saveSnapshot(
            ResourcesSnapshot(
                localAccountId = "a",
                cloudflareAccountId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                fetchedAtMillis = System.currentTimeMillis(),
                zones = ResourceSection(
                    items = listOf(
                        ResourceZone("z1", "example.com", "active"),
                        ResourceZone("z2", "foo.dev", "active"),
                    ),
                ),
                // Enough rows that the page really scrolls, so the
                // scroll-preservation assertion below is meaningful.
                workers = ResourceSection(
                    items = (1..30).map { ResourceWorkerScript("worker-$it") },
                ),
                dnsByZone = mapOf(
                    "z1" to ResourceSection(
                        items = listOf(
                            ResourceDnsRecord(
                                "d1", "A", "example.com", "192.0.2.1",
                                ttl = 1, proxied = true,
                            ),
                        ),
                    ),
                    "z2" to ResourceSection(
                        items = listOf(
                            ResourceDnsRecord(
                                "d2", "CNAME", "www.foo.dev",
                                "target.pages.dev", ttl = 300,
                                proxied = false,
                            ),
                        ),
                    ),
                ),
            ),
        )
        val page = page(
            activity,
            account("a", cfId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"),
            store = store,
        )
        try {
            waitFor("zones loaded") {
                joinedTexts(page).contains("example.com")
            }
            UiTestSupport.layout(page)
            val dnsA = UiTestSupport.findText(page, "example.com")
            val dnsB = UiTestSupport.findText(page, "www.foo.dev")
            assertNotNull(dnsB)
            assertFalse("DNS collapsed by default", dnsB!!.isShown)

            val scroll = UiTestSupport.findByTag(
                page, ResourcesPage.TAG_SCROLL,
            ) as ScrollView
            scroll.scrollTo(0, 240)
            val before = scroll.scrollY

            val zoneRow = UiTestSupport.findByDescription(
                page, "域名 example.com",
            )
            assertNotNull(zoneRow)
            assertTrue(zoneRow!!.performClick())
            UiTestSupport.layout(page)
            ShadowLooper.idleMainLooper()

            assertTrue("own DNS expanded", dnsA!!.isShown)
            assertFalse("other zone DNS untouched", dnsB.isShown)
            assertTrue(joinedTexts(page).contains("TTL 自动"))
            // In-place toggle: scroll position is preserved (approx
            // allows for layout clamping, never a jump to top).
            assertTrue(
                "scroll preserved: before=$before after=${scroll.scrollY}",
                scroll.scrollY >= before - 8,
            )
        } finally {
            page.destroy()
        }
    }

    @Test
    fun switchAccountViaSheetResetsScrollAndCard() {
        val activity = UiTestSupport.activity()
        val accounts = listOf(
            account(
                "a", note = "主账号备注", email = "a@example.com",
                cfId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            ),
            account(
                "b", note = "客户 A", email = "b@example.com",
                cfId = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
            ),
        )
        val page = page(activity, accounts[0], accounts = accounts)
        try {
            assertTrue(joinedTexts(page).contains("主账号备注"))
            val scroll = UiTestSupport.findByTag(
                page, ResourcesPage.TAG_SCROLL,
            ) as ScrollView
            scroll.scrollTo(0, 200)

            val switch = UiTestSupport.findByDescription(page, "切换账号")
            assertNotNull(switch)
            assertTrue(switch!!.performClick())
            ShadowLooper.idleMainLooper()
            UiTestSupport.layout(page)
            // CfSheet hosts its overlay on the decor FrameLayout,
            // not inside the page, so search from the decor root.
            val decor = activity.window.decorView
            assertTrue(
                "switch sheet lists both accounts",
                UiTestSupport.texts(decor).count { it == "客户 A" } >= 1,
            )
            assertTrue(UiTestSupport.clickText(decor, "客户 A"))
            ShadowLooper.idleMainLooper()
            UiTestSupport.layout(page)
            ShadowLooper.idleMainLooper()

            assertTrue(joinedTexts(page).contains("b@example.com"))
            assertTrue(
                joinedTexts(page)
                    .contains("ID bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"),
            )
            assertFalse(joinedTexts(page).contains("a@example.com"))
            assertEquals("switch scrolls to top", 0, scroll.scrollY)
        } finally {
            page.destroy()
        }
    }

    @Test
    fun dashboardRemainingStatusTrendAbsentAndWindowHonesty() {
        val activity = UiTestSupport.activity()
        val page = page(
            activity,
            account("a", cfId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"),
        )
        try {
            // Empty state first: no usage invented before a pull.
            assertTrue(joinedTexts(page).contains("尚无官方用量"))

            page.setUsageForTest(
                "a",
                AccountUsage(
                    cloudflareAccountId =
                        "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                    fetchedAtMillis = System.currentTimeMillis(),
                    sections = listOf(
                        workersSection(UsageWindow.TODAY, 37_214),
                        workersSection(UsageWindow.D7, 210_000),
                        workersSection(UsageWindow.D30, 840_000),
                    ),
                    hourlyWorkers = emptyList(),
                    hourlyError = null,
                    hourlyTruncated = false,
                ),
            )
            UiTestSupport.layout(page)
            val today = joinedTexts(page).replace(",", "")
            // 100,000 daily free - 37,214 used = 62,786 remaining,
            // 37% -> 正常, trend explicitly absent (not invented).
            assertTrue(today.contains("Workers 今日剩余"))
            assertTrue(today.contains("62786"))
            assertTrue(today.contains("37%"))
            assertTrue(today.contains("正常"))
            assertTrue(today.contains("暂无24小时趋势数据"))
            assertTrue(today.contains("参考对照"))

            // 7d: used + 日均, explicit no remaining / no percent.
            val segment = UiTestSupport.findByDescription(page, "近7天")
            assertNotNull(segment)
            assertTrue(segment!!.performClick())
            UiTestSupport.layout(page)
            val week = joinedTexts(page).replace(",", "")
            assertTrue(week.contains("210000"))
            assertTrue(week.contains("日均 30000"))
            assertTrue(week.contains("不计算剩余与百分比"))
            assertFalse(week.contains("Workers 今日剩余"))
        } finally {
            page.destroy()
        }
    }

    private fun workersSection(
        window: UsageWindow,
        requests: Long,
    ): UsageSection = UsageSection(
        label = "Workers 请求量",
        periodLabel = when (window) {
            UsageWindow.TODAY -> "近24小时"
            UsageWindow.D7 -> "近7天"
            UsageWindow.D30 -> "近30天"
        },
        source = "workersInvocationsAdaptive",
        lines = listOf(
            UsageLine("请求", requests),
            UsageLine("错误", 3),
            UsageLine("子请求", 100),
        ),
        key = "workers",
        window = window,
    )
}
