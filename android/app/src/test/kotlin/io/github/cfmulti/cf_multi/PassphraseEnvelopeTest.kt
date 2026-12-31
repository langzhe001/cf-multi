package io.github.cfmulti.cf_multi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PassphraseEnvelopeTest {

    private val passphrase = "correct horse battery staple"
    private val plaintext = """{"accounts":[{"id":"a1","label":"主账号 🔐"}]}"""

    @Test
    fun roundTripPreservesUnicodePlaintext() {
        val envelope = PassphraseEnvelope.encrypt(plaintext, passphrase)
        assertEquals(plaintext, PassphraseEnvelope.decrypt(envelope, passphrase))
    }

    @Test
    fun envelopeCarriesContractFields() {
        val envelope = PassphraseEnvelope.encrypt(plaintext, passphrase)
        assertTrue(envelope.contains("\"format\":\"cf-multi.credentials\""))
        assertTrue(envelope.contains("\"version\":1"))
        assertTrue(envelope.contains("\"algorithm\":\"PBKDF2-HMAC-SHA256\""))
        assertTrue(envelope.contains("\"iterations\":310000"))
        assertTrue(envelope.contains("\"algorithm\":\"AES-256-GCM\""))
        assertTrue(envelope.contains("\"salt\":\""))
        assertTrue(envelope.contains("\"nonce\":\""))
        assertTrue(envelope.contains("\"ciphertext\":\""))
        // Plaintext must not leak into the envelope.
        assertFalse(envelope.contains("主账号"))
    }

    @Test
    fun eachEncryptionUsesFreshSaltAndNonce() {
        val first = PassphraseEnvelope.encrypt(plaintext, passphrase)
        val second = PassphraseEnvelope.encrypt(plaintext, passphrase)
        assertFalse(first == second)
    }

    @Test
    fun wrongPassphraseFails() {
        val envelope = PassphraseEnvelope.encrypt(plaintext, passphrase)
        assertCryptoFails {
            PassphraseEnvelope.decrypt(envelope, "wrong horse battery staple")
        }
    }

    @Test
    fun tamperedCiphertextFails() {
        val envelope = PassphraseEnvelope.encrypt(plaintext, passphrase)
        assertCryptoFails {
            PassphraseEnvelope.decrypt(flipFieldChar(envelope, "ciphertext"), passphrase)
        }
    }

    @Test
    fun tamperedSaltFails() {
        val envelope = PassphraseEnvelope.encrypt(plaintext, passphrase)
        assertCryptoFails {
            PassphraseEnvelope.decrypt(flipFieldChar(envelope, "salt"), passphrase)
        }
    }

    @Test
    fun tamperedNonceFails() {
        val envelope = PassphraseEnvelope.encrypt(plaintext, passphrase)
        assertCryptoFails {
            PassphraseEnvelope.decrypt(flipFieldChar(envelope, "nonce"), passphrase)
        }
    }

    @Test
    fun shortPassphraseRejectedOnEncryptAndDecrypt() {
        assertBadArgs { PassphraseEnvelope.encrypt(plaintext, "short") }
        assertBadArgs { PassphraseEnvelope.encrypt(plaintext, "12345678901") } // 11
        val envelope = PassphraseEnvelope.encrypt(plaintext, passphrase)
        assertBadArgs { PassphraseEnvelope.decrypt(envelope, "short") }
    }

    @Test
    fun repeatedCharacterPassphraseRejected() {
        assertBadArgs { PassphraseEnvelope.encrypt(plaintext, "aaaaaaaaaaaa") }
    }

    @Test
    fun exactlyTwelveCharactersAccepted() {
        val envelope = PassphraseEnvelope.encrypt(plaintext, "abcd1234!@#x")
        assertEquals(plaintext, PassphraseEnvelope.decrypt(envelope, "abcd1234!@#x"))
    }

    @Test
    fun malformedEnvelopesRejected() {
        assertCryptoFails { PassphraseEnvelope.decrypt("not json", passphrase) }
        assertCryptoFails { PassphraseEnvelope.decrypt("{}", passphrase) }
        assertCryptoFails { PassphraseEnvelope.decrypt("[]", passphrase) }
        val envelope = PassphraseEnvelope.encrypt(plaintext, passphrase)
        // Wrong format / version / algorithms must not be negotiated down.
        assertCryptoFails {
            PassphraseEnvelope.decrypt(
                envelope.replace("cf-multi.credentials", "cf-multi.metadata"),
                passphrase,
            )
        }
        assertCryptoFails {
            PassphraseEnvelope.decrypt(
                envelope.replace("\"version\":1", "\"version\":2"),
                passphrase,
            )
        }
        assertCryptoFails {
            PassphraseEnvelope.decrypt(
                envelope.replace("PBKDF2-HMAC-SHA256", "PBKDF2-HMAC-SHA1"),
                passphrase,
            )
        }
        assertCryptoFails {
            PassphraseEnvelope.decrypt(
                envelope.replace("AES-256-GCM", "AES-128-GCM"),
                passphrase,
            )
        }
        // Iterations below the contract minimum, and absurdly above the cap.
        assertCryptoFails {
            PassphraseEnvelope.decrypt(
                envelope.replace("\"iterations\":310000", "\"iterations\":99999"),
                passphrase,
            )
        }
        assertCryptoFails {
            PassphraseEnvelope.decrypt(
                envelope.replace("\"iterations\":310000", "\"iterations\":99999999"),
                passphrase,
            )
        }
        // Duplicate keys are ambiguous; reject rather than guess.
        assertCryptoFails {
            PassphraseEnvelope.decrypt(
                envelope.replaceFirst("{", "{\"version\":1,"),
                passphrase,
            )
        }
    }

    @Test
    fun pbkdf2MatchesPublishedVectors() {
        // PBKDF2-HMAC-SHA256, password "password", salt "salt", dkLen 32.
        assertEquals(
            "120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b",
            hex(PassphraseEnvelope.deriveKey("password", "salt".toByteArray(), 1)),
        )
        assertEquals(
            "ae4d0c95af6b46d32d0adff928f06dd02a303f8ef3c251dfd6e2d85a95474c43",
            hex(PassphraseEnvelope.deriveKey("password", "salt".toByteArray(), 2)),
        )
        assertEquals(
            "c5e478d59288c841aa530db6845c4c8d962893a001ce4e11a4963873aa98134a",
            hex(PassphraseEnvelope.deriveKey("password", "salt".toByteArray(), 4096)),
        )
    }

    /** Flip the first base64 char of a string field to a different valid char. */
    private fun flipFieldChar(envelope: String, field: String): String {
        val marker = "\"$field\":\""
        val start = envelope.indexOf(marker)
        assertTrue("field $field present", start >= 0)
        val valueStart = start + marker.length
        val original = envelope[valueStart]
        val flipped = if (original == 'A') 'B' else 'A'
        return envelope.substring(0, valueStart) + flipped +
            envelope.substring(valueStart + 1)
    }

    private fun assertCryptoFails(block: () -> Unit) {
        try {
            block()
            fail("expected NativeCryptoException")
        } catch (e: NativeCryptoException) {
            assertEquals(NativeCryptoException.CRYPTO_FAILED, e.code)
        }
    }

    private fun assertBadArgs(block: () -> Unit) {
        try {
            block()
            fail("expected NativeCryptoException")
        } catch (e: NativeCryptoException) {
            assertEquals(NativeCryptoException.BAD_ARGS, e.code)
        }
    }

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }
}
