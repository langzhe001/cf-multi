package io.github.cfmulti.cf_multi

import io.github.cfmulti.cf_multi.core.Totp
import io.github.cfmulti.cf_multi.core.TotpAlgorithm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** RFC 4226 / RFC 6238 vectors + Base32 + otpauth parsing. */
class TotpTest {

    private fun assertIllegalArgument(block: () -> Unit) {
        try {
            block()
            fail("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    // RFC 4226 Appendix D: secret ASCII "12345678901234567890", SHA1, 6 digits.
    @Test
    fun rfc4226HotpVectors() {
        val secret = "12345678901234567890".toByteArray(Charsets.US_ASCII)
        val expected = listOf(
            "755224", "287082", "359152", "969429", "338314",
            "254676", "287922", "162583", "399871", "520489",
        )
        expected.forEachIndexed { counter, code ->
            assertEquals(code, Totp.hotp(secret, counter.toLong()))
        }
        // 8-digit form of counter 0 (RFC 6238 T=59 uses counter 1).
        assertEquals("84755224", Totp.hotp(secret, 0, digits = 8))
    }

    // RFC 6238 Appendix B: 8 digits, 30s period, per-algorithm secrets.
    @Test
    fun rfc6238TotpVectorsAllAlgorithms() {
        val secrets = mapOf(
            TotpAlgorithm.SHA1 to
                Totp.encodeBase32("12345678901234567890".toByteArray()),
            TotpAlgorithm.SHA256 to Totp.encodeBase32(
                "12345678901234567890123456789012".toByteArray()),
            TotpAlgorithm.SHA512 to Totp.encodeBase32(
                ("12345678901234567890123456789012" +
                    "34567890123456789012345678901234").toByteArray()),
        )
        // time -> SHA1, SHA256, SHA512
        val vectors = listOf(
            longArrayOf(59, 94287082, 46119246, 90693936),
            longArrayOf(1111111109, 7081804, 68084774, 25091201),
            longArrayOf(1111111111, 14050471, 67062674, 99943326),
            longArrayOf(1234567890, 89005924, 91819424, 93441116),
            longArrayOf(2000000000, 69279037, 90698825, 38618901),
            longArrayOf(20000000000, 65353130, 77737706, 47863826),
        )
        val algorithms = listOf(
            TotpAlgorithm.SHA1, TotpAlgorithm.SHA256, TotpAlgorithm.SHA512,
        )
        for (vector in vectors) {
            algorithms.forEachIndexed { index, algorithm ->
                val code = Totp.totp(
                    secrets.getValue(algorithm), vector[0],
                    digits = 8, periodSeconds = 30, algorithm = algorithm,
                )
                assertEquals(
                    "t=${vector[0]} $algorithm",
                    vector[index + 1].toString().padStart(8, '0'), code,
                )
            }
        }
    }

    @Test
    fun base32RoundTripAndNormalization() {
        // RFC 4648 vectors (padding stripped by our encoder).
        assertEquals("", Totp.encodeBase32(ByteArray(0)))
        assertEquals("MY", Totp.encodeBase32("f".toByteArray()))
        assertEquals("MZXQ", Totp.encodeBase32("fo".toByteArray()))
        assertEquals("MZXW6", Totp.encodeBase32("foo".toByteArray()))
        assertEquals("MZXW6YQ", Totp.encodeBase32("foob".toByteArray()))
        assertEquals("MZXW6YTB", Totp.encodeBase32("fooba".toByteArray()))
        assertEquals("MZXW6YTBOI", Totp.encodeBase32("foobar".toByteArray()))
        assertEquals(
            "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ",
            Totp.encodeBase32("12345678901234567890".toByteArray()),
        )
        val data = ByteArray(64) { (it * 37 + 11).toByte() }
        assertTrue(data.contentEquals(Totp.decodeBase32(Totp.encodeBase32(data))))

        // User typing: lowercase, spaces, hyphens, padding all accepted.
        assertEquals("MZXW6YTBOI", Totp.normalizeSecret(" mzxw6-ytboi "))
        assertEquals("MY", Totp.normalizeSecret("MY======"))
        assertTrue("f".toByteArray().contentEquals(Totp.decodeBase32("my======")))

        for (bad in listOf("", "  ", "MZXW6!", "M", "MZX", "MZXW6Y", "0189")) {
            assertIllegalArgument { Totp.normalizeSecret(bad) }
        }
    }

    @Test
    fun digitsPeriodAndCountdownValidation() {
        val secret = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"
        assertEquals(6, Totp.totp(secret, 59).length)
        assertEquals(8, Totp.totp(secret, 59, digits = 8).length)
        assertIllegalArgument { Totp.totp(secret, 59, digits = 7) }
        assertIllegalArgument { Totp.totp(secret, 59, periodSeconds = 0) }
        assertIllegalArgument { Totp.totp(secret, 59, periodSeconds = 601) }
        assertIllegalArgument { Totp.totp(secret, -1) }
        assertEquals(30, Totp.secondsRemaining(0, 30))
        assertEquals(1, Totp.secondsRemaining(59, 30))
        assertEquals(30, Totp.secondsRemaining(60, 30))
        assertEquals(15, Totp.secondsRemaining(45, 30))
    }

    @Test
    fun otpAuthParsing() {
        val parsed = Totp.parseOtpAuth(
            "otpauth://totp/Cloudflare:user%40example.com" +
                "?secret=gezdgnbvgy3tqojqgezdgnbvgy3tqojq" +
                "&issuer=Cloudflare&digits=8&period=60&algorithm=SHA256",
        )
        assertEquals("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", parsed.secretBase32)
        assertEquals(8, parsed.digits)
        assertEquals(60, parsed.periodSeconds)
        assertEquals(TotpAlgorithm.SHA256, parsed.algorithm)
        assertEquals("Cloudflare", parsed.issuer)
        assertEquals("user@example.com", parsed.accountName)

        // Defaults + label-only issuer.
        val minimal = Totp.parseOtpAuth(
            "otpauth://totp/Issuer%3Aacct?secret=JBSWY3DPEHPK3PXP",
        )
        assertEquals(6, minimal.digits)
        assertEquals(30, minimal.periodSeconds)
        assertEquals(TotpAlgorithm.SHA1, minimal.algorithm)
        assertEquals("Issuer", minimal.issuer)
        assertEquals("acct", minimal.accountName)

        val noLabel = Totp.parseOtpAuth(
            "otpauth://totp/?secret=JBSWY3DPEHPK3PXP&algorithm=SHA-512",
        )
        assertEquals(TotpAlgorithm.SHA512, noLabel.algorithm)
        assertNull(noLabel.issuer)
        assertNull(noLabel.accountName)
    }

    @Test
    fun otpAuthRejections() {
        for (bad in listOf(
            "https://example.com/?secret=JBSWY3DPEHPK3PXP",
            "otpauth://hotp/acct?secret=JBSWY3DPEHPK3PXP&counter=1",
            "otpauth://totp/acct",
            "otpauth://totp/acct?secret=not!base32",
            "otpauth://totp/acct?secret=JBSWY3DPEHPK3PXP&digits=7",
            "otpauth://totp/acct?secret=JBSWY3DPEHPK3PXP&period=abc",
            "otpauth://totp/acct?secret=JBSWY3DPEHPK3PXP&algorithm=MD5",
            "otpauth://totp/acct?secret=JBSWY3DPEHPK3PXP&secret=JBSWY3DPEHPK3PXP",
            "otpauth://totp/acct?secret=%zz",
        )) {
            assertIllegalArgument { Totp.parseOtpAuth(bad) }
        }
    }
}
