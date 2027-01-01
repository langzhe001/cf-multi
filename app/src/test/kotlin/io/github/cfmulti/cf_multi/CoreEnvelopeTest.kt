package io.github.cfmulti.cf_multi

import io.github.cfmulti.cf_multi.core.Base64Codec
import io.github.cfmulti.cf_multi.core.EnvelopeCodec
import io.github.cfmulti.cf_multi.core.NativeCryptoException
import io.github.cfmulti.cf_multi.core.PassphraseEnvelope
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CoreEnvelopeTest {

    // --- Keystore envelope framing (EnvelopeCodec) -----------------------

    @Test
    fun frameRoundTrip() {
        val iv = ByteArray(12) { it.toByte() }
        val ciphertext = ByteArray(32) { (it * 7).toByte() }
        val frame = EnvelopeCodec.encode(iv, ciphertext)
        assertEquals(1, frame[0].toInt())
        assertEquals(12, frame[1].toInt())
        val decoded = EnvelopeCodec.decode(frame)
        assertArrayEquals(iv, decoded.iv)
        assertArrayEquals(ciphertext, decoded.ciphertext)
    }

    @Test
    fun frameRejectsBadVersionTruncationAndShortIv() {
        val iv = ByteArray(12)
        val frame = EnvelopeCodec.encode(iv, ByteArray(16))
        val badVersion = frame.copyOf().also { it[0] = 2 }
        assertIllegalArgument { EnvelopeCodec.decode(badVersion) }
        assertIllegalArgument { EnvelopeCodec.decode(ByteArray(0)) }
        assertIllegalArgument { EnvelopeCodec.decode(byteArrayOf(1, 12)) }
        assertIllegalArgument {
            EnvelopeCodec.decode(frame.copyOf(frame.size - 1))
        }
        // Header lies about IV length.
        val lying = frame.copyOf().also { it[1] = 16 }
        assertIllegalArgument { EnvelopeCodec.decode(lying.copyOf(20)) }
        assertIllegalArgument { EnvelopeCodec.encode(ByteArray(8), ByteArray(16)) }
        assertIllegalArgument { EnvelopeCodec.encode(ByteArray(12), ByteArray(15)) }
    }

    // --- Base64 ----------------------------------------------------------

    @Test
    fun base64KnownVectorsAndStrictness() {
        assertEquals("", Base64Codec.encode(ByteArray(0)))
        assertEquals("Zg==", Base64Codec.encode("f".toByteArray()))
        assertEquals("Zm8=", Base64Codec.encode("fo".toByteArray()))
        assertEquals("Zm9v", Base64Codec.encode("foo".toByteArray()))
        assertEquals("aGVsbG8=", Base64Codec.encode("hello".toByteArray()))
        assertArrayEquals("hello".toByteArray(), Base64Codec.decode("aGVsbG8="))

        val data = ByteArray(256) { it.toByte() }
        val encoded = Base64Codec.encode(data)
        assertEquals(-1, encoded.indexOf('\n')) // NO_WRAP equivalent
        assertArrayEquals(data, Base64Codec.decode(encoded))

        for (bad in listOf("Zg=", "Zg==\n", "Z g==", "Zh==", "====", "Zm9v!")) {
            assertIllegalArgument { Base64Codec.decode(bad) }
        }
    }

    // --- Passphrase envelope ---------------------------------------------

    private val passphrase = "correct horse battery"
    private val plaintext = """{"accounts":[{"label":"主账号"}]}"""

    @Test
    fun passphraseRoundTripAndContractFields() {
        val envelope = PassphraseEnvelope.encrypt(plaintext, passphrase)
        assertEquals(plaintext, PassphraseEnvelope.decrypt(envelope, passphrase))
        assertTrue(envelope.contains(""""format":"cf-multi.credentials""""))
        assertTrue(envelope.contains(""""version":1"""))
        assertTrue(envelope.contains(""""algorithm":"PBKDF2-HMAC-SHA256""""))
        assertTrue(envelope.contains(""""iterations":310000"""))
        assertTrue(envelope.contains(""""algorithm":"AES-256-GCM""""))
        assertTrue(envelope.contains(""""salt":""""))
        assertTrue(envelope.contains(""""nonce":""""))
        assertTrue(envelope.contains(""""ciphertext":""""))
        assertFalse(envelope.contains("主账号"))
        // Fresh salt+nonce per encryption.
        assertFalse(envelope == PassphraseEnvelope.encrypt(plaintext, passphrase))
    }

    @Test
    fun wrongPassphraseAndTamperingFailClosed() {
        val envelope = PassphraseEnvelope.encrypt(plaintext, passphrase)
        assertCryptoFails {
            PassphraseEnvelope.decrypt(envelope, "wrong horse battery!")
        }
        // Flip a ciphertext character (keeping valid base64 shape).
        val marker = """"ciphertext":""""
        val start = envelope.indexOf(marker) + marker.length
        val flipped = if (envelope[start] == 'A') 'B' else 'A'
        val tampered = envelope.substring(0, start) + flipped +
            envelope.substring(start + 1)
        assertCryptoFails { PassphraseEnvelope.decrypt(tampered, passphrase) }
    }

    @Test
    fun passphrasePolicyEnforcedOnBothSides() {
        assertBadArgs { PassphraseEnvelope.encrypt(plaintext, "short") }
        assertBadArgs { PassphraseEnvelope.encrypt(plaintext, "12345678901") }
        assertBadArgs { PassphraseEnvelope.encrypt(plaintext, "aaaaaaaaaaaa") }
        val envelope = PassphraseEnvelope.encrypt(plaintext, "abcd1234!@#x")
        assertEquals(
            plaintext,
            PassphraseEnvelope.decrypt(envelope, "abcd1234!@#x"),
        )
        assertBadArgs { PassphraseEnvelope.decrypt(envelope, "short") }
    }

    @Test
    fun malformedEnvelopesRejected() {
        assertCryptoFails { PassphraseEnvelope.decrypt("not json", passphrase) }
        assertCryptoFails { PassphraseEnvelope.decrypt("{}", passphrase) }
        assertCryptoFails { PassphraseEnvelope.decrypt("[]", passphrase) }
        // Weakened KDF iterations must not be honored.
        val weak = PassphraseEnvelope.encrypt(plaintext, passphrase)
            .replace(""""iterations":310000""", """"iterations":1000""")
        assertCryptoFails { PassphraseEnvelope.decrypt(weak, passphrase) }
        // Wrong format / version.
        val wrongFormat = PassphraseEnvelope.encrypt(plaintext, passphrase)
            .replace("cf-multi.credentials", "cf-multi.metadata")
        assertCryptoFails { PassphraseEnvelope.decrypt(wrongFormat, passphrase) }
        val wrongVersion = PassphraseEnvelope.encrypt(plaintext, passphrase)
            .replace(""""version":1""", """"version":2""")
        assertCryptoFails { PassphraseEnvelope.decrypt(wrongVersion, passphrase) }
    }

    @Test
    fun pbkdf2MatchesPublishedVectors() {
        // RFC 7914 PBKDF2-HMAC-SHA256 vectors, dkLen truncated to 32.
        assertEquals(
            "120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b",
            hex(
                PassphraseEnvelope.deriveKey(
                    "password", "salt".toByteArray(), 1,
                ),
            ),
        )
        assertEquals(
            "ae4d0c95af6b46d32d0adff928f06dd02a303f8ef3c251dfd6e2d85a95474c43",
            hex(
                PassphraseEnvelope.deriveKey(
                    "password", "salt".toByteArray(), 2,
                ),
            ),
        )
        assertEquals(
            "c5e478d59288c841aa530db6845c4c8d962893a001ce4e11a4963873aa98134a",
            hex(
                PassphraseEnvelope.deriveKey(
                    "password", "salt".toByteArray(), 4096,
                ),
            ),
        )
    }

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
            fail("expected NativeCryptoException CRYPTO_FAILED")
        } catch (e: NativeCryptoException) {
            assertEquals(NativeCryptoException.CRYPTO_FAILED, e.code)
        }
    }

    private fun assertBadArgs(block: () -> Unit) {
        try {
            block()
            fail("expected NativeCryptoException BAD_ARGS")
        } catch (e: NativeCryptoException) {
            assertEquals(NativeCryptoException.BAD_ARGS, e.code)
        }
    }
}
