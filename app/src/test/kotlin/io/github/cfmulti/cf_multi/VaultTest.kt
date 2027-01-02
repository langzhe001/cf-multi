package io.github.cfmulti.cf_multi

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.os.Looper
import android.view.WindowManager
import android.widget.TextView
import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.InMemoryKvStore
import io.github.cfmulti.cf_multi.core.NativeCryptoException
import io.github.cfmulti.cf_multi.core.TotpAlgorithm
import io.github.cfmulti.cf_multi.core.VaultAutofill
import io.github.cfmulti.cf_multi.core.VaultEntry
import io.github.cfmulti.cf_multi.core.VaultGateAvailability
import io.github.cfmulti.cf_multi.core.VaultImportStrategy
import io.github.cfmulti.cf_multi.core.VaultLockedException
import io.github.cfmulti.cf_multi.core.VaultSettings
import io.github.cfmulti.cf_multi.core.VaultStore
import io.github.cfmulti.cf_multi.core.VaultUnlockGate
import io.github.cfmulti.cf_multi.ui.CfTheme
import io.github.cfmulti.cf_multi.ui.UiTestSupport
import io.github.cfmulti.cf_multi.ui.VaultClipboard
import io.github.cfmulti.cf_multi.ui.VaultPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Vault store / lock / export-import / autofill-helper behaviour (JVM). */
class VaultTest {

    private var now = 1_700_000_000_000L
    private val kv = InMemoryKvStore()
    private val vault = VaultStore(kv) { now }

    private fun entry(
        accountId: String = "acct-1",
        password: String = "s3cret-password",
    ) = VaultEntry(
        accountId = accountId,
        email = "user@example.com",
        password = password,
        totpSecret = "JBSWY3DPEHPK3PXP",
        note = "主账号",
    )

    private fun assertLocked(block: () -> Unit) {
        try {
            block()
            fail("expected VaultLockedException")
        } catch (expected: VaultLockedException) {
            // expected
        }
    }

    @Test
    fun separateKeyPqReadyEnvelopeAndRoundTrip() {
        assertTrue(vault.needsSetup())
        vault.markUnlocked()
        val saved = vault.upsert(entry())
        assertEquals(now, saved.updatedAt)

        // Physically separate from accounts.v1; versioned PQ-ready slot
        // explicitly "none" (NOT post-quantum) + AES-256-GCM Keystore key.
        val raw = kv.read(VaultStore.VAULT_KEY)
        assertNotNull(raw)
        assertNull(kv.read("accounts.v1"))
        assertTrue(raw!!.contains("\"v\":1"))
        assertTrue(raw.contains("\"kem\":\"none\""))
        assertTrue(raw.contains("\"cipher\":\"AES-256-GCM\""))
        assertTrue(raw.contains("keystore:cf-multi.master.v1"))

        // Fresh store over the same KV reads it back (after unlock).
        val reopened = VaultStore(kv) { now }
        assertFalse(reopened.isUnlocked)
        reopened.markUnlocked()
        val loaded = reopened.entryFor("acct-1")
        assertNotNull(loaded)
        assertEquals("user@example.com", loaded!!.email)
        assertEquals("s3cret-password", loaded.password)
        assertEquals("JBSWY3DPEHPK3PXP", loaded.totpSecret)
        assertEquals(6, loaded.digits)
        assertEquals(TotpAlgorithm.SHA1, loaded.algorithm)
        // toString must never carry secrets.
        assertFalse(loaded.toString().contains("s3cret-password"))
        assertFalse(loaded.toString().contains("JBSWY3DPEHPK3PXP"))
    }

    @Test
    fun lockedByDefaultAndAutoLockTimeouts() {
        assertFalse(vault.isUnlocked)
        assertLocked { vault.entries() }
        assertLocked { vault.upsert(entry()) }
        assertLocked { vault.exportEncrypted("long enough passphrase") }
        // Existence check + settings stay readable while locked.
        assertFalse(vault.hasEntry("acct-1"))
        assertEquals(5, vault.settings().autoLockMinutes)
        assertTrue(vault.settings().flagSecure)
        assertFalse(vault.settings().autoSubmitAfterFill)

        vault.markUnlocked()
        vault.upsert(entry())
        assertTrue(vault.hasEntry("acct-1"))
        // Default 5 minutes of inactivity.
        now += 4 * 60_000L
        assertTrue(vault.isUnlocked)
        vault.touch()
        now += 4 * 60_000L
        assertTrue(vault.isUnlocked)
        now += 2 * 60_000L
        assertFalse(vault.isUnlocked)
        assertLocked { vault.entries() }

        // -1 never auto-locks; 0 stays unlocked until page-leave lock().
        vault.markUnlocked()
        vault.updateSettings(VaultSettings(autoLockMinutes = -1))
        now += 24 * 60 * 60_000L
        assertTrue(vault.isUnlocked)
        // 0 = 60s hard window (hardening: never indefinite).
        vault.updateSettings(VaultSettings(autoLockMinutes = 0))
        now += 30_000L
        assertTrue(vault.isUnlocked)
        now += 31_000L
        assertFalse(vault.isUnlocked)
        vault.markUnlocked()
        vault.lock()
        assertFalse(vault.isUnlocked)

        // 1 / 15 minute choices persist in the vault settings entry.
        vault.markUnlocked()
        vault.updateSettings(VaultSettings(autoLockMinutes = 15))
        assertEquals(15, VaultStore(kv) { now }.settings().autoLockMinutes)
        try {
            VaultSettings(autoLockMinutes = 3)
            fail("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun passphraseVerifierHashOnly() {
        vault.setupPassphraseAndUnlock("open sesame 42")
        assertTrue(vault.isUnlocked)
        assertTrue(vault.hasPassphrase())
        assertFalse(vault.needsSetup())
        val raw = kv.read(VaultStore.VAULT_KEY)!!
        assertFalse(raw.contains("open sesame 42"))
        assertTrue(raw.contains("passphraseVerifier"))
        assertTrue(vault.verifyPassphrase("open sesame 42"))
        assertFalse(vault.verifyPassphrase("open sesame 43"))

        // Setup is one-time only.
        try {
            vault.setupPassphraseAndUnlock("another passphrase")
            fail("expected IllegalStateException")
        } catch (expected: IllegalStateException) {
            // expected
        }
        // Short / repeated passphrases rejected.
        for (bad in listOf("short", "aaaaaaaa")) {
            try {
                vault.setPassphrase(bad)
                fail("expected IllegalArgumentException")
            } catch (expected: IllegalArgumentException) {
                // expected
            }
        }
        vault.removePassphrase()
        assertFalse(vault.hasPassphrase())
        assertFalse(vault.verifyPassphrase("open sesame 42"))
    }

    @Test
    fun entryValidationAndOtpAuthAdoption() {
        vault.markUnlocked()
        val adopted = vault.upsert(VaultEntry(
            accountId = "acct-otp",
            email = " otp@example.com ",
            totpSecret = "otpauth://totp/Cloudflare:otp%40example.com" +
                "?secret=jbswy3dpehpk3pxp&digits=8&period=60&algorithm=SHA512",
        ))
        assertEquals("otp@example.com", adopted.email)
        assertEquals("JBSWY3DPEHPK3PXP", adopted.totpSecret)
        assertEquals(8, adopted.digits)
        assertEquals(60, adopted.period)
        assertEquals(TotpAlgorithm.SHA512, adopted.algorithm)

        for (bad in listOf(
            VaultEntry(accountId = " "),
            VaultEntry(accountId = "a", totpSecret = "not!base32"),
            VaultEntry(accountId = "a", digits = 7),
            VaultEntry(accountId = "a", period = 1),
            VaultEntry(accountId = "a", password = "x".repeat(1025)),
        )) {
            try {
                vault.upsert(bad)
                fail("expected IllegalArgumentException for $bad")
            } catch (expected: IllegalArgumentException) {
                // expected; message must not echo the password
                assertFalse((expected.message ?: "").contains("xxxx"))
            }
        }
        assertTrue(vault.remove("acct-otp"))
        assertFalse(vault.remove("acct-otp"))
    }

    @Test
    fun exportImportPreviewAndConflictStrategies() {
        vault.markUnlocked()
        vault.upsert(entry("acct-1", password = "original-password"))
        vault.upsert(entry("acct-2"))

        // Export passphrase policy: >= 12 enforced by PassphraseEnvelope.
        try {
            vault.exportEncrypted("too-short")
            fail("expected NativeCryptoException")
        } catch (expected: NativeCryptoException) {
            // expected
        }
        val backup = vault.exportEncrypted("backup passphrase 12")
        assertFalse(backup.contains("original-password"))
        assertFalse(backup.contains("JBSWY3DPEHPK3PXP"))

        // Wrong passphrase fails closed.
        try {
            vault.previewImport(backup, "wrong passphrase 12")
            fail("expected NativeCryptoException")
        } catch (expected: NativeCryptoException) {
            // expected
        }

        // Mutate one entry, drop the other, then preview the restore.
        vault.upsert(entry("acct-1", password = "changed-password"))
        vault.remove("acct-2")
        val preview = vault.previewImport(backup, "backup passphrase 12")
        assertEquals(2, preview.totalEntries)
        assertEquals(listOf("acct-2"), preview.newAccountIds)
        assertEquals(listOf("acct-1"), preview.conflictAccountIds)
        // Preview alone mutates nothing.
        assertEquals("changed-password", vault.entryFor("acct-1")!!.password)
        assertNull(vault.entryFor("acct-2"))

        val skipped = vault.applyImport(
            preview, VaultImportStrategy.SKIP_CONFLICTS)
        assertEquals(1, skipped.imported)
        assertEquals(1, skipped.skippedConflicts)
        assertEquals(0, skipped.overwrittenConflicts)
        assertEquals("changed-password", vault.entryFor("acct-1")!!.password)
        assertNotNull(vault.entryFor("acct-2"))

        val preview2 = vault.previewImport(backup, "backup passphrase 12")
        val overwritten = vault.applyImport(
            preview2, VaultImportStrategy.OVERWRITE_CONFLICTS)
        assertEquals(0, overwritten.imported)
        assertEquals(2, overwritten.overwrittenConflicts)
        assertEquals("original-password", vault.entryFor("acct-1")!!.password)
    }

    @Test
    fun clearDeletesVaultAndLocks() {
        vault.markUnlocked()
        vault.upsert(entry())
        vault.clear()
        assertFalse(vault.isUnlocked)
        assertNull(kv.read(VaultStore.VAULT_KEY))
        assertTrue(vault.needsSetup())
    }

    @Test
    fun autofillUrlAllowlistExactHostLoginPath() {
        for (allowed in listOf(
            "https://dash.cloudflare.com/login",
            "https://dash.cloudflare.com/login?redirect=%2F",
            "https://dash.cloudflare.com/login/two-factor",
            "https://DASH.CLOUDFLARE.COM/login",
            "https://dash.cloudflare.com:443/login",
        )) {
            assertTrue(allowed, VaultAutofill.isAllowedFillUrl(allowed))
        }
        for (rejected in listOf(
            "http://dash.cloudflare.com/login",
            "https://evil-dash.cloudflare.com/login",
            "https://dash.cloudflare.com.evil.example/login",
            "https://dash.cloudflare.com@evil.example/login",
            "https://api.cloudflare.com/login",
            "https://dash.cloudflare.com/",
            "https://dash.cloudflare.com/zones",
            "https://dash.cloudflare.com:8443/login",
            "javascript:alert(1)",
            "",
            null,
        )) {
            assertFalse(rejected.toString(), VaultAutofill.isAllowedFillUrl(rejected))
        }
    }

    @Test
    fun fillScriptsEscapeAndDoNotSubmitByDefault() {
        val script = VaultAutofill.buildFillScript(
            "user\"@example.com", "p@ss\"word\\</script>\n")
        // JSON-escaped literals; no raw secret break-out, no submit.
        assertTrue(script.contains("user\\\"@example.com"))
        assertTrue(script.contains("\\u003c/script>"))
        assertFalse(script.contains("</script>"))
        assertTrue(script.contains("dispatchEvent"))
        assertTrue(script.contains("'input'"))
        assertTrue(script.contains("'change'"))
        assertFalse(script.contains("requestSubmit"))
        assertFalse(script.contains(".click()"))

        val submitting = VaultAutofill.buildFillScript(
            "user@example.com", "pw", autoSubmit = true)
        assertTrue(submitting.contains("requestSubmit"))

        val totp = VaultAutofill.buildTotpFillScript("123456")
        assertTrue(totp.contains("one-time-code"))
        assertTrue(totp.contains("\"123456\""))
        assertFalse(totp.contains("requestSubmit"))
        try {
            VaultAutofill.buildTotpFillScript("12ab56")
            fail("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }
}

/** Robolectric path test: locked gate -> unlock -> masked entry list. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VaultPageTest {

    private class FakeGate(private val succeed: Boolean) : VaultUnlockGate {
        override fun availability(activity: Activity): VaultGateAvailability =
            VaultGateAvailability.BIOMETRIC

        override fun authenticate(
            activity: Activity,
            title: String,
            subtitle: String,
            onResult: (success: Boolean, error: String?) -> Unit,
        ) {
            if (succeed) onResult(true, null)
            else onResult(false, VaultUnlockGate.ERROR_PASSPHRASE_FALLBACK)
        }
    }

    private fun account() = Account(
        id = "acct-1",
        label = "label-name",
        email = "user@example.com",
        createdAtMillis = 1L,
        updatedAtMillis = 1L,
        note = "备注名",
    )

    private fun seededVault(): VaultStore {
        val vault = VaultStore(InMemoryKvStore())
        vault.markUnlocked()
        vault.upsert(VaultEntry(
            accountId = "acct-1",
            email = "user@example.com",
            password = "s3cret-password",
            totpSecret = "JBSWY3DPEHPK3PXP",
        ))
        vault.lock()
        return vault
    }

    @Test
    fun lockedPageHidesSecretsUnlockShowsMaskedEntry() {
        val activity = UiTestSupport.activity()
        val vault = seededVault()
        val page = VaultPage(
            activity = activity,
            vault = vault,
            accountsProvider = { listOf(account()) },
            paletteProvider = { CfTheme.palette(false) },
            unlockGate = FakeGate(succeed = true),
        )
        activity.setContentView(page)
        shadowOf(Looper.getMainLooper()).idle()
        UiTestSupport.layout(page)

        // Locked: gate copy + honest PQ wording, no secret anywhere.
        assertNotNull(UiTestSupport.findText(page, "密码库已锁定"))
        assertNotNull(UiTestSupport.findText(page, "解锁密码库"))
        assertNotNull(UiTestSupport.findTextContaining(page, "并非后量子加密"))
        assertNull(UiTestSupport.findTextContaining(page, "s3cret-password"))
        assertNull(UiTestSupport.findTextContaining(page, "备注名"))
        // FLAG_SECURE applied while attached (default on).
        assertTrue(activity.window.attributes.flags and
            WindowManager.LayoutParams.FLAG_SECURE != 0)

        // Unlock through the gate.
        assertTrue(UiTestSupport.clickText(page, "解锁密码库"))
        UiTestSupport.layout(page)
        assertTrue(vault.isUnlocked)
        // displayName is note-first; password stays masked by default.
        assertNotNull(UiTestSupport.findText(page, "备注名"))
        val passwordView = UiTestSupport.findByTag(page, "vault-password-acct-1")
            as TextView
        assertEquals("••••••••", passwordView.text.toString())
        assertNull(UiTestSupport.findTextContaining(page, "s3cret-password"))
        // TOTP code + countdown rendered; security settings present.
        val totpView = UiTestSupport.findByTag(page, "vault-totp-acct-1")
            as TextView
        assertTrue(totpView.text.toString().matches(Regex("\\d{6}")))
        assertNotNull(UiTestSupport.findTextContaining(page, "秒后刷新"))
        assertNotNull(UiTestSupport.findText(page, "自动锁定"))
        assertNotNull(UiTestSupport.findText(page, "填充后自动提交"))
        assertNotNull(UiTestSupport.findTextContaining(page, "默认关闭"))
        assertNotNull(UiTestSupport.findText(page, "导出密码库备份"))
        assertNotNull(UiTestSupport.findTextContaining(page, "永不包含密码库"))
        assertNotNull(UiTestSupport.findText(page, "清空密码库"))

        // Eye reveals (unlocked only), copy puts the secret on clipboard.
        val eye = UiTestSupport.findByDescription(page, "显示密码")
        assertNotNull(eye)
        assertTrue(eye!!.performClick())
        assertEquals("s3cret-password", passwordView.text.toString())
        assertTrue(UiTestSupport.clickText(page, "复制密码"))
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE)
            as ClipboardManager
        assertEquals("s3cret-password",
            clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        // Auto-clear only wipes our own value.
        VaultClipboard.clearIfMatches(activity, "something-else")
        assertEquals("s3cret-password",
            clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        VaultClipboard.clearIfMatches(activity, "s3cret-password")
        val after = clipboard.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.text?.toString()
        assertTrue(after.isNullOrEmpty())

        // Locking returns to the gate and drops secrets from the tree.
        page.lockNow()
        UiTestSupport.layout(page)
        assertFalse(vault.isUnlocked)
        assertNotNull(UiTestSupport.findText(page, "密码库已锁定"))
        assertNull(UiTestSupport.findTextContaining(page, "s3cret-password"))
    }

    @Test
    fun firstRunSetupAndPassphraseFallback() {
        val activity = UiTestSupport.activity()
        val vault = VaultStore(InMemoryKvStore())
        val page = VaultPage(
            activity = activity,
            vault = vault,
            accountsProvider = { listOf(account()) },
            paletteProvider = { CfTheme.palette(true) },
            unlockGate = FakeGate(succeed = false),
        )
        activity.setContentView(page)
        shadowOf(Looper.getMainLooper()).idle()
        UiTestSupport.layout(page)
        assertNotNull(UiTestSupport.findText(page, "首次使用密码库"))
        assertNotNull(UiTestSupport.findText(page, "设置应用口令并进入"))
        assertNotNull(UiTestSupport.findTextContaining(page, "并非后量子加密"))
        assertNull(UiTestSupport.findText(page, "备注名"))
    }
}
