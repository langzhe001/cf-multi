package io.github.cfmulti.cf_multi

import io.github.cfmulti.cf_multi.core.VaultAutofill
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure code-step detection: exact-host whitelist, URL-path heuristic
 * combined with the evaluateJavascript probe result, and the fill
 * script contract (JSON-escaped code, segmented boxes, no submit).
 */
class TotpDetectionTest {

    private val confident = VaultAutofill.TotpDetection.CONFIDENT
    private val uncertain = VaultAutofill.TotpDetection.UNCERTAIN
    private val none = VaultAutofill.TotpDetection.NONE

    @Test
    fun strongProbeOnExactHostIsConfident() {
        // SPA code step keeping the login path.
        assertEquals(confident, VaultAutofill.totpDetection(
            "https://dash.cloudflare.com/login", "\"strong\""))
        // Code step on its own path.
        assertEquals(confident, VaultAutofill.totpDetection(
            "https://dash.cloudflare.com/login/two-factor", "\"strong\""))
        assertEquals(confident, VaultAutofill.totpDetection(
            "https://dash.cloudflare.com/two-factor", "strong"))
    }

    @Test
    fun weakProbeNeedsTwoFactorPathToInject() {
        assertEquals(confident, VaultAutofill.totpDetection(
            "https://dash.cloudflare.com/login/two-factor", "\"weak\""))
        // Generic code input on the plain login path: manual copy only.
        assertEquals(uncertain, VaultAutofill.totpDetection(
            "https://dash.cloudflare.com/login", "\"weak\""))
        // Generic code input elsewhere on the dashboard: nothing.
        assertEquals(none, VaultAutofill.totpDetection(
            "https://dash.cloudflare.com/zones", "\"weak\""))
    }

    @Test
    fun noProbeOnTwoFactorPathIsUncertainOnly() {
        assertEquals(uncertain, VaultAutofill.totpDetection(
            "https://dash.cloudflare.com/login/two-factor", "\"none\""))
        assertEquals(uncertain, VaultAutofill.totpDetection(
            "https://dash.cloudflare.com/login/2fa", null))
        assertEquals(none, VaultAutofill.totpDetection(
            "https://dash.cloudflare.com/login", "\"none\""))
        assertEquals(none, VaultAutofill.totpDetection(
            "https://dash.cloudflare.com/", "\"none\""))
    }

    @Test
    fun offHostNeverDetects() {
        for (url in listOf(
            "https://evil-dash.cloudflare.com/login/two-factor",
            "https://dash.cloudflare.com.evil.example/login/two-factor",
            "https://dash.cloudflare.com@evil.example/login",
            "http://dash.cloudflare.com/login/two-factor",
            "https://dash.cloudflare.com:8443/login/two-factor",
            "https://api.cloudflare.com/login/two-factor",
            "javascript:alert(1)",
            "",
            null,
        )) {
            assertEquals(url.toString(), none,
                VaultAutofill.totpDetection(url, "\"strong\""))
            assertFalse(url.toString(),
                VaultAutofill.isAllowedTotpHostUrl(url))
        }
        assertTrue(VaultAutofill.isAllowedTotpHostUrl(
            "https://DASH.CLOUDFLARE.COM/login"))
        assertTrue(VaultAutofill.isAllowedTotpHostUrl(
            "https://dash.cloudflare.com:443/login/two-factor"))
    }

    @Test
    fun probeScriptReadsMetadataOnly() {
        val probe = VaultAutofill.buildTotpProbeScript()
        assertTrue(probe.contains("cf-totp-probe"))
        assertTrue(probe.contains("one-time-code"))
        assertTrue(probe.contains("'strong'"))
        assertTrue(probe.contains("'weak'"))
        // Never reads field values.
        assertFalse(probe.contains(".value"))
    }

    @Test
    fun fillScriptEscapesSegmentsAndNeverSubmits() {
        val script = VaultAutofill.buildTotpFillScript("123456")
        assertTrue(script.contains("cf-totp-fill"))
        assertTrue(script.contains("\"123456\""))
        assertTrue(script.contains("one-time-code"))
        assertTrue(script.contains("charAt"))
        assertFalse(script.contains("requestSubmit"))
        assertFalse(script.contains(".click()"))
        assertFalse(script.contains("submit"))
    }
}
