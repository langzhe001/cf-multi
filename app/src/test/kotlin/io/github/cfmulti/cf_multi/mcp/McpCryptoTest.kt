package io.github.cfmulti.cf_multi.mcp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec

class McpCryptoTest {

    private val now = 1_800_000_000_000L

    private fun sessionKeys(): Pair<ByteArray, ByteArray> {
        val alice = McpCrypto.generateKeyPair()
        val bob = McpCrypto.generateKeyPair()
        val aliceSecret = McpCrypto.ecdh(alice.private, bob.public)
        val bobSecret = McpCrypto.ecdh(bob.private, alice.public)
        assertArrayEquals(aliceSecret, bobSecret)
        assertEquals(32, aliceSecret.size)
        val keyA = McpCrypto.deriveSessionKey(aliceSecret)
        val keyB = McpCrypto.deriveSessionKey(bobSecret)
        McpCrypto.wipe(aliceSecret)
        McpCrypto.wipe(bobSecret)
        return keyA to keyB
    }

    // --- Keypair / ECDH ----------------------------------------------------

    @Test
    fun keypairIsP256AndPublicKeyRoundTrips() {
        val pair = McpCrypto.generateKeyPair()
        val bytes = McpCrypto.publicKeyBytes(pair.public)
        val decoded = McpCrypto.decodePublicKey(bytes)
        assertArrayEquals(bytes, McpCrypto.publicKeyBytes(decoded))
        // Distinct keypairs, distinct keys.
        val other = McpCrypto.generateKeyPair()
        assertFalse(
            McpCrypto.publicKeyBytes(other.public).contentEquals(bytes),
        )
    }

    @Test
    fun ecdhAgreesAndSessionKeysMatch() {
        val (keyA, keyB) = sessionKeys()
        assertEquals(32, keyA.size)
        assertArrayEquals(keyA, keyB)
        // A third party derives a different key.
        val alice = McpCrypto.generateKeyPair()
        val eve = McpCrypto.generateKeyPair()
        val eveKey = McpCrypto.deriveSessionKey(
            McpCrypto.ecdh(eve.private, alice.public),
        )
        assertFalse(eveKey.contentEquals(keyA))
        // Salt binds derivation: same secret, different salt, new key.
        val secret = ByteArray(32) { it.toByte() }
        assertFalse(
            McpCrypto.deriveSessionKey(secret, byteArrayOf(1))
                .contentEquals(McpCrypto.deriveSessionKey(secret, byteArrayOf(2))),
        )
    }

    @Test
    fun decodePublicKeyRejectsGarbageAndOtherCurves() {
        assertCryptoFails { McpCrypto.decodePublicKey(ByteArray(0)) }
        assertCryptoFails { McpCrypto.decodePublicKey(byteArrayOf(1, 2, 3)) }
        val p384 = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp384r1"))
        }.generateKeyPair()
        assertCryptoFails {
            McpCrypto.decodePublicKey(p384.public.encoded)
        }
        assertCryptoFails { McpCrypto.publicKeyBytes(p384.public) }
        val rsa = KeyPairGenerator.getInstance("RSA").apply {
            initialize(2048)
        }.generateKeyPair()
        assertCryptoFails { McpCrypto.decodePublicKey(rsa.public.encoded) }
        assertCryptoFails { McpCrypto.publicKeyBytes(rsa.public) }
        // ECDH refuses a non-P-256 peer before touching the private key.
        val alice = McpCrypto.generateKeyPair()
        assertCryptoFails { McpCrypto.ecdh(alice.private, p384.public) }
    }

    // --- HKDF ----------------------------------------------------------------

    @Test
    fun hkdfMatchesRfc5869Vectors() {
        // RFC 5869 test case 1 (SHA-256).
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d" +
                "56ecc4c5bf34007208d5b887185865",
            hex(
                McpCrypto.hkdfSha256(
                    ByteArray(22) { 0x0b },
                    ByteArray(13) { it.toByte() },
                    ByteArray(10) { (0xf0 + it).toByte() },
                    42,
                ),
            ),
        )
        // RFC 5869 test case 3: salt and info absent.
        assertEquals(
            "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e" +
                "5f3c738d2d9d201395faa4b61a96c8",
            hex(
                McpCrypto.hkdfSha256(
                    ByteArray(22) { 0x0b }, null, null, 42,
                ),
            ),
        )
        // Empty salt/info behave like absent ones.
        assertArrayEquals(
            McpCrypto.hkdfSha256(ByteArray(22) { 0x0b }, null, null, 42),
            McpCrypto.hkdfSha256(
                ByteArray(22) { 0x0b }, ByteArray(0), ByteArray(0), 42,
            ),
        )
    }

    @Test
    fun hkdfLengthAndInputBounds() {
        val ikm = ByteArray(32) { 1 }
        assertEquals(1, McpCrypto.hkdfSha256(ikm, null, null, 1).size)
        assertEquals(
            255 * 32,
            McpCrypto.hkdfSha256(ikm, null, null, 255 * 32).size,
        )
        assertIllegalArgument { McpCrypto.hkdfSha256(ikm, null, null, 0) }
        assertIllegalArgument {
            McpCrypto.hkdfSha256(ikm, null, null, 255 * 32 + 1)
        }
        assertIllegalArgument {
            McpCrypto.hkdfSha256(ByteArray(0), null, null, 32)
        }
        // Prefix property: shorter OKM is a prefix of longer OKM.
        val short = McpCrypto.hkdfSha256(ikm, null, null, 16)
        val long = McpCrypto.hkdfSha256(ikm, null, null, 64)
        assertArrayEquals(short, long.copyOf(16))
    }

    // --- Seal / open -----------------------------------------------------------

    @Test
    fun sealOpenRoundTrip() {
        val (keyA, keyB) = sessionKeys()
        val plaintext = """{"method":"ping","params":{"n":1}}"""
            .toByteArray(Charsets.UTF_8)
        val sealed = McpCrypto.seal(keyA, plaintext, "route-1", 1, now)
        assertEquals(12, sealed.nonce.size)
        assertEquals(plaintext.size + 16, sealed.ciphertext.size)
        assertArrayEquals(plaintext, McpCrypto.open(keyB, sealed))
        // Empty and unicode plaintexts.
        val empty = McpCrypto.seal(keyA, ByteArray(0), "route-1", 2, now)
        assertArrayEquals(ByteArray(0), McpCrypto.open(keyB, empty))
        val unicode = "配对成功 ✓".toByteArray(Charsets.UTF_8)
        val sealedUnicode = McpCrypto.seal(keyA, unicode, "route-1", 3, now)
        assertArrayEquals(unicode, McpCrypto.open(keyB, sealedUnicode))
    }

    @Test
    fun sealUsesFreshNoncePerMessage() {
        val (keyA, _) = sessionKeys()
        val plaintext = "same".toByteArray()
        val first = McpCrypto.seal(keyA, plaintext, "route-1", 1, now)
        val second = McpCrypto.seal(keyA, plaintext, "route-1", 1, now)
        assertFalse(first.nonce.contentEquals(second.nonce))
        assertFalse(first.ciphertext.contentEquals(second.ciphertext))
    }

    @Test
    fun openRejectsTamperingAndWrongKey() {
        val (keyA, keyB) = sessionKeys()
        val sealed = McpCrypto.seal(
            keyA, "secret".toByteArray(), "route-1", 7, now,
        )
        fun variant(
            routingId: String = sealed.routingId,
            counter: Long = sealed.counter,
            timestampMillis: Long = sealed.timestampMillis,
            nonce: ByteArray = sealed.nonce,
            ciphertext: ByteArray = sealed.ciphertext,
        ) = SealedMessage(routingId, counter, timestampMillis, nonce, ciphertext)

        val badCiphertext = sealed.ciphertext.copyOf()
            .also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertCryptoFails {
            McpCrypto.open(keyB, variant(ciphertext = badCiphertext))
        }
        val badTag = sealed.ciphertext.copyOf()
            .also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertCryptoFails { McpCrypto.open(keyB, variant(ciphertext = badTag)) }
        val badNonce = sealed.nonce.copyOf()
            .also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertCryptoFails { McpCrypto.open(keyB, variant(nonce = badNonce)) }
        // AAD-bound metadata cannot be rewritten in transit.
        assertCryptoFails { McpCrypto.open(keyB, variant(routingId = "route-2")) }
        assertCryptoFails { McpCrypto.open(keyB, variant(counter = 8)) }
        assertCryptoFails {
            McpCrypto.open(keyB, variant(timestampMillis = now + 1000))
        }
        val wrongKey = ByteArray(32) { 9 }
        assertCryptoFails { McpCrypto.open(wrongKey, sealed) }
        // Truncated ciphertext / bad nonce shape.
        assertIllegalArgument {
            McpCrypto.open(
                keyB, variant(ciphertext = sealed.ciphertext.copyOf(15)),
            )
        }
        assertIllegalArgument {
            McpCrypto.open(keyB, variant(nonce = ByteArray(8)))
        }
    }

    @Test
    fun sealOpenValidateArguments() {
        val (keyA, _) = sessionKeys()
        assertIllegalArgument {
            McpCrypto.seal(ByteArray(16), ByteArray(0), "r", 1, now)
        }
        assertIllegalArgument {
            McpCrypto.seal(keyA, ByteArray(0), "", 1, now)
        }
        assertIllegalArgument {
            McpCrypto.seal(keyA, ByteArray(0), "r", -1, now)
        }
        assertIllegalArgument {
            McpCrypto.seal(keyA, ByteArray(0), "r", 1, 0)
        }
        assertIllegalArgument {
            McpCrypto.seal(keyA, ByteArray(0), "x".repeat(257), 1, now)
        }
    }

    @Test
    fun aadFieldBoundariesAreUnambiguous() {
        // Length-prefixed routingId: shifting bytes between fields
        // cannot collide.
        assertFalse(
            McpCrypto.aad("ab", 1, now)
                .contentEquals(McpCrypto.aad("a", 1, now)),
        )
        assertFalse(
            McpCrypto.aad("route", 1, now)
                .contentEquals(McpCrypto.aad("route", 2, now)),
        )
        assertFalse(
            McpCrypto.aad("route", 1, now)
                .contentEquals(McpCrypto.aad("route", 1, now + 1)),
        )
        assertArrayEquals(
            McpCrypto.aad("route", 1, now),
            McpCrypto.aad("route", 1, now),
        )
    }

    // --- Replay guard ----------------------------------------------------------

    @Test
    fun replayGuardMonotonicCounterAndWindow() {
        val guard = ReplayGuard()
        assertEquals(-1L, guard.lastAcceptedCounter)
        assertTrue(guard.accept(0, now, now))
        assertFalse(guard.accept(0, now, now)) // replay
        assertTrue(guard.accept(5, now, now)) // gap is fine
        assertFalse(guard.accept(3, now, now)) // goes backwards
        assertFalse(guard.accept(5, now, now)) // replay of last
        assertEquals(5L, guard.lastAcceptedCounter)
        // Exactly at the 5-minute boundary: accepted both ways.
        assertTrue(guard.accept(6, now - 300_000, now))
        assertTrue(guard.accept(7, now + 300_000, now))
        // One millisecond beyond: rejected, counter not burned.
        assertFalse(guard.accept(8, now - 300_001, now))
        assertFalse(guard.accept(8, now + 300_001, now))
        assertEquals(7L, guard.lastAcceptedCounter)
        assertTrue(guard.accept(8, now, now))
        // Nonsense values never accepted.
        assertFalse(guard.accept(-1, now, now))
        assertFalse(guard.accept(9, 0, now))
        assertFalse(guard.accept(9, Long.MAX_VALUE, now))
    }

    @Test
    fun replayGuardRestoresFromPersistedCounter() {
        val guard = ReplayGuard(initialCounter = 41)
        assertFalse(guard.accept(41, now, now))
        assertTrue(guard.accept(42, now, now))
        assertIllegalArgument { ReplayGuard(windowMillis = 0) }
        assertIllegalArgument { ReplayGuard(initialCounter = -2) }
    }

    @Test
    fun openWithGuardRejectsReplayAndForgedPacketsDoNotBurnCounter() {
        val (keyA, keyB) = sessionKeys()
        val guard = ReplayGuard()
        val sealed = McpCrypto.seal(
            keyA, "hello".toByteArray(), "route-1", 1, now,
        )
        assertArrayEquals(
            "hello".toByteArray(),
            McpCrypto.open(keyB, sealed, guard, now),
        )
        assertReplayFails { McpCrypto.open(keyB, sealed, guard, now) }
        // Forged packet with a huge counter fails authentication first
        // and must not advance the guard.
        val forged = SealedMessage(
            "route-1", 999, now, sealed.nonce, sealed.ciphertext,
        )
        assertCryptoFails { McpCrypto.open(keyB, forged, guard, now) }
        assertEquals(1L, guard.lastAcceptedCounter)
        // Stale authentic message rejected by the guard.
        val stale = McpCrypto.seal(
            keyA, "old".toByteArray(), "route-1", 2, now - 600_000,
        )
        assertReplayFails { McpCrypto.open(keyB, stale, guard, now) }
        assertEquals(1L, guard.lastAcceptedCounter)
    }

    // --- Fingerprint / pairing code ---------------------------------------------

    @Test
    fun fingerprintFormatAndKnownVector() {
        // SHA-256("abc") grouped in 4s.
        assertEquals(
            "BA78 16BF 8F01 CFEA 4141 40DE 5DAE 2223 " +
                "B003 61A3 9617 7A9C B410 FF61 F200 15AD",
            McpCrypto.fingerprintOfBytes("abc".toByteArray()),
        )
        val pair = McpCrypto.generateKeyPair()
        val fingerprint = McpCrypto.fingerprint(pair.public)
        assertTrue(
            fingerprint.matches(Regex("([0-9A-F]{4} ){15}[0-9A-F]{4}")),
        )
        // Same key via pairing-code round-trip: same fingerprint.
        val decoded = McpCrypto.decodePairingCode(
            McpCrypto.encodePairingCode(pair.public),
        )
        assertEquals(fingerprint, McpCrypto.fingerprint(decoded))
        val other = McpCrypto.generateKeyPair()
        assertFalse(fingerprint == McpCrypto.fingerprint(other.public))
    }

    @Test
    fun pairingCodeRoundTripAndShape() {
        val pair = McpCrypto.generateKeyPair()
        val code = McpCrypto.encodePairingCode(pair.public)
        assertTrue(code.startsWith(McpCrypto.PAIRING_CODE_PREFIX))
        val body = code.substring(McpCrypto.PAIRING_CODE_PREFIX.length)
        assertTrue(body.matches(Regex("[A-Za-z0-9_-]+")))
        assertFalse(body.contains('='))
        assertFalse(body.contains('+'))
        assertFalse(body.contains('/'))
        val decoded = McpCrypto.decodePairingCode(code)
        assertArrayEquals(
            McpCrypto.publicKeyBytes(pair.public),
            McpCrypto.publicKeyBytes(decoded),
        )
        // Surrounding whitespace from copy/paste is tolerated.
        assertArrayEquals(
            McpCrypto.publicKeyBytes(pair.public),
            McpCrypto.publicKeyBytes(
                McpCrypto.decodePairingCode("  $code\n"),
            ),
        )
    }

    @Test
    fun pairingCodeRejectsMalformedInput() {
        val pair = McpCrypto.generateKeyPair()
        val code = McpCrypto.encodePairingCode(pair.public)
        assertCryptoFails { McpCrypto.decodePairingCode("") }
        assertCryptoFails { McpCrypto.decodePairingCode("cfmcp2." + code.drop(7)) }
        assertCryptoFails { McpCrypto.decodePairingCode(code.drop(7)) }
        assertCryptoFails { McpCrypto.decodePairingCode(code + "=") }
        assertCryptoFails { McpCrypto.decodePairingCode(code + "!") }
        assertCryptoFails { McpCrypto.decodePairingCode(code.dropLast(4)) }
        assertCryptoFails {
            McpCrypto.decodePairingCode(McpCrypto.PAIRING_CODE_PREFIX)
        }
        // Valid base64url, but not a P-256 key.
        assertCryptoFails {
            McpCrypto.decodePairingCode(
                McpCrypto.PAIRING_CODE_PREFIX +
                    McpCrypto.base64UrlEncode("not a key".toByteArray()),
            )
        }
        val p384 = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp384r1"))
        }.generateKeyPair()
        assertCryptoFails {
            McpCrypto.decodePairingCode(
                McpCrypto.PAIRING_CODE_PREFIX +
                    McpCrypto.base64UrlEncode(p384.public.encoded),
            )
        }
    }

    @Test
    fun base64UrlKnownVectorsAndStrictness() {
        assertEquals("", McpCrypto.base64UrlEncode(ByteArray(0)))
        assertEquals("Zg", McpCrypto.base64UrlEncode("f".toByteArray()))
        assertEquals("Zm8", McpCrypto.base64UrlEncode("fo".toByteArray()))
        assertEquals("Zm9v", McpCrypto.base64UrlEncode("foo".toByteArray()))
        // Bytes that produce '+'/'/' in standard base64 give '-'/'_'.
        assertEquals(
            "-_8",
            McpCrypto.base64UrlEncode(byteArrayOf(0xFB.toByte(), 0xFF.toByte())),
        )
        val data = ByteArray(256) { it.toByte() }
        assertArrayEquals(
            data,
            McpCrypto.base64UrlDecodeStrict(McpCrypto.base64UrlEncode(data)),
        )
        for (bad in listOf("", "Z", "Zg==", "Z g", "Zh", "Zm9v!", "+/8=")) {
            assertEquals(null, McpCrypto.base64UrlDecodeStrict(bad))
        }
    }

    // --- Constant-time compare / Keystore guard --------------------------------

    @Test
    fun constantTimeEqualsSemantics() {
        assertTrue(
            McpCrypto.constantTimeEquals(byteArrayOf(1, 2), byteArrayOf(1, 2)),
        )
        assertFalse(
            McpCrypto.constantTimeEquals(byteArrayOf(1, 2), byteArrayOf(1, 3)),
        )
        assertFalse(
            McpCrypto.constantTimeEquals(byteArrayOf(1, 2), byteArrayOf(1)),
        )
        assertTrue(McpCrypto.constantTimeEquals(ByteArray(0), ByteArray(0)))
        assertTrue(McpCrypto.constantTimeEquals("abc", "abc"))
        assertFalse(McpCrypto.constantTimeEquals("abc", "abd"))
        assertFalse(McpCrypto.constantTimeEquals("abc", "abcd"))
    }

    @Test
    fun keystoreIdentityFailsClosedOffDevice() {
        // Host JVM has no Android Keystore: unavailable, never a
        // silent software-key fallback. (On-device behavior is
        // covered by main-side device verification.)
        val identity = McpKeystoreIdentity()
        assertFalse(identity.isAvailable())
        assertCryptoFails { identity.getOrCreateKeyPair() }
        assertCryptoFails { identity.delete() }
    }

    // --- Helpers -----------------------------------------------------------------

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    private fun assertIllegalArgument(block: () -> Unit) {
        try {
            block()
            fail("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    private fun assertCryptoFails(block: () -> Unit) {
        try {
            block()
            fail("expected McpCryptoException")
        } catch (expected: McpCryptoException) {
            // expected
        }
    }

    private fun assertReplayFails(block: () -> Unit) {
        try {
            block()
            fail("expected McpReplayException")
        } catch (expected: McpReplayException) {
            // expected
        }
    }
}
