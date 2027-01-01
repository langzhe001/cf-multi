package io.github.cfmulti.cf_multi.importing

import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Port of Flutter test/core_test.dart token checks + Global Key route. */
class ImportTokenTest {
    private val fakeToken = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-AB"

    @Test
    fun shapeValidation() {
        assertTrue(validateApiTokenShape(fakeToken).valid)
        assertFalse(validateApiTokenShape("short").valid)
        assertFalse(validateApiTokenShape("has space in it aaaaaaaaaaaaaaaaaaaa").valid)
        assertFalse(validateApiTokenShape("bad!chars!aaaaaaaaaaaaaaaaaaaaaaaaaa").valid)
        assertFalse(validateApiTokenShape(fakeToken).toString().contains(fakeToken))
        // Surrounding whitespace is trimmed, not a hard failure.
        assertTrue(validateApiTokenShape("  $fakeToken  ").valid)
    }

    @Test
    fun verifyRequestShapeAndRedaction() {
        val req = buildTokenVerifyRequest(fakeToken)
        assertEquals("GET", req.method)
        assertEquals(
            "https://api.cloudflare.com/client/v4/user/tokens/verify",
            req.uri.toString(),
        )
        assertEquals("Bearer $fakeToken", req.headers["Authorization"])
        assertFalse(req.toString().contains(fakeToken))
        try {
            buildTokenVerifyRequest("nope")
            fail("bad shape must throw")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun verifyParseNeverDashboardLogin() {
        val verified = verifyApiToken(fakeToken) {
            TokenHttpResponse(
                200,
                """{"success":true,"result":{"id":"tok123","status":"active"}}""",
            )
        }
        assertTrue(verified.isActive)
        assertEquals("tok123", verified.tokenId)
        assertFalse(verified.isDashboardLogin)

        val inactive = parseTokenVerifyResponse(
            200,
            """{"success":true,"result":{"id":"tok123","status":"disabled"}}""",
        )
        assertFalse(inactive.isActive)
        assertFalse(inactive.isDashboardLogin)

        val failed = parseTokenVerifyResponse(
            401,
            """{"success":false,"errors":[{"code":1000,"message":"Invalid API Token"}]}""",
        )
        assertFalse(failed.isActive)
        assertTrue(failed.errors.single().contains("Invalid"))
    }

    @Test
    fun accountsZonesPrefillParse() {
        val accounts = parseAccountsList(
            """{"success":true,"result":[{"id":"acc1","name":"Main Acct"}]}""",
        )
        assertEquals("Main Acct", accounts.single().name)
        val zones = parseZonesList(
            """{"success":true,"result":[{"id":"z1","name":"example.com","status":"active","account":{"id":"acc1"}}]}""",
        )
        assertEquals("acc1", zones.single().accountId)
        val prefill = suggestPrefill(accounts, zones)
        assertEquals("acc1", prefill["cloudflareAccountId"])
        assertEquals("example.com", prefill["firstZone"])
        try {
            parseAccountsList("""{"success":false,"errors":[{"message":"nope"}]}""")
            fail("failure envelope must throw")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun sessionHoldsAndClears() {
        val session = TokenImportSession()
        session.setToken(fakeToken)
        assertTrue(session.hasToken)
        assertFalse(session.toString().contains(fakeToken))
        session.clear()
        assertFalse(session.hasToken)
    }

    @Test
    fun userEmailParseDegradesToNull() {
        assertEquals(
            "a@example.com",
            parseCfUserEmail(
                200,
                """{"success":true,"result":{"email":" a@example.com "}}""",
            ),
        )
        assertNull(parseCfUserEmail(403, """{"success":false}"""))
        assertNull(parseCfUserEmail(200, "not json"))
    }

    @Test
    fun globalKeyRequestsUseAuthHeadersOnlyToApiHost() {
        val req = buildGlobalKeyUserRequest("a@example.com", fakeToken)
        assertEquals("https://api.cloudflare.com/client/v4/user", req.uri.toString())
        assertEquals("a@example.com", req.headers["X-Auth-Email"])
        assertEquals(fakeToken, req.headers["X-Auth-Key"])
        assertNull(req.headers["Authorization"])
        assertFalse(req.toString().contains(fakeToken))
        assertTrue(validateGlobalKeyShape(fakeToken).valid)
        try {
            buildGlobalKeyUserRequest("", fakeToken)
            fail("global key without email must throw")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun outboundAllowlist() {
        assertTrue(
            isAllowedCloudflareApiUri(
                URI.create("https://api.cloudflare.com/client/v4/user"),
            ),
        )
        assertFalse(
            isAllowedCloudflareApiUri(
                URI.create("http://api.cloudflare.com/client/v4/user"),
            ),
        )
        assertFalse(
            isAllowedCloudflareApiUri(URI.create("https://dash.cloudflare.com/")),
        )
        assertFalse(
            isAllowedCloudflareApiUri(
                URI.create("https://api.cloudflare.com.evil.com/"),
            ),
        )
        assertFalse(
            isAllowedCloudflareApiUri(
                URI.create("https://api.cloudflare.com:8443/client/v4/user"),
            ),
        )
        // Client refuses before any network attempt.
        try {
            CloudflareApiHttpClient.get(
                ApiRequestSpec("GET", URI.create("https://example.com/"), emptyMap()),
            )
            fail("non-api host must be refused")
        } catch (_: IllegalArgumentException) {
        }
    }
}
