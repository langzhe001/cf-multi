package io.github.cfmulti.cf_multi.core

import java.security.SecureRandom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
