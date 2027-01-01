package io.github.cfmulti.cf_multi.importing

import android.app.Activity
import android.os.Looper
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ListView
import io.github.cfmulti.cf_multi.ui.UiTestSupport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * Robolectric path tests for the import-page token route: multiple
 * Cloudflare accounts require an explicit picker choice (never the
 * first), the save checkbox is opt-in/default-off and persists only a
 * verified API token, the Global API Key route hard-refuses saving,
 * and a saved token can be deleted from the same card.
 */
@RunWith(RobolectricTestRunner::class)
class ImportPrefillPickerTest {

    private lateinit var activity: Activity
    private lateinit var page: ImportPage
    private val prefills = mutableListOf<Triple<String, String?, String?>>()
    private val savedTokens = mutableMapOf<String, String>()
    private var accountsJson = "[]"
    private var doneCount = 0

    private val token = "test-token-1234567890abcdef"

    private inner class FakeStore : ImportAccountStore {
        override fun accounts(): List<ImportAccountRef> = listOf(
            ImportAccountRef("local-1", "主账号", "未检测"))
        override fun activeAccountId(): String = "local-1"
        override fun applyTokenPrefill(
            accountId: String, email: String?, cloudflareAccountId: String?,
        ) {
            prefills.add(Triple(accountId, email, cloudflareAccountId))
        }
        override fun markLoginPending(accountId: String,
                                      credentialKind: String) {}
        override fun metadataAccounts(): List<MetadataAccount> = emptyList()
        override fun replaceAllFromImport(accounts: List<MetadataAccount>) {}
    }

    private inner class FakeTokenStore : ImportTokenStore {
        override fun hasSavedToken(accountId: String): Boolean =
            savedTokens.containsKey(accountId)
        override fun saveToken(accountId: String, token: String) {
            check(!token.startsWith("cfk_")) { "global key refused" }
            savedTokens[accountId] = token
        }
        override fun deleteToken(accountId: String) {
            savedTokens.remove(accountId)
        }
    }

    private val httpGet = TokenHttpGet { request ->
        val path = request.uri.path
        when {
            path.endsWith("/user/tokens/verify") -> TokenHttpResponse(200,
                """{"success":true,"result":{"id":"tok-1","status":"active"}}""")
            path.endsWith("/accounts") -> TokenHttpResponse(200,
                """{"success":true,"result":$accountsJson}""")
            path.endsWith("/user") -> TokenHttpResponse(200,
                """{"success":true,"result":{"email":"user@example.com"}}""")
            else -> TokenHttpResponse(404, """{"success":false}""")
        }
    }

    @Before
    fun setUp() {
        activity = UiTestSupport.activity()
        prefills.clear()
        savedTokens.clear()
        doneCount = 0
        accountsJson = "[]"
        page = ImportPage(
            activity = activity,
            accountStore = FakeStore(),
            onDone = { doneCount++ },
            onOpenLogin = {},
            profileSink = object : ProfileCookieSink {
                override fun multiProfileSupported(): Boolean = true
                override fun importCookies(accountId: String,
                                           cookies: List<CookieEntry>) {}
                override fun deleteProfile(accountId: String) {}
            },
            passphraseCrypto = object : PassphraseCrypto {
                override fun encrypt(plaintext: String,
                                     passphrase: String): String = plaintext
                override fun decrypt(envelope: String,
                                     passphrase: String): String = envelope
            },
            tokenStore = FakeTokenStore(),
            httpGet = httpGet,
        )
        activity.setContentView(page)
        UiTestSupport.layout(page)
        // Open the token route card.
        assertTrue(UiTestSupport.clickText(page, "API Token 预填"))
        UiTestSupport.layout(page)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun await(description: String, condition: () -> Boolean) {
        repeat(200) {
            idle()
            if (condition()) return
            Thread.sleep(20)
        }
        idle()
        assertTrue("timed out waiting for $description", condition())
    }

    private fun field(hintPart: String): EditText =
        UiTestSupport.walk(page).filterIsInstance<EditText>()
            .first { it.hint?.toString()?.contains(hintPart) == true }

    private fun saveCheckbox(): CheckBox =
        UiTestSupport.findByTag(page, ImportPage.TAG_SAVE_TOKEN) as CheckBox

    private fun submit() {
        assertTrue(UiTestSupport.clickText(page, "验证并预填"))
        idle()
    }

    @Test
    fun multipleAccountsRequirePickerChoiceNeverAutoFirst() {
        accountsJson = """[
            {"id":"cf-account-111111","name":"Alpha"},
            {"id":"cf-account-222222","name":"Beta"}
        ]"""
        assertFalse(saveCheckbox().isChecked)
        field("粘贴 Token").setText(token)
        submit()
        await("picker dialog") {
            UiTestSupport.latestDialog()?.isShowing == true &&
                UiTestSupport.texts(UiTestSupport.dialogRoot())
                    .any { it.contains("选择 Cloudflare 账号") }
        }
        // Nothing applied before the user chooses.
        assertTrue(prefills.isEmpty())
        val list = UiTestSupport.walk(UiTestSupport.dialogRoot())
            .filterIsInstance<ListView>().first()
        assertEquals(2, list.adapter.count)
        list.performItemClick(list.getChildAt(1), 1, 1L)
        idle()
        await("prefill applied") { prefills.isNotEmpty() }
        assertEquals("cf-account-222222", prefills.single().third)
        assertEquals("user@example.com", prefills.single().second)
        // Default unsaved.
        assertTrue(savedTokens.isEmpty())
    }

    @Test
    fun pickerCancelAppliesAndSavesNothing() {
        accountsJson = """[
            {"id":"cf-account-111111","name":"Alpha"},
            {"id":"cf-account-222222","name":"Beta"}
        ]"""
        saveCheckbox().isChecked = true
        field("粘贴 Token").setText(token)
        submit()
        await("picker dialog") {
            UiTestSupport.latestDialog()?.isShowing == true
        }
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "取消"))
        idle()
        await("cancel settled") {
            UiTestSupport.latestDialog()?.isShowing == false
        }
        assertTrue(prefills.isEmpty())
        assertTrue(savedTokens.isEmpty())
    }

    @Test
    fun singleAccountOptInSavesVerifiedToken() {
        accountsJson = """[{"id":"cf-account-111111","name":"Alpha"}]"""
        saveCheckbox().isChecked = true
        field("粘贴 Token").setText(token)
        submit()
        await("token saved") { savedTokens.isNotEmpty() }
        assertEquals(token, savedTokens["local-1"])
        assertEquals("cf-account-111111", prefills.single().third)
    }

    @Test
    fun globalKeySaveIsHardRefused() {
        accountsJson = """[{"id":"cf-account-111111","name":"Alpha"}]"""
        assertTrue(UiTestSupport.clickText(page, "Global API Key"))
        UiTestSupport.layout(page)
        val checkbox = saveCheckbox()
        assertFalse(checkbox.isEnabled)
        assertFalse(checkbox.isChecked)
        assertTrue(UiTestSupport.texts(page).any {
            it.contains("Global API Key 禁止保存（硬拒绝）")
        })
        field("账号邮箱").setText("user@example.com")
        field("粘贴 Global API Key").setText("global-key-1234567890abcdef")
        submit()
        await("global prefill") { prefills.isNotEmpty() }
        assertTrue(savedTokens.isEmpty())
    }

    @Test
    fun deleteSavedTokenFromImportCard() {
        savedTokens["local-1"] = token
        page.refresh()
        UiTestSupport.layout(page)
        val delete = UiTestSupport.findByTag(
            page, ImportPage.TAG_DELETE_SAVED_TOKEN)
        assertNotNull(delete)
        assertEquals(View.VISIBLE, delete!!.visibility)
        delete.performClick()
        idle()
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "删除"))
        idle()
        assertTrue(savedTokens.isEmpty())
        UiTestSupport.layout(page)
        assertEquals(null, UiTestSupport.findByTag(
            page, ImportPage.TAG_DELETE_SAVED_TOKEN))
    }
}
