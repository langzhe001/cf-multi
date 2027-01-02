package io.github.cfmulti.cf_multi.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class VaultHardeningTest {

    @Test
    fun throttleDelaysEscalateAndCap() {
        assertEquals(0L, UnlockThrottle.delayAfterFailure(1))
        assertEquals(0L, UnlockThrottle.delayAfterFailure(2))
        assertEquals(5_000L, UnlockThrottle.delayAfterFailure(3))
        assertEquals(60_000L, UnlockThrottle.delayAfterFailure(6))
        assertEquals(1_800_000L, UnlockThrottle.delayAfterFailure(10))
        assertEquals(1_800_000L, UnlockThrottle.delayAfterFailure(100))
    }

    @Test
    fun throttleBlocksAndClockRollbackDoesNotShorten() {
        var state = UnlockThrottleState()
        repeat(3) { state = UnlockThrottle.onFailure(state, 1_000_000L) }
        assertEquals(5_000L, UnlockThrottle.remainingMillis(state, 1_000_000L))
        // Clock rolled back an hour: still blocked the full window.
        assertEquals(
            5_000L,
            UnlockThrottle.remainingMillis(state, 1_000_000L - 3_600_000L),
        )
        assertEquals(0L, UnlockThrottle.remainingMillis(state, 1_005_000L))
    }

    @Test
    fun throttleStateRoundTripAndCorruptFailsSafe() {
        val state = UnlockThrottleState(4, 123_456L, 100_000L)
        assertEquals(state, UnlockThrottleState.decode(state.encode()))
        assertEquals(UnlockThrottleState(), UnlockThrottleState.decode("junk"))
        assertEquals(UnlockThrottleState(), UnlockThrottleState.decode(null))
        assertEquals(
            UnlockThrottleState(),
            UnlockThrottleState.decode("-1|0|0"),
        )
    }

    @Test
    fun successResetsThrottle() {
        var state = UnlockThrottleState()
        repeat(5) { state = UnlockThrottle.onFailure(state, 10_000L) }
        val reset = UnlockThrottle.onSuccess(20_000L)
        assertEquals(0, reset.failures)
        assertEquals(0L, UnlockThrottle.remainingMillis(reset, 20_000L))
    }

    @Test
    fun integrityPinDecisions() {
        val a = "a".repeat(64)
        val b = "b".repeat(64)
        assertEquals(
            IntegrityDecision.PIN_FIRST_RUN,
            IntegrityPin.decide(null, a, ""),
        )
        assertEquals(IntegrityDecision.OK, IntegrityPin.decide(a, a, ""))
        assertEquals(
            IntegrityDecision.MISMATCH,
            IntegrityPin.decide(a, b, ""),
        )
        // Baked expectation wins over TOFU even on first run.
        assertEquals(IntegrityDecision.OK, IntegrityPin.decide(null, a, a))
        assertEquals(
            IntegrityDecision.MISMATCH,
            IntegrityPin.decide(a, a, b),
        )
        assertEquals(
            IntegrityDecision.UNREADABLE,
            IntegrityPin.decide(a, null, ""),
        )
        assertEquals(
            IntegrityDecision.UNREADABLE,
            IntegrityPin.decide(a, "not-hex", ""),
        )
        // Colon/uppercase forms normalize.
        val colon = a.chunked(2).joinToString(":").uppercase()
        assertEquals(IntegrityDecision.OK, IntegrityPin.decide(colon, a, ""))
    }

    @Test
    fun wipeZeroesArraysEvenOnFailure() {
        val chars = "secret".toCharArray()
        try {
            Wipe.withWipedChars("secret") { copy ->
                assertTrue(copy.contentEquals(chars))
                throw IllegalStateException("boom")
            }
            fail("expected throw")
        } catch (e: IllegalStateException) {
            // expected
        }
        val bytes = byteArrayOf(1, 2, 3)
        Wipe.bytes(bytes)
        assertTrue(bytes.all { it == 0.toByte() })
        val wiped = "hunter2".toCharArray()
        Wipe.chars(wiped)
        assertTrue(wiped.all { it == '\u0000' })
    }

    @Test
    fun clipboardPolicyIs15Seconds() {
        assertEquals(15_000L, ClipboardPolicy.AUTO_CLEAR_MILLIS)
    }

    @Test
    fun charArrayDeriveMatchesStringDerive() {
        val salt = ByteArray(16) { it.toByte() }
        val fromString = PassphraseEnvelope.deriveKey(
            "correct horse battery", salt, 100_000,
        )
        val chars = "correct horse battery".toCharArray()
        val fromChars = PassphraseEnvelope.deriveKey(chars, salt, 100_000)
        try {
            assertTrue(fromString.contentEquals(fromChars))
        } finally {
            Wipe.bytes(fromString)
            Wipe.bytes(fromChars)
            Wipe.chars(chars)
        }
    }

    @Test
    fun charArrayPolicyRejectsWeak() {
        try {
            PassphraseEnvelope.enforcePassphrasePolicy("short".toCharArray())
            fail("expected rejection")
        } catch (e: NativeCryptoException) {
            // expected
        }
        try {
            PassphraseEnvelope.enforcePassphrasePolicy(
                "aaaaaaaaaaaa".toCharArray(),
            )
            fail("expected rejection")
        } catch (e: NativeCryptoException) {
            // expected
        }
    }
}
