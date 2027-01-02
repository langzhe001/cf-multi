package io.github.cfmulti.cf_multi.core

import java.security.SecureRandom
import java.util.TimeZone
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Plain JUnit4 vectors for [DevTools] (no Robolectric, pure JVM). */
class DevToolsTest {

    private fun assertIllegalArgument(block: () -> Unit): IllegalArgumentException {
        try {
            block()
        } catch (expected: IllegalArgumentException) {
            return expected
        }
        fail("expected IllegalArgumentException")
        throw AssertionError("unreachable")
    }

    private fun seeded(): SecureRandom = SecureRandom(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))

    // ------------------------------------------------------------------
    // Passwords
    // ------------------------------------------------------------------

    @Test
    fun passwordDefaultsAndClassGuarantee() {
        val result = DevTools.generatePasswords(
            DevTools.PasswordOptions(length = 8, batch = 50),
            seeded(),
        )
        assertEquals(50, result.passwords.size)
        assertEquals(94, result.poolSize) // 26+26+10+32
        for (password in result.passwords) {
            assertEquals(8, password.length)
            assertTrue(password.any { it in 'A'..'Z' })
            assertTrue(password.any { it in 'a'..'z' })
            assertTrue(password.any { it in '0'..'9' })
            assertTrue(password.any { !it.isLetterOrDigit() })
        }
    }

    @Test
    fun passwordEntropyFormula() {
        // pool of 2, length 10 -> exactly 10 bits; prefix/suffix/separator 0 bits.
        val result = DevTools.generatePasswords(
            DevTools.PasswordOptions(
                length = 10, customCharset = "ab", customOnly = true,
                prefix = "pre-", suffix = "-suf", separator = "-", groupSize = 5,
            ),
            seeded(),
        )
        assertEquals(2, result.poolSize)
        assertEquals(10.0, result.entropyBits, 1e-9)
        val only = DevTools.generatePasswords(
            DevTools.PasswordOptions(length = 20, upper = false, lower = false, digits = false, symbols = false, customCharset = "x", customOnly = true),
            seeded(),
        )
        assertEquals(1, only.poolSize)
        assertEquals(0.0, only.entropyBits, 1e-9)
        assertEquals("x".repeat(20), only.passwords[0])
    }

    @Test
    fun passwordSeparatorGroupingOnlyInCore() {
        val result = DevTools.generatePasswords(
            DevTools.PasswordOptions(
                length = 12, separator = "-", groupSize = 4,
                prefix = "pre-", suffix = "-suf",
            ),
            seeded(),
        )
        val password = result.passwords[0]
        assertTrue(password.startsWith("pre-"))
        assertTrue(password.endsWith("-suf"))
        val core = password.removePrefix("pre-").removeSuffix("-suf")
        assertEquals(listOf(4, 4, 4), core.split("-").map { it.length })
        // Uneven tail group, no trailing separator.
        val uneven = DevTools.generatePasswords(
            DevTools.PasswordOptions(length = 10, separator = ":", groupSize = 4),
            seeded(),
        ).passwords[0]
        assertEquals(listOf(4, 4, 2), uneven.split(":").map { it.length })
        // Separator without groupSize (and vice versa) is a no-op.
        val noop = DevTools.generatePasswords(
            DevTools.PasswordOptions(length = 10, separator = "-"),
            seeded(),
        ).passwords[0]
        assertEquals(10, noop.length)
        assertFalse(noop.contains('-') && noop.count { it == '-' } > 10)
    }

    @Test
    fun passwordCustomOnlyAndDedupe() {
        val result = DevTools.generatePasswords(
            DevTools.PasswordOptions(
                length = 32, batch = 20, customCharset = "aabbc", customOnly = true,
            ),
            seeded(),
        )
        assertEquals(3, result.poolSize) // deduped a,b,c
        for (password in result.passwords) {
            assertTrue(password.all { it in "abc" })
        }
        // Custom charset augments built-in classes when not customOnly.
        val mixed = DevTools.generatePasswords(
            DevTools.PasswordOptions(
                length = 16, upper = false, lower = true, digits = false,
                symbols = false, customCharset = "ABC",
            ),
            seeded(),
        )
        assertEquals(29, mixed.poolSize)
    }

    @Test
    fun passwordExcludeAmbiguous() {
        val ambiguous = "Il1O0|`'\"{}[]()/\\;:.,<>~"
        val result = DevTools.generatePasswords(
            DevTools.PasswordOptions(length = 64, batch = 20, excludeAmbiguous = true),
            seeded(),
        )
        for (password in result.passwords) {
            assertTrue(password.none { it in ambiguous })
            // Class guarantee still holds after exclusion.
            assertTrue(password.any { it in 'A'..'Z' })
            assertTrue(password.any { it in 'a'..'z' })
            assertTrue(password.any { it in '0'..'9' })
            assertTrue(password.any { !it.isLetterOrDigit() })
        }
    }

    @Test
    fun passwordValidationErrors() {
        assertIllegalArgument { DevTools.generatePasswords(DevTools.PasswordOptions(length = 3)) }
        assertIllegalArgument { DevTools.generatePasswords(DevTools.PasswordOptions(length = 257)) }
        assertIllegalArgument { DevTools.generatePasswords(DevTools.PasswordOptions(batch = 0)) }
        assertIllegalArgument { DevTools.generatePasswords(DevTools.PasswordOptions(batch = 101)) }
        assertIllegalArgument { DevTools.generatePasswords(DevTools.PasswordOptions(groupSize = 65)) }
        assertIllegalArgument { DevTools.generatePasswords(DevTools.PasswordOptions(groupSize = -1)) }
        assertIllegalArgument {
            DevTools.generatePasswords(DevTools.PasswordOptions(customOnly = true, customCharset = ""))
        }
        assertIllegalArgument {
            DevTools.generatePasswords(
                DevTools.PasswordOptions(upper = false, lower = false, digits = false, symbols = false),
            )
        }
    }

    // ------------------------------------------------------------------
    // UUID / random
    // ------------------------------------------------------------------

    @Test
    fun uuidV4Format() {
        val uuids = DevTools.uuids(20, seeded())
        assertEquals(20, uuids.size)
        val pattern = Regex(
            "^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$",
        )
        for (uuid in uuids) assertTrue(uuid, pattern.matches(uuid))
        assertIllegalArgument { DevTools.uuids(0) }
        assertIllegalArgument { DevTools.uuids(101) }
    }

    @Test
    fun randomHexAndBase64Lengths() {
        assertEquals(32, DevTools.randomHex(16, seeded()).length)
        assertTrue(DevTools.randomHex(16, seeded()).all { it in "0123456789abcdef" })
        assertEquals(24, DevTools.randomBase64(16, random = seeded()).length) // padded
        assertTrue(DevTools.randomBase64(16, urlSafe = true, random = seeded()).none { it == '+' || it == '/' })
        assertIllegalArgument { DevTools.randomHex(0) }
        assertIllegalArgument { DevTools.randomHex(1025) }
        assertIllegalArgument { DevTools.randomBase64(0) }
    }

    // ------------------------------------------------------------------
    // Hash / HMAC known vectors ("abc"; RFC 4231 case 1)
    // ------------------------------------------------------------------

    @Test
    fun hashKnownVectors() {
        val abc = "abc".toByteArray(Charsets.US_ASCII)
        assertEquals(
            "a9993e364706816aba3e25717850c26c9cd0d89d",
            DevTools.hexEncode(DevTools.hash(DevTools.HashAlgo.SHA1, abc)),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            DevTools.hexEncode(DevTools.hash(DevTools.HashAlgo.SHA256, abc)),
        )
        assertEquals(
            "cb00753f45a35e8bb5a03d699ac65007272c32ab0eded1631a8b605a43ff5bed" +
                "8086072ba1e7cc2358baeca134c825a7",
            DevTools.hexEncode(DevTools.hash(DevTools.HashAlgo.SHA384, abc)),
        )
        assertEquals(
            "ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a" +
                "2192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f",
            DevTools.hexEncode(DevTools.hash(DevTools.HashAlgo.SHA512, abc)),
        )
    }

    @Test
    fun hmacKnownVectors() {
        val fox = "The quick brown fox jumps over the lazy dog".toByteArray(Charsets.US_ASCII)
        val key = "key".toByteArray(Charsets.US_ASCII)
        assertEquals(
            "de7c9b85b8b78aa6bc8a7a36f70a90701c9db4d9",
            DevTools.hexEncode(DevTools.hmac(DevTools.HashAlgo.SHA1, key, fox)),
        )
        assertEquals(
            "f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8",
            DevTools.hexEncode(DevTools.hmac(DevTools.HashAlgo.SHA256, key, fox)),
        )
        // RFC 4231 test case 1: key = 0x0b x 20, data = "Hi There".
        val rfcKey = ByteArray(20) { 0x0b }
        val hiThere = "Hi There".toByteArray(Charsets.US_ASCII)
        assertEquals(
            "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7",
            DevTools.hexEncode(DevTools.hmac(DevTools.HashAlgo.SHA256, rfcKey, hiThere)),
        )
        assertEquals(
            "afd03944d84895626b0825f4ab46907f15f9dadbe4101ec682aa034c7cebc59c" +
                "faea9ea9076ede7f4af152e8b2fa9cb6",
            DevTools.hexEncode(DevTools.hmac(DevTools.HashAlgo.SHA384, rfcKey, hiThere)),
        )
        assertEquals(
            "87aa7cdea5ef619d4ff0b4241a1d6cb02379f4e2ce4ec2787ad0b30545e17cde" +
                "daa833b7d6b8a702038b274eaea3f4e4be9d914eeb61f1702e696c203a126854",
            DevTools.hexEncode(DevTools.hmac(DevTools.HashAlgo.SHA512, rfcKey, hiThere)),
        )
        assertIllegalArgument {
            DevTools.hmac(DevTools.HashAlgo.SHA256, ByteArray(0), fox)
        }
    }

    // ------------------------------------------------------------------
    // Hex / Base64 / URL codecs
    // ------------------------------------------------------------------

    @Test
    fun hexRoundTripAndErrors() {
        val bytes = byteArrayOf(0x00, 0x0f, 0x10, 0xab.toByte(), 0xff.toByte())
        assertEquals("000f10abff", DevTools.hexEncode(bytes))
        assertEquals("000F10ABFF", DevTools.hexEncode(bytes, upper = true))
        assertArrayEquals(bytes, DevTools.hexDecode("000f10abff"))
        assertArrayEquals(bytes, DevTools.hexDecode(" 00 0F\n10\tAB ff "))
        assertArrayEquals(ByteArray(0), DevTools.hexDecode(""))
        assertIllegalArgument { DevTools.hexDecode("abc") } // odd length
        assertIllegalArgument { DevTools.hexDecode("zz") }
        assertIllegalArgument { DevTools.hexDecode("0x12") }
    }

    @Test
    fun base64RoundTripAndErrors() {
        assertEquals("", DevTools.base64Encode(ByteArray(0)))
        assertEquals("Zg==", DevTools.base64Encode("f".toByteArray(Charsets.US_ASCII)))
        assertEquals("Zm8=", DevTools.base64Encode("fo".toByteArray(Charsets.US_ASCII)))
        assertEquals("Zm9v", DevTools.base64Encode("foo".toByteArray(Charsets.US_ASCII)))
        assertEquals("Zm9vYmFy", DevTools.base64Encode("foobar".toByteArray(Charsets.US_ASCII)))
        assertEquals(
            "Zg",
            DevTools.base64Encode("f".toByteArray(Charsets.US_ASCII), padding = false),
        )
        val binary = byteArrayOf(0xfb.toByte(), 0xff.toByte())
        assertEquals("+/8=", DevTools.base64Encode(binary))
        assertEquals("-_8=", DevTools.base64Encode(binary, urlSafe = true))
        assertArrayEquals(binary, DevTools.base64Decode("+/8="))
        assertArrayEquals(binary, DevTools.base64Decode("-_8", urlSafe = true)) // padding optional
        assertArrayEquals(
            "foobar".toByteArray(Charsets.US_ASCII),
            DevTools.base64Decode(" Zm9v\nYmFy "),
        )
        assertArrayEquals(ByteArray(0), DevTools.base64Decode(""))
        // Strict alphabet per variant.
        assertIllegalArgument { DevTools.base64Decode("-_8=") }
        assertIllegalArgument { DevTools.base64Decode("+/8=", urlSafe = true) }
        assertIllegalArgument { DevTools.base64Decode("Z") } // length % 4 == 1
        assertIllegalArgument { DevTools.base64Decode("Zg=") } // bad padding
        assertIllegalArgument { DevTools.base64Decode("Z==g") }
        assertIllegalArgument { DevTools.base64Decode("Zm9v!") }
    }

    @Test
    fun urlCodecRoundTripAndErrors() {
        assertEquals("a%20b%26c%3D", DevTools.urlEncode("a b&c="))
        assertEquals("a%20b&c=", DevTools.urlEncode("a b&c=", component = false))
        assertEquals("%E4%B8%AD%E6%96%87", DevTools.urlEncode("中文"))
        assertEquals("AZaz09-_.~", DevTools.urlEncode("AZaz09-_.~"))
        assertEquals("a b&c=中文", DevTools.urlDecode("a%20b%26c%3D%E4%B8%AD%E6%96%87"))
        // '+' is a literal plus, not a space.
        assertEquals("a+b", DevTools.urlDecode("a+b"))
        assertEquals("a+b", DevTools.urlDecode(DevTools.urlEncode("a+b")))
        assertEquals("100%", DevTools.urlDecode("100%25"))
        assertIllegalArgument { DevTools.urlDecode("%") }
        assertIllegalArgument { DevTools.urlDecode("%2") }
        assertIllegalArgument { DevTools.urlDecode("%zz") }
        assertIllegalArgument { DevTools.urlDecode("%FF%FF") } // invalid UTF-8
        assertIllegalArgument { DevTools.urlDecode("%E4%B8") } // truncated UTF-8
    }

    // ------------------------------------------------------------------
    // JWT
    // ------------------------------------------------------------------

    @Test
    fun jwtKnownToken() {
        // jwt.io canonical example (HS256, iat 1516239022).
        val token = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9" +
            ".eyJzdWIiOiIxMjM0NTY3ODkwIiwibmFtZSI6IkpvaG4gRG9lIiwiaWF0IjoxNTE2MjM5MDIyfQ" +
            ".SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c"
        val result = DevTools.decodeJwt(token)
        assertEquals("HS256", result.algorithm)
        assertEquals("JWT", result.type)
        assertEquals(1516239022L, result.issuedAtSec)
        assertNull(result.expiresAtSec)
        assertNull(result.notBeforeSec)
        assertTrue(result.signaturePresent)
        assertTrue(result.headerJson.contains("\"alg\": \"HS256\""))
        assertTrue(result.payloadJson.contains("\"name\": \"John Doe\""))
    }

    @Test
    fun jwtClaimsAndUnsigned() {
        // {"alg":"none"} . {"exp":2000000000,"nbf":1000.9} . (empty signature)
        fun b64url(json: String): String =
            DevTools.base64Encode(json.toByteArray(Charsets.UTF_8), urlSafe = true, padding = false)
        val token = b64url("""{"alg":"none"}""") + "." +
            b64url("""{"exp":2000000000,"nbf":1000.9}""") + "."
        val result = DevTools.decodeJwt(token)
        assertEquals("none", result.algorithm)
        assertNull(result.type)
        assertEquals(2000000000L, result.expiresAtSec)
        assertEquals(1000L, result.notBeforeSec) // truncated toward zero
        assertFalse(result.signaturePresent)
    }

    @Test
    fun jwtMalformed() {
        assertIllegalArgument { DevTools.decodeJwt("only.two") }
        assertIllegalArgument { DevTools.decodeJwt("a.b.c.d") }
        assertIllegalArgument { DevTools.decodeJwt("!!!.e30.sig") }
        assertIllegalArgument { DevTools.decodeJwt("e30.e30.sig!") } // bad signature alphabet
        // header not an object: [1] . {} . x
        assertIllegalArgument { DevTools.decodeJwt("WzFd.e30.eA") }
        // exp not numeric: {"alg":"none"} . {"exp":"soon"} . (empty)
        fun b64url(json: String): String =
            DevTools.base64Encode(json.toByteArray(Charsets.UTF_8), urlSafe = true, padding = false)
        assertIllegalArgument {
            DevTools.decodeJwt(b64url("""{"alg":"none"}""") + "." + b64url("""{"exp":"soon"}""") + ".")
        }
        assertIllegalArgument {
            DevTools.decodeJwt(b64url("""{"alg":123}""") + "." + b64url("""{}""") + ".")
        }
    }

    // ------------------------------------------------------------------
    // Timestamps
    // ------------------------------------------------------------------

    @Test
    fun timestampUnitsAutoDetect() {
        assertEquals(1700000000000L, DevTools.parseTimestampMillis("1700000000")) // s
        assertEquals(1700000000000L, DevTools.parseTimestampMillis("1700000000000")) // ms
        assertEquals(1700000000000L, DevTools.parseTimestampMillis("1700000000000000")) // us
        assertEquals(1700000000000L, DevTools.parseTimestampMillis("1700000000000000000")) // ns
        assertEquals(1700000000123L, DevTools.parseTimestampMillis("1700000000.123")) // decimal s
        assertEquals(-1000L, DevTools.parseTimestampMillis("-1"))
        assertEquals(0L, DevTools.parseTimestampMillis("0"))
        assertEquals(0L, DevTools.parseTimestampMillis(" 0000 "))
        assertIllegalArgument { DevTools.parseTimestampMillis("") }
        assertIllegalArgument { DevTools.parseTimestampMillis("abc") }
        assertIllegalArgument { DevTools.parseTimestampMillis("1700000000.") }
        assertIllegalArgument { DevTools.parseTimestampMillis("1e9") }
        assertIllegalArgument { DevTools.parseTimestampMillis("12345678901234567890") } // 20 digits
    }

    @Test
    fun timestampFormatAndParseRoundTripUtc() {
        val utc = TimeZone.getTimeZone("UTC")
        assertEquals(
            "2023-11-14 22:13:20.000 UTC",
            DevTools.formatTimestamp(1700000000000L, utc),
        )
        assertEquals(
            1700000000000L,
            DevTools.parseDateTimeToMillis("2023-11-14 22:13:20", utc),
        )
        assertEquals(
            1700000000123L,
            DevTools.parseDateTimeToMillis("2023-11-14T22:13:20.123", utc),
        )
        assertEquals(
            DevTools.parseDateTimeToMillis("2023-11-14", utc),
            DevTools.parseDateTimeToMillis("2023-11-14 00:00", utc),
        )
        // Fraction digits scale: .5 == 500 ms.
        assertEquals(
            500L,
            DevTools.parseDateTimeToMillis("1970-01-01 00:00:00.5", utc),
        )
        // Same wall time in UTC+8 is 8h earlier in epoch millis.
        val shanghai = TimeZone.getTimeZone("Asia/Shanghai")
        assertEquals(
            1700000000000L - 8L * 3600 * 1000,
            DevTools.parseDateTimeToMillis("2023-11-14 22:13:20", shanghai),
        )
    }

    @Test
    fun timestampStrictErrors() {
        val utc = TimeZone.getTimeZone("UTC")
        assertIllegalArgument { DevTools.parseDateTimeToMillis("2023-02-30", utc) }
        assertIllegalArgument { DevTools.parseDateTimeToMillis("2023-13-01", utc) }
        assertIllegalArgument { DevTools.parseDateTimeToMillis("2023-11-14 24:00", utc) }
        assertIllegalArgument { DevTools.parseDateTimeToMillis("2023/11/14", utc) }
        assertIllegalArgument { DevTools.parseDateTimeToMillis("2023-11-14 22:13:60", utc) }
        // DST spring-forward gap in America/New_York: 2023-03-12 02:30 never happens.
        val newYork = TimeZone.getTimeZone("America/New_York")
        assertIllegalArgument { DevTools.parseDateTimeToMillis("2023-03-12 02:30", newYork) }
    }

    // ------------------------------------------------------------------
    // JSON
    // ------------------------------------------------------------------

    @Test
    fun jsonFormatAndMinify() {
        assertEquals(
            "{\n  \"a\": 1,\n  \"b\": [\n    true,\n    null\n  ]\n}",
            DevTools.jsonFormat("""{"a":1,"b":[true,null]}"""),
        )
        assertEquals(
            """{"a":1,"b":[true,null]}""",
            DevTools.jsonMinify("{\n  \"a\" : 1 , \"b\" : [ true , null ]\n}"),
        )
        assertEquals("{}", DevTools.jsonFormat("{}"))
        assertEquals("[]", DevTools.jsonFormat(" [ ] "))
        assertEquals("\"hi\"", DevTools.jsonFormat("\"hi\""))
        assertEquals(
            "{\n    \"a\": 1\n}",
            DevTools.jsonFormat("""{"a":1}""", indent = 4),
        )
    }

    @Test
    fun jsonPreservesLexemesOrderAndDuplicateKeys() {
        val input = """{"a":1.50e+2,"a":2,"b":0.10,"c":-0}"""
        assertEquals(input, DevTools.jsonMinify(input))
        val formatted = DevTools.jsonFormat(input)
        assertTrue(formatted.contains("1.50e+2"))
        assertEquals(2, formatted.split("\"a\"").size - 1)
        assertTrue(formatted.indexOf("1.50e+2") < formatted.indexOf("\"b\""))
    }

    @Test
    fun jsonStringEscapesNormalized() {
        // \/ unescaped, A decoded, unicode kept, control re-escaped.
        assertEquals(
            "\"a/bA中文\\n\\u0001\"",
            DevTools.jsonMinify("\"a\\/b\\u0041\\u4e2d\\u6587\\n\\u0001\""),
        )
        // Surrogate pair round-trips as the actual character.
        assertEquals("\"😀\"", DevTools.jsonMinify("\"\\ud83d\\ude00\""))
        assertIllegalArgument { DevTools.jsonMinify("\"\\ud83d\"") } // lone surrogate
        assertIllegalArgument { DevTools.jsonMinify("\"\\x\"") }
    }

    @Test
    fun jsonErrorPositionsAndCaps() {
        val error = assertIllegalArgument {
            DevTools.jsonFormat("{\n  \"a\": }")
        }
        assertTrue(error.message, error.message!!.contains("第 2 行"))
        assertIllegalArgument { DevTools.jsonFormat("") }
        assertIllegalArgument { DevTools.jsonFormat("{\"a\":1} extra") }
        assertIllegalArgument { DevTools.jsonFormat("[1,]") }
        assertIllegalArgument { DevTools.jsonFormat("{'a':1}") }
        assertIllegalArgument { DevTools.jsonFormat("01") }
        assertIllegalArgument { DevTools.jsonFormat("1.") }
        assertIllegalArgument { DevTools.jsonFormat("tru") }
        assertIllegalArgument { DevTools.jsonFormat("[".repeat(300) + "]".repeat(300)) } // depth cap
        assertIllegalArgument { DevTools.jsonFormat(" ".repeat(1_000_001)) } // input cap
        assertIllegalArgument { DevTools.jsonFormat("{}", indent = 17) }
    }

    // ------------------------------------------------------------------
    // Regex
    // ------------------------------------------------------------------

    @Test
    fun regexGroupsAndPositions() {
        val matches = DevTools.regexTest("""(\d+)-(\d+)""", "a 12-34 b 5-6")
        assertEquals(2, matches.size)
        assertEquals("12-34", matches[0].value)
        assertEquals(2, matches[0].start)
        assertEquals(7, matches[0].end)
        assertEquals(listOf("12", "34"), matches[0].groups)
        assertEquals(listOf("5", "6"), matches[1].groups)
        // Non-participating group is null.
        val optional = DevTools.regexTest("""(a)|(b)""", "b")
        assertEquals(listOf(null, "b"), optional[0].groups)
        assertTrue(DevTools.regexTest("zzz", "abc").isEmpty())
    }

    @Test
    fun regexFlags() {
        assertEquals(1, DevTools.regexTest("abc", "xxABCxx", ignoreCase = true).size)
        assertEquals(0, DevTools.regexTest("abc", "xxABCxx").size)
        assertEquals(2, DevTools.regexTest("^b", "a\nb\nb", multiline = true).size)
        assertEquals(0, DevTools.regexTest("^b", "a\nb\nb").size)
        assertEquals(1, DevTools.regexTest("a.b", "a\nb", dotAll = true).size)
        assertEquals(0, DevTools.regexTest("a.b", "a\nb").size)
    }

    @Test
    fun regexCapsAndInvalidPattern() {
        assertIllegalArgument { DevTools.regexTest("a".repeat(501), "a") }
        assertIllegalArgument { DevTools.regexTest("a", "a".repeat(20_001)) }
        assertIllegalArgument { DevTools.regexTest("a", "a".repeat(201)) } // >200 matches
        val error = assertIllegalArgument { DevTools.regexTest("(", "a") }
        assertTrue(error.message, error.message!!.contains("正则表达式无效"))
    }

    @Test
    fun regexCatastrophicGuardThrowsInsteadOfHanging() {
        val started = System.nanoTime()
        // Desktop JDK backtracks only quadratically here (~n^2/2 accesses),
        // so a long input is needed to trip the 2M guard; Android's ICU
        // engine is exponential and trips it far earlier. Either way the
        // guard must throw instead of hanging.
        val error = assertIllegalArgument {
            DevTools.regexTest("""(a+)+$""", "a".repeat(3000) + "b")
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(error.message, error.message!!.contains("正则执行超限"))
        assertTrue("guard took ${elapsedMs}ms", elapsedMs < 10_000)
    }

    // ------------------------------------------------------------------
    // Color
    // ------------------------------------------------------------------

    @Test
    fun colorHexForms() {
        val red = DevTools.parseColor("#FF0000")
        assertEquals(255, red.r); assertEquals(0, red.g); assertEquals(0, red.b)
        assertEquals(255, red.a)
        assertEquals("#FF0000", red.hex)
        assertEquals("rgb(255, 0, 0)", red.rgbText)
        assertEquals("hsl(0, 100%, 50%)", red.hslText)
        assertEquals("hsv(0, 100%, 100%)", red.hsvText)

        assertEquals("#FF0000", DevTools.parseColor("#f00").hex)
        val rgba = DevTools.parseColor("#F008") // RGBA: alpha last
        assertEquals(255, rgba.r)
        assertEquals(0x88, rgba.a)
        assertEquals("#88FF0000", rgba.hex) // emitted as #AARRGGBB
        val argb = DevTools.parseColor("#80FF0000") // AARRGGBB: alpha first
        assertEquals(0x80, argb.a)
        assertEquals(255, argb.r)
        assertEquals("#80FF0000", argb.hex)
    }

    @Test
    fun colorFunctionFormsAndConversions() {
        val steel = DevTools.parseColor("rgb(51, 102, 153)")
        assertEquals("#336699", steel.hex)
        assertEquals("hsl(210, 50%, 40%)", steel.hslText)
        assertEquals("hsv(210, 67%, 60%)", steel.hsvText)
        assertEquals("#336699", DevTools.parseColor("rgb(20%, 40%, 60%)").hex)
        assertEquals("#336699", DevTools.parseColor("rgb(51 102 153)").hex)
        assertEquals("#336699", DevTools.parseColor("hsl(210, 50%, 40%)").hex)
        assertEquals("#008000", DevTools.parseColor("hsl(120, 100%, 25%)").hex)
        assertEquals("#FF0000", DevTools.parseColor("hsl(360, 100%, 50%)").hex) // hue wraps
        assertEquals("#FF0000", DevTools.parseColor("hsl(-360deg, 100%, 50%)").hex)
        val translucent = DevTools.parseColor("rgba(255, 0, 0, 0.5)")
        assertEquals(128, translucent.a)
        assertEquals("rgba(255, 0, 0, 0.502)", translucent.rgbText)
        assertEquals(128, DevTools.parseColor("hsla(0, 100%, 50%, 50%)").a)
        assertEquals(128, DevTools.parseColor("rgb(255 0 0 / 0.5)").a)
    }

    @Test
    fun colorContrast() {
        val black = DevTools.parseColor("#000000")
        assertEquals(1.0, black.contrastBlack, 1e-9)
        assertEquals(21.0, black.contrastWhite, 1e-9)
        val white = DevTools.parseColor("#FFFFFF")
        assertEquals(21.0, white.contrastBlack, 1e-9)
        assertEquals(1.0, white.contrastWhite, 1e-9)
        val red = DevTools.parseColor("#FF0000")
        assertEquals(5.252, red.contrastBlack, 0.001)
        assertEquals(3.998, red.contrastWhite, 0.001)
        val steel = DevTools.parseColor("#336699")
        assertEquals(3.501, steel.contrastBlack, 0.001)
        assertEquals(5.998, steel.contrastWhite, 0.001)
    }

    @Test
    fun colorErrors() {
        assertIllegalArgument { DevTools.parseColor("") }
        assertIllegalArgument { DevTools.parseColor("#FF000") } // 5 digits
        assertIllegalArgument { DevTools.parseColor("#GGGGGG") }
        assertIllegalArgument { DevTools.parseColor("rgb(256, 0, 0)") }
        assertIllegalArgument { DevTools.parseColor("rgb(1, 2)") }
        assertIllegalArgument { DevTools.parseColor("rgba(1, 2, 3, 1.5)") }
        assertIllegalArgument { DevTools.parseColor("hsl(0, 101%, 50%)") }
        assertIllegalArgument { DevTools.parseColor("red") }
    }

    // ------------------------------------------------------------------
    // CIDR
    // ------------------------------------------------------------------

    @Test
    fun cidrIpv4Slash24() {
        val result = DevTools.cidr("192.168.1.10/24") // host bits masked
        assertEquals(4, result.version)
        assertEquals("192.168.1.0", result.network)
        assertEquals("192.168.1.255", result.lastAddress)
        assertEquals("192.168.1.1", result.firstHost)
        assertEquals("192.168.1.254", result.lastHost)
        assertEquals(24, result.prefix)
        assertEquals("256", result.totalAddresses)
        assertEquals("254", result.usableHosts)
        assertEquals("255.255.255.0", result.netmask)
    }

    @Test
    fun cidrIpv4Slash31And32() {
        val p2p = DevTools.cidr("10.0.0.1/31") // RFC 3021
        assertEquals("10.0.0.0", p2p.network)
        assertEquals("10.0.0.1", p2p.lastAddress)
        assertEquals("10.0.0.0", p2p.firstHost)
        assertEquals("10.0.0.1", p2p.lastHost)
        assertEquals("2", p2p.totalAddresses)
        assertEquals("2", p2p.usableHosts)
        assertEquals("255.255.255.254", p2p.netmask)

        val host = DevTools.cidr("10.0.0.5/32")
        assertEquals("10.0.0.5", host.network)
        assertEquals("10.0.0.5", host.lastAddress)
        assertEquals("10.0.0.5", host.firstHost)
        assertEquals("10.0.0.5", host.lastHost)
        assertEquals("1", host.totalAddresses)
        assertEquals("1", host.usableHosts)
        assertEquals("255.255.255.255", host.netmask)

        val all = DevTools.cidr("1.2.3.4/0")
        assertEquals("0.0.0.0", all.network)
        assertEquals("255.255.255.255", all.lastAddress)
        assertEquals("4294967296", all.totalAddresses)
        assertEquals("4294967294", all.usableHosts)
        assertEquals("0.0.0.0", all.netmask)
        // Missing prefix = host route.
        assertEquals(32, DevTools.cidr("10.0.0.5").prefix)
    }

    @Test
    fun cidrIpv6Slash64() {
        val result = DevTools.cidr("2001:db8::1/64")
        assertEquals(6, result.version)
        assertEquals("2001:db8::", result.network)
        assertEquals("2001:db8::ffff:ffff:ffff:ffff", result.lastAddress)
        assertEquals("2001:db8::1", result.firstHost)
        assertEquals("2001:db8::ffff:ffff:ffff:ffff", result.lastHost)
        assertEquals(64, result.prefix)
        assertEquals("18446744073709551616", result.totalAddresses)
        assertEquals("18446744073709551615", result.usableHosts)
        assertNull(result.netmask)
    }

    @Test
    fun cidrIpv6CanonicalForms() {
        assertEquals("::1", DevTools.cidr("0:0:0:0:0:0:0:1/128").network)
        assertEquals("::", DevTools.cidr("::/0").network)
        assertEquals(
            "ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
            DevTools.cidr("::/0").lastAddress,
        )
        // Single zero group is not compressed; longest run wins.
        assertEquals(
            "2001:db8:0:1:1:1:1:1",
            DevTools.cidr("2001:0db8:0000:0001:0001:0001:0001:0001/128").network,
        )
        // Embedded IPv4 tail.
        assertEquals("::ffff:c000:201", DevTools.cidr("::ffff:192.0.2.1/128").network)
        val p2p = DevTools.cidr("2001:db8::1/127")
        assertEquals("2001:db8::", p2p.network)
        assertEquals("2", p2p.usableHosts)
        assertEquals("2001:db8::", p2p.firstHost)
        assertEquals("2001:db8::1", p2p.lastHost)
    }

    @Test
    fun cidrErrors() {
        assertIllegalArgument { DevTools.cidr("") }
        assertIllegalArgument { DevTools.cidr("192.168.1.256/24") }
        assertIllegalArgument { DevTools.cidr("192.168.01.1/24") } // leading zero
        assertIllegalArgument { DevTools.cidr("192.168.1/24") }
        assertIllegalArgument { DevTools.cidr("192.168.1.1/33") }
        assertIllegalArgument { DevTools.cidr("192.168.1.1/-1") }
        assertIllegalArgument { DevTools.cidr("2001:db8::1/129") }
        assertIllegalArgument { DevTools.cidr("2001::db8::1/64") } // two ::
        assertIllegalArgument { DevTools.cidr("2001:db8:::1/64") }
        assertIllegalArgument { DevTools.cidr("gggg::/64") }
        assertIllegalArgument { DevTools.cidr("fe80::1%eth0/64") }
        assertIllegalArgument { DevTools.cidr("10.0.0.0/24/1") }
    }
}
