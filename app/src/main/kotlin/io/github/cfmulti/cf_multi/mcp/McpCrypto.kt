package io.github.cfmulti.cf_multi.mcp

import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-end crypto for the MCP pairing channel: EC P-256 identity keys,
 * ECDH + HKDF-SHA256 session keys, AES-256-GCM messages bound to
 * (routingId, counter, timestamp) as AAD, and a replay guard.
 *
 * [McpCrypto] and [ReplayGuard] are pure JVM — no Android imports — so
 * they are host-unit-testable. The only Android-touching code is
 * [McpKeystoreIdentity], a separate class that reaches the Android
 * Keystore reflectively and fails closed off-device (see its doc).
 *
 * Fail-closed throughout, matching the rest of the app: no plaintext
 * fallback, and error messages are static strings that never embed
 * keys, plaintext, or ciphertext.
 */
open class McpCryptoException(message: String) : Exception(message)

/** A message was rejected by [ReplayGuard] (stale, future, or replayed). */
class McpReplayException(message: String) : McpCryptoException(message)

/**
 * One sealed message. [nonce] and [ciphertext] (ciphertext includes the
 * 16-byte GCM tag) travel with the routing metadata, which is not
 * encrypted but is authenticated as AAD: changing [routingId],
 * [counter], or [timestampMillis] makes [McpCrypto.open] fail.
 */
class SealedMessage(
    val routingId: String,
    val counter: Long,
    val timestampMillis: Long,
    nonce: ByteArray,
    ciphertext: ByteArray,
) {
    val nonce: ByteArray = nonce.copyOf()
    val ciphertext: ByteArray = ciphertext.copyOf()

    override fun equals(other: Any?): Boolean =
        other is SealedMessage &&
            routingId == other.routingId &&
            counter == other.counter &&
            timestampMillis == other.timestampMillis &&
            nonce.contentEquals(other.nonce) &&
            ciphertext.contentEquals(other.ciphertext)

    override fun hashCode(): Int {
        var result = routingId.hashCode()
        result = 31 * result + counter.hashCode()
        result = 31 * result + timestampMillis.hashCode()
        result = 31 * result + nonce.contentHashCode()
        result = 31 * result + ciphertext.contentHashCode()
        return result
    }
}

object McpCrypto {
    const val CURVE_NAME = "secp256r1"
    const val SESSION_KEY_BYTES = 32
    const val NONCE_BYTES = 12
    const val GCM_TAG_BITS = 128
    const val PAIRING_CODE_PREFIX = "cfmcp1."
    const val MAX_ROUTING_ID_BYTES = 256

    /** HKDF info string binding derived keys to this protocol/version. */
    private const val SESSION_INFO = "cf-multi/mcp/v1/session-key"
    private const val AAD_DOMAIN = "cf-multi/mcp/v1"
    private const val HASH_BYTES = 32
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private val secureRandom = SecureRandom()

    // --- Identity keys ---------------------------------------------------

    /** Fresh EC P-256 keypair (software; see [McpKeystoreIdentity]). */
    fun generateKeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec(CURVE_NAME), secureRandom)
        return generator.generateKeyPair()
    }

    /** X.509 SubjectPublicKeyInfo encoding of a validated P-256 key. */
    fun publicKeyBytes(publicKey: PublicKey): ByteArray {
        requireP256(publicKey)
        return publicKey.encoded
            ?: throw McpCryptoException("public key has no X.509 encoding")
    }

    /**
     * Parses an X.509 EC public key, rejecting anything that is not a
     * point on secp256r1 (other curves, RSA keys, off-curve points).
     * Throws [McpCryptoException] on any malformed input.
     */
    fun decodePublicKey(bytes: ByteArray): PublicKey {
        if (bytes.isEmpty()) throw McpCryptoException("empty public key")
        val key = try {
            KeyFactory.getInstance("EC")
                .generatePublic(X509EncodedKeySpec(bytes))
        } catch (e: Exception) {
            throw McpCryptoException("malformed public key")
        }
        requireP256(key)
        return key
    }

    private fun requireP256(publicKey: PublicKey): ECPublicKey {
        val ec = publicKey as? ECPublicKey
            ?: throw McpCryptoException("not an EC public key")
        val params = ec.params
            ?: throw McpCryptoException("EC public key has no parameters")
        val curve = params.curve
        val field = curve.field
        val onCurveParams = field.fieldSize == 256 &&
            curve.a == P256_A && curve.b == P256_B &&
            params.generator.affineX == P256_GX &&
            params.generator.affineY == P256_GY &&
            params.order == P256_N && params.cofactor == 1
        if (!onCurveParams) {
            throw McpCryptoException("EC public key is not on secp256r1")
        }
        // Point-on-curve check: y^2 == x^3 + a*x + b (mod p). A peer
        // supplying an off-curve point must never reach ECDH.
        val x = ec.w.affineX
        val y = ec.w.affineY
        if (x.signum() < 0 || x >= P256_P || y.signum() < 0 || y >= P256_P) {
            throw McpCryptoException("EC public key point out of range")
        }
        val lhs = y.multiply(y).mod(P256_P)
        val rhs = x.multiply(x).multiply(x)
            .add(P256_A.multiply(x)).add(P256_B).mod(P256_P)
        if (lhs != rhs) {
            throw McpCryptoException("EC public key point is not on curve")
        }
        return ec
    }

    // secp256r1 domain parameters (FIPS 186-4 / SEC 2).
    private val P256_P = BigInteger(
        "FFFFFFFF00000001000000000000000000000000" +
            "FFFFFFFFFFFFFFFFFFFFFFFF", 16,
    )
    private val P256_A = BigInteger(
        "FFFFFFFF00000001000000000000000000000000" +
            "FFFFFFFFFFFFFFFFFFFFFFFC", 16,
    )
    private val P256_B = BigInteger(
        "5AC635D8AA3A93E7B3EBBD55769886BC" +
            "651D06B0CC53B0F63BCE3C3E27D2604B", 16,
    )
    private val P256_GX = BigInteger(
        "6B17D1F2E12C4247F8BCE6E563A440F2" +
            "77037D812DEB33A0F4A13945D898C296", 16,
    )
    private val P256_GY = BigInteger(
        "4FE342E2FE1A7F9B8EE7EB4A7C0F9E16" +
            "2BCE33576B315ECECBB6406837BF51F5", 16,
    )
    private val P256_N = BigInteger(
        "FFFFFFFF00000000FFFFFFFFFFFFFFFF" +
            "BCE6FAADA7179E84F3B9CAC2FC632551", 16,
    )

    // --- Key agreement -----------------------------------------------------

    /**
     * ECDH shared secret (32 bytes) between [privateKey] and the peer's
     * validated P-256 [peerPublicKey]. Feed the result to
     * [deriveSessionKey]; never use it directly as a cipher key, and
     * [wipe] it afterwards.
     */
    fun ecdh(privateKey: PrivateKey, peerPublicKey: PublicKey): ByteArray {
        requireP256(peerPublicKey)
        val secret = try {
            val agreement = KeyAgreement.getInstance("ECDH")
            agreement.init(privateKey)
            agreement.doPhase(peerPublicKey, true)
            agreement.generateSecret()
        } catch (e: McpCryptoException) {
            throw e
        } catch (e: Exception) {
            throw McpCryptoException("ECDH failed")
        }
        if (secret.size != SESSION_KEY_BYTES ||
            secret.all { it == 0.toByte() }
        ) {
            wipe(secret)
            throw McpCryptoException("ECDH produced an invalid secret")
        }
        return secret
    }

    /**
     * HKDF-SHA256 (RFC 5869), hand-implemented over HMAC-SHA256 because
     * neither the JVM nor Android exposes HKDF on all supported API
     * levels. A null/empty [salt] means HashLen zero bytes, per RFC.
     */
    fun hkdfSha256(
        ikm: ByteArray,
        salt: ByteArray?,
        info: ByteArray?,
        length: Int,
    ): ByteArray {
        require(ikm.isNotEmpty()) { "HKDF input keying material is empty" }
        require(length in 1..(255 * HASH_BYTES)) { "invalid HKDF length" }
        val effectiveSalt =
            if (salt == null || salt.isEmpty()) ByteArray(HASH_BYTES) else salt
        val prk = hmacSha256(effectiveSalt, ikm)
        val effectiveInfo = info ?: ByteArray(0)
        val out = ByteArray(length)
        var previous = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(previous)
            mac.update(effectiveInfo)
            mac.update(counter.toByte())
            previous = mac.doFinal()
            val take = minOf(previous.size, length - offset)
            previous.copyInto(out, offset, 0, take)
            offset += take
            counter++
        }
        wipe(prk)
        return out
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    /**
     * 32-byte AES-256 session key from an ECDH shared secret. [salt]
     * should bind the pairing (e.g. SHA-256 of both public keys) when
     * available; the info string is fixed to this protocol version.
     */
    fun deriveSessionKey(
        sharedSecret: ByteArray,
        salt: ByteArray? = null,
    ): ByteArray = hkdfSha256(
        sharedSecret,
        salt,
        SESSION_INFO.toByteArray(Charsets.UTF_8),
        SESSION_KEY_BYTES,
    )

    // --- Message seal/open -------------------------------------------------

    /**
     * Canonical AAD: domain string, length-prefixed routingId, then
     * counter and timestamp as big-endian 64-bit. Length-prefixing
     * keeps field boundaries unambiguous (no routingId/counter shift
     * can produce the same AAD).
     */
    fun aad(routingId: String, counter: Long, timestampMillis: Long): ByteArray {
        val routingBytes = routingId.toByteArray(Charsets.UTF_8)
        require(routingBytes.isNotEmpty()) { "routingId is empty" }
        require(routingBytes.size <= MAX_ROUTING_ID_BYTES) {
            "routingId too long"
        }
        require(counter >= 0) { "counter is negative" }
        require(timestampMillis > 0) { "timestamp is not positive" }
        val domain = AAD_DOMAIN.toByteArray(Charsets.UTF_8)
        val out = ByteArray(domain.size + 1 + 2 + routingBytes.size + 8 + 8)
        var offset = 0
        domain.copyInto(out, offset); offset += domain.size
        out[offset++] = 0
        out[offset++] = (routingBytes.size ushr 8).toByte()
        out[offset++] = routingBytes.size.toByte()
        routingBytes.copyInto(out, offset); offset += routingBytes.size
        offset = putLongBE(out, offset, counter)
        putLongBE(out, offset, timestampMillis)
        return out
    }

    private fun putLongBE(out: ByteArray, offset: Int, value: Long): Int {
        for (i in 0 until 8) {
            out[offset + i] = (value ushr (56 - 8 * i)).toByte()
        }
        return offset + 8
    }

    /**
     * AES-256-GCM seal under a 32-byte [sessionKey] with a fresh random
     * 96-bit nonce per message. Callers must use a strictly increasing
     * [counter] per routingId/direction and persist it across restarts;
     * nonce reuse under one key would break GCM, so never seal two
     * plaintexts with the same (key, counter) pair after a reset —
     * re-pair or rotate the session key instead.
     */
    fun seal(
        sessionKey: ByteArray,
        plaintext: ByteArray,
        routingId: String,
        counter: Long,
        timestampMillis: Long = System.currentTimeMillis(),
    ): SealedMessage {
        requireSessionKey(sessionKey)
        val nonce = ByteArray(NONCE_BYTES).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(sessionKey, "AES"),
            GCMParameterSpec(GCM_TAG_BITS, nonce),
        )
        cipher.updateAAD(aad(routingId, counter, timestampMillis))
        val ciphertext = cipher.doFinal(plaintext)
        return SealedMessage(routingId, counter, timestampMillis, nonce, ciphertext)
    }

    /**
     * Opens [message]; throws [McpCryptoException] on wrong key or any
     * tampering with ciphertext, nonce, or the AAD-bound metadata.
     * This does NOT check replay — use the [ReplayGuard] overload for
     * anything arriving from the network.
     */
    fun open(sessionKey: ByteArray, message: SealedMessage): ByteArray {
        requireSessionKey(sessionKey)
        require(message.nonce.size == NONCE_BYTES) { "invalid nonce length" }
        require(message.ciphertext.size >= GCM_TAG_BITS / 8) {
            "ciphertext too short"
        }
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(sessionKey, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, message.nonce),
            )
            cipher.updateAAD(
                aad(message.routingId, message.counter, message.timestampMillis),
            )
            cipher.doFinal(message.ciphertext)
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: Exception) {
            throw McpCryptoException(
                "message authentication failed (wrong key or tampered)",
            )
        }
    }

    /**
     * [open] plus replay protection. Authentication runs first and the
     * guard records the counter only for an authentic message, so a
     * forged packet cannot burn a counter and DoS the real sender.
     * Throws [McpReplayException] for stale/future/replayed messages.
     */
    fun open(
        sessionKey: ByteArray,
        message: SealedMessage,
        replayGuard: ReplayGuard,
        nowMillis: Long = System.currentTimeMillis(),
    ): ByteArray {
        val plaintext = open(sessionKey, message)
        if (!replayGuard.accept(message.counter, message.timestampMillis, nowMillis)) {
            wipe(plaintext)
            throw McpReplayException("message rejected by replay guard")
        }
        return plaintext
    }

    private fun requireSessionKey(sessionKey: ByteArray) {
        require(sessionKey.size == SESSION_KEY_BYTES) {
            "session key must be $SESSION_KEY_BYTES bytes"
        }
    }

    // --- Pairing -------------------------------------------------------------

    /**
     * Human-comparable fingerprint: SHA-256 of the X.509 public key,
     * uppercase hex in groups of 4 (`AB12 CD34 …`, 16 groups). Both
     * sides must show the same string before pairing is trusted.
     */
    fun fingerprint(publicKey: PublicKey): String =
        fingerprintOfBytes(publicKeyBytes(publicKey))

    /** [fingerprint] over raw key bytes (also useful for tests). */
    fun fingerprintOfBytes(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val hex = digest.joinToString("") { "%02X".format(it) }
        return hex.chunked(4).joinToString(" ")
    }

    /**
     * Pairing code carrying the public key: `cfmcp1.` + base64url
     * (no padding) of the X.509 encoding. Hand-rolled codec because
     * `java.util.Base64` needs API 26 and minSdk is 23.
     */
    fun encodePairingCode(publicKey: PublicKey): String =
        PAIRING_CODE_PREFIX + base64UrlEncode(publicKeyBytes(publicKey))

    /**
     * Strict inverse of [encodePairingCode]: exact prefix, base64url
     * alphabet only, canonical encoding, and a validated P-256 key.
     * Throws [McpCryptoException] on anything else.
     */
    fun decodePairingCode(code: String): PublicKey {
        val trimmed = code.trim()
        if (!trimmed.startsWith(PAIRING_CODE_PREFIX)) {
            throw McpCryptoException("not a cf-multi pairing code")
        }
        val encoded = trimmed.substring(PAIRING_CODE_PREFIX.length)
        val bytes = base64UrlDecodeStrict(encoded)
            ?: throw McpCryptoException("malformed pairing code")
        return decodePublicKey(bytes)
    }

    private const val B64URL_ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    fun base64UrlEncode(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size * 4 + 2) / 3)
        var i = 0
        while (i + 3 <= bytes.size) {
            val n = ((bytes[i].toInt() and 0xFF) shl 16) or
                ((bytes[i + 1].toInt() and 0xFF) shl 8) or
                (bytes[i + 2].toInt() and 0xFF)
            out.append(B64URL_ALPHABET[(n ushr 18) and 0x3F])
            out.append(B64URL_ALPHABET[(n ushr 12) and 0x3F])
            out.append(B64URL_ALPHABET[(n ushr 6) and 0x3F])
            out.append(B64URL_ALPHABET[n and 0x3F])
            i += 3
        }
        when (bytes.size - i) {
            1 -> {
                val n = (bytes[i].toInt() and 0xFF) shl 16
                out.append(B64URL_ALPHABET[(n ushr 18) and 0x3F])
                out.append(B64URL_ALPHABET[(n ushr 12) and 0x3F])
            }
            2 -> {
                val n = ((bytes[i].toInt() and 0xFF) shl 16) or
                    ((bytes[i + 1].toInt() and 0xFF) shl 8)
                out.append(B64URL_ALPHABET[(n ushr 18) and 0x3F])
                out.append(B64URL_ALPHABET[(n ushr 12) and 0x3F])
                out.append(B64URL_ALPHABET[(n ushr 6) and 0x3F])
            }
        }
        return out.toString()
    }

    /** Null on any non-canonical input (padding, bad chars, stray bits). */
    fun base64UrlDecodeStrict(encoded: String): ByteArray? {
        if (encoded.isEmpty() || encoded.length % 4 == 1) return null
        val values = IntArray(encoded.length)
        for ((index, c) in encoded.withIndex()) {
            val value = B64URL_ALPHABET.indexOf(c)
            if (value < 0) return null
            values[index] = value
        }
        val out = ByteArray(encoded.length * 6 / 8)
        var buffer = 0
        var bits = 0
        var offset = 0
        for (value in values) {
            buffer = (buffer shl 6) or value
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out[offset++] = (buffer ushr bits).toByte()
            }
        }
        // Canonical form only: re-encoding must reproduce the input
        // exactly (rejects non-zero trailing pad bits).
        if (!constantTimeEquals(base64UrlEncode(out), encoded)) return null
        return out
    }

    // --- Utilities -----------------------------------------------------------

    /** Constant-time equality (length itself is not treated as secret). */
    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean =
        MessageDigest.isEqual(a, b)

    fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8),
            b.toByteArray(Charsets.UTF_8),
        )

    /** Best-effort zeroing of key material the caller no longer needs. */
    fun wipe(bytes: ByteArray) {
        bytes.fill(0)
    }
}

/**
 * Replay protection for one (routingId, direction) stream: counters
 * must strictly increase (gaps are fine — packets get lost) and the
 * timestamp must be within [windowMillis] (default 5 minutes) of the
 * receiver's clock, in either direction.
 *
 * A rejected message does not advance the counter, so a future-dated
 * or out-of-window packet can still be accepted once clocks align.
 * State is in-memory only: persist [lastAcceptedCounter] (or re-pair /
 * rotate keys on restart), otherwise a restart reopens the replay
 * window for messages still inside the timestamp window.
 *
 * Thread-safe.
 */
class ReplayGuard(
    val windowMillis: Long = DEFAULT_WINDOW_MILLIS,
    initialCounter: Long = -1,
) {
    init {
        require(windowMillis > 0) { "replay window must be positive" }
        require(initialCounter >= -1) { "initial counter below -1" }
    }

    @Volatile
    var lastAcceptedCounter: Long = initialCounter
        private set

    /**
     * True (and records [counter]) iff [counter] is greater than every
     * previously accepted counter and [timestampMillis] is within the
     * window around [nowMillis]. Call only for authenticated messages
     * (see [McpCrypto.open] with a guard).
     */
    @Synchronized
    fun accept(
        counter: Long,
        timestampMillis: Long,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean {
        if (counter < 0 || timestampMillis <= 0) return false
        if (counter <= lastAcceptedCounter) return false
        // Subtraction form avoids overflow on hostile timestamps.
        val skew = timestampMillis - nowMillis
        if (skew > windowMillis || skew < -windowMillis) return false
        lastAcceptedCounter = counter
        return true
    }

    companion object {
        const val DEFAULT_WINDOW_MILLIS = 5 * 60 * 1000L
    }
}

/**
 * Android Keystore-backed P-256 identity: the private key never leaves
 * the Keystore. Separate from [McpCrypto] and guarded — it reaches
 * `android.security.keystore.*` reflectively, so this file has no
 * Android imports, compiles and unit-tests on the host JVM, and every
 * entry point fails closed with [McpCryptoException] off-device.
 * (Framework class/field names are not obfuscated by R8, so the
 * reflective lookups are stable in release builds.)
 *
 * ECDH with a Keystore EC key needs `PURPOSE_AGREE_KEY`, which exists
 * only on API 31+; below that [getOrCreateKeyPair] throws rather than
 * silently falling back to a software key — the caller decides what
 * an unsupported device means. An existing-but-unusable entry is
 * likewise never silently deleted and regenerated (that would change
 * the pairing fingerprint without telling anyone); [delete] is the
 * explicit reset.
 */
class McpKeystoreIdentity(
    private val alias: String = DEFAULT_ALIAS,
) {
    /** True only on Android API 31+ with a usable AndroidKeyStore. */
    fun isAvailable(): Boolean = try {
        agreeKeyPurpose() // throws below API 31 / off-device
        loadKeyStore()
        true
    } catch (e: Exception) {
        false
    }

    /**
     * Existing identity keypair, generating it in the Keystore on
     * first use. The returned private key is a Keystore handle: use
     * [ecdh] here, not [McpCrypto.ecdh], so the AndroidKeyStore
     * provider is selected explicitly.
     */
    fun getOrCreateKeyPair(): KeyPair {
        synchronized(KEY_LOCK) {
            try {
                val keyStore = loadKeyStore()
                val existing = keyStore.getEntry(alias, null)
                if (existing != null) {
                    val entry = existing as? KeyStore.PrivateKeyEntry
                        ?: throw McpCryptoException(
                            "existing MCP identity entry is unusable",
                        )
                    val publicKey = entry.certificate?.publicKey
                        ?: throw McpCryptoException(
                            "existing MCP identity has no certificate",
                        )
                    McpCrypto.publicKeyBytes(publicKey) // validates P-256
                    return KeyPair(publicKey, entry.privateKey)
                }
                val generator = KeyPairGenerator.getInstance(
                    "EC", ANDROID_KEYSTORE,
                )
                generator.initialize(buildKeyGenSpec())
                val pair = generator.generateKeyPair()
                McpCrypto.publicKeyBytes(pair.public)
                return pair
            } catch (e: McpCryptoException) {
                throw e
            } catch (e: Exception) {
                throw McpCryptoException(
                    "Android Keystore MCP identity unavailable",
                )
            }
        }
    }

    fun publicKey(): PublicKey = getOrCreateKeyPair().public

    fun fingerprint(): String = McpCrypto.fingerprint(publicKey())

    fun pairingCode(): String = McpCrypto.encodePairingCode(publicKey())

    /** ECDH via the Keystore-held private key; see [McpCrypto.ecdh]. */
    fun ecdh(peerPublicKey: PublicKey): ByteArray {
        McpCrypto.publicKeyBytes(peerPublicKey) // validates P-256
        val privateKey = getOrCreateKeyPair().private
        val secret = try {
            val agreement = try {
                KeyAgreement.getInstance("ECDH", ANDROID_KEYSTORE)
            } catch (e: Exception) {
                KeyAgreement.getInstance("ECDH")
            }
            agreement.init(privateKey)
            agreement.doPhase(peerPublicKey, true)
            agreement.generateSecret()
        } catch (e: Exception) {
            throw McpCryptoException("Keystore ECDH failed")
        }
        if (secret.size != McpCrypto.SESSION_KEY_BYTES ||
            secret.all { it == 0.toByte() }
        ) {
            McpCrypto.wipe(secret)
            throw McpCryptoException("Keystore ECDH produced an invalid secret")
        }
        return secret
    }

    /** Explicit identity reset; the next use generates a fresh keypair. */
    fun delete() {
        synchronized(KEY_LOCK) {
            try {
                loadKeyStore().deleteEntry(alias)
            } catch (e: Exception) {
                throw McpCryptoException(
                    "Android Keystore MCP identity unavailable",
                )
            }
        }
    }

    private fun loadKeyStore(): KeyStore =
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    /** `KeyProperties.PURPOSE_AGREE_KEY` (API 31+), read reflectively. */
    private fun agreeKeyPurpose(): Int {
        val keyProperties = Class.forName(
            "android.security.keystore.KeyProperties",
        )
        return keyProperties.getField("PURPOSE_AGREE_KEY").getInt(null)
    }

    /**
     * `KeyGenParameterSpec.Builder(alias, PURPOSE_AGREE_KEY)
     * .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
     * .build()`, built reflectively to keep Android types out of the
     * file. Returns the spec as [java.security.spec.AlgorithmParameterSpec].
     */
    private fun buildKeyGenSpec(): java.security.spec.AlgorithmParameterSpec {
        val builderClass = Class.forName(
            "android.security.keystore.KeyGenParameterSpec\$Builder",
        )
        val builder = builderClass
            .getConstructor(String::class.java, Int::class.javaPrimitiveType)
            .newInstance(alias, agreeKeyPurpose())
        builderClass.getMethod(
            "setAlgorithmParameterSpec",
            java.security.spec.AlgorithmParameterSpec::class.java,
        ).invoke(builder, ECGenParameterSpec(McpCrypto.CURVE_NAME))
        return builderClass.getMethod("build").invoke(builder)
            as java.security.spec.AlgorithmParameterSpec
    }

    companion object {
        const val DEFAULT_ALIAS = "cf-multi.mcp.identity.v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private val KEY_LOCK = Any()
    }
}
