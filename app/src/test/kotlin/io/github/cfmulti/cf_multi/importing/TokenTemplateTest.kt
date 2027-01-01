package io.github.cfmulti.cf_multi.importing

import java.net.URLDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure URL-builder tests (docs/token-template.md verification). */
class TokenTemplateTest {

    @Test
    fun urlHasVerifiedReadOnlyKeysEncoded() {
        val url = TokenTemplate.url("0123456789abcdef0123456789abcdef")
        assertTrue(url.startsWith(
            "https://dash.cloudflare.com/profile/api-tokens?"))
        val query = url.substringAfter('?').split('&')
            .associate { it.substringBefore('=') to it.substringAfter('=', "") }
        val json = URLDecoder.decode(
            query.getValue("permissionGroupKeys"), "UTF-8")
        assertEquals(TokenTemplate.permissionJson(), json)
        for ((key, _) in TokenTemplate.PERMISSIONS) {
            assertTrue(json.contains("{\"key\":\"$key\",\"type\":\"read\"}"))
        }
        assertFalse(json.contains("edit"))
        // Unverified short keys are never emitted.
        assertFalse(json.contains("user_details"))
        assertFalse(json.contains("workers_r2_storage"))
        assertEquals("0123456789abcdef0123456789abcdef",
            query["accountId"])
        assertEquals("all", query["zoneId"])
        assertEquals("cf-multi%20read-only", query["name"])
        // JSON is percent-encoded, no raw brackets/quotes/spaces.
        assertFalse(url.contains("["))
        assertFalse(url.contains("\""))
        assertFalse(url.contains(" "))
        assertFalse(url.contains("+"))
    }

    @Test
    fun unknownOrUnsafeAccountIdLeftBlank() {
        for (bad in listOf(null, "", "  ", "a b", "x&zoneId=evil",
            "../etc", "a".repeat(65))) {
            val url = TokenTemplate.url(bad)
            assertTrue(url, url.contains("&accountId=&zoneId=all&"))
        }
    }
}
