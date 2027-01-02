package io.github.cfmulti.cf_multi.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.webkit.ValueCallback
import android.webkit.WebView
import android.widget.TextView
import io.github.cfmulti.cf_multi.MainActivity
import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.InMemoryKvStore
import io.github.cfmulti.cf_multi.core.VaultEntry
import io.github.cfmulti.cf_multi.core.VaultGateAvailability
import io.github.cfmulti.cf_multi.core.VaultStore
import io.github.cfmulti.cf_multi.core.VaultUnlockGate
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * Robolectric path tests for the residual wiring in MainActivity:
 * vault SAF export/import round-trips (CREATE/OPEN_DOCUMENT intents,
 * envelope write/read, cancel) and TOTP fill (unlock gate, exact-host
 * whitelist, re-probe before inject, no auto-submit, uncertain
 * detection injects nothing).
 */
@RunWith(RobolectricTestRunner::class)
class ResidualMainActivityTest {

    @Before
    fun setUp() {
        MainActivity.dependenciesOverride = { activity ->
            MainActivity.Dependencies(
                accountGateway = FakeAccountGateway(),
                settingsGateway = FakeSettingsGateway(),
                multiProfileSupported = { true },
                deleteProfile = {},
                clearCache = {},
                dashboardFactory = { TextView(activity) },
                importFactory = { TextView(activity) },
                version = "0.4.0",
            )
        }
    }

    @After
    fun tearDown() {
        MainActivity.dependenciesOverride = null
    }

    private fun launch(): MainActivity =
        Robolectric.buildActivity(MainActivity::class.java).setup().get()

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

    @Test
    fun vaultExportLaunchesCreateDocumentAndWritesEnvelope() {
        val activity = launch()
        activity.launchVaultExport("envelope-ciphertext")
        val started = shadowOf(activity).nextStartedActivityForResult
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, started.intent.action)
        assertEquals("application/json", started.intent.type)
        assertEquals(MainActivity.VAULT_BACKUP_FILE_NAME,
            started.intent.getStringExtra(Intent.EXTRA_TITLE))
        assertEquals(MainActivity.REQUEST_VAULT_EXPORT,
            started.requestCode)

        val file = File.createTempFile("vault-export", ".json")
        try {
            @Suppress("DEPRECATION")
            activity.onActivityResult(
                MainActivity.REQUEST_VAULT_EXPORT, Activity.RESULT_OK,
                Intent().setData(Uri.fromFile(file)))
            await("envelope written") {
                file.readText() == "envelope-ciphertext"
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun vaultImportLaunchesOpenDocumentAndDeliversText() {
        val activity = launch()
        val file = File.createTempFile("vault-import", ".json")
        try {
            file.writeText("  backup-envelope  ")
            var delivered: String? = null
            activity.launchVaultImport { delivered = it }
            val started = shadowOf(activity).nextStartedActivityForResult
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, started.intent.action)
            assertEquals(MainActivity.REQUEST_VAULT_IMPORT,
                started.requestCode)
            @Suppress("DEPRECATION")
            activity.onActivityResult(
                MainActivity.REQUEST_VAULT_IMPORT, Activity.RESULT_OK,
                Intent().setData(Uri.fromFile(file)))
            await("backup text delivered") { delivered != null }
            assertEquals("backup-envelope", delivered)
        } finally {
            file.delete()
        }
    }

    @Test
    fun vaultSafCancelDeliversNothing() {
        val activity = launch()
        var delivered: String? = null
        activity.launchVaultImport { delivered = it }
        shadowOf(activity).nextStartedActivityForResult
        @Suppress("DEPRECATION")
        activity.onActivityResult(
            MainActivity.REQUEST_VAULT_IMPORT, Activity.RESULT_CANCELED,
            null)
        idle()
        assertEquals(null, delivered)
    }

    // ---- TOTP fill ------------------------------------------------------

    private class FakeWebView(
        context: Context,
        private val probeResult: String,
        val scripts: MutableList<String>,
        private val liveUrl: String =
            "https://dash.cloudflare.com/login/two-factor",
    ) : WebView(context) {
        override fun loadUrl(url: String) {}
        // Live-url re-check at inject time reads webView.url.
        override fun getUrl(): String = liveUrl
        override fun evaluateJavascript(
            script: String,
            resultCallback: ValueCallback<String>?,
        ) {
            scripts.add(script)
            resultCallback?.onReceiveValue(
                if (script.contains("cf-totp-probe")) probeResult else "1")
        }
    }

    private class FakeGate(private val succeed: Boolean) : VaultUnlockGate {
        var calls = 0
        override fun availability(activity: Activity): VaultGateAvailability =
            VaultGateAvailability.BIOMETRIC
        override fun authenticate(
            activity: Activity,
            title: String,
            subtitle: String,
            onResult: (success: Boolean, error: String?) -> Unit,
        ) {
            calls++
            onResult(succeed, if (succeed) null else "cancelled")
        }
    }

    private fun vaultWithTotp(unlocked: Boolean): VaultStore {
        val vault = VaultStore(InMemoryKvStore())
        vault.markUnlocked()
        vault.upsert(VaultEntry(
            accountId = "acct-1",
            email = "user@example.com",
            password = "s3cret-password",
            totpSecret = "JBSWY3DPEHPK3PXP",
        ))
        if (!unlocked) vault.lock()
        return vault
    }

    private val account = Account(
        id = "acct-1", label = "主账号",
        createdAtMillis = 1, updatedAtMillis = 1)

    @Test
    fun totpFillUnlocksReprobesAndInjectsWithoutSubmit() {
        val activity = launch()
        val vault = vaultWithTotp(unlocked = false)
        val gate = FakeGate(succeed = true)
        val scripts = mutableListOf<String>()
        val webView = FakeWebView(activity, "\"strong\"", scripts)
        activity.fillTotp(vault, gate, account, webView,
            "https://dash.cloudflare.com/login/two-factor")
        assertEquals(1, gate.calls)
        assertTrue(vault.isUnlocked)
        assertEquals(2, scripts.size)
        assertTrue(scripts[0].contains("cf-totp-probe"))
        val fill = scripts[1]
        assertTrue(fill.contains("cf-totp-fill"))
        assertTrue(Regex("\"\\d{6}\"").containsMatchIn(fill))
        assertFalse(fill.contains("requestSubmit"))
        assertFalse(fill.contains(".click()"))
        // The secret itself never reaches the page.
        assertFalse(fill.contains("JBSWY3DPEHPK3PXP"))
    }

    @Test
    fun totpFillGateFailureInjectsNothing() {
        val activity = launch()
        val vault = vaultWithTotp(unlocked = false)
        val scripts = mutableListOf<String>()
        val webView = FakeWebView(activity, "\"strong\"", scripts)
        activity.fillTotp(vault, FakeGate(succeed = false), account,
            webView, "https://dash.cloudflare.com/login/two-factor")
        assertTrue(scripts.isEmpty())
        assertFalse(vault.isUnlocked)
    }

    @Test
    fun totpFillUncertainDetectionInjectsNothing() {
        val activity = launch()
        val vault = vaultWithTotp(unlocked = true)
        val scripts = mutableListOf<String>()
        val webView = FakeWebView(activity, "\"weak\"", scripts,
            liveUrl = "https://dash.cloudflare.com/login")
        activity.fillTotp(vault, FakeGate(succeed = true), account,
            webView, "https://dash.cloudflare.com/login")
        // Probe ran, fill did not.
        assertEquals(1, scripts.size)
        assertTrue(scripts.single().contains("cf-totp-probe"))
    }

    @Test
    fun totpFillOffHostNeverProbesOrInjects() {
        val activity = launch()
        val vault = vaultWithTotp(unlocked = true)
        val scripts = mutableListOf<String>()
        val webView = FakeWebView(activity, "\"strong\"", scripts)
        activity.fillTotp(vault, FakeGate(succeed = true), account,
            webView, "https://dash.cloudflare.com.evil.example/login")
        assertTrue(scripts.isEmpty())
    }
}
