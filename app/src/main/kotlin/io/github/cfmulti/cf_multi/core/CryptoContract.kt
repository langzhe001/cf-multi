package io.github.cfmulti.cf_multi.core

/**
 * Shared crypto / envelope contract, ported from
 * `lib/core/crypto_contract.dart`. Changing any constant here is a
 * breaking format change and requires bumping [ENVELOPE_VERSION].
 *
 * Security rule for the whole app: there is NO plaintext fallback
 * anywhere. If native crypto is unavailable, callers fail closed with
 * [CryptoUnavailableException] instead of storing secrets in the clear.
 */
object CryptoContract {
    /** Legacy Flutter platform channel name; kept for contract evidence. */
    const val CHANNEL_NAME = "cf-multi/native"

    const val ENVELOPE_VERSION = 1
    const val CREDENTIALS_FORMAT = "cf-multi.credentials"
    const val METADATA_FORMAT = "cf-multi.metadata"

    const val KDF_ALGORITHM = "PBKDF2-HMAC-SHA256"
    const val DEFAULT_KDF_ITERATIONS = 310_000
    const val MIN_KDF_ITERATIONS = 100_000

    const val CIPHER_ALGORITHM = "AES-256-GCM"
    const val SALT_BYTES = 16
    const val NONCE_BYTES = 12
    const val KEY_BYTES = 32

    // JSON field names (shared with the export format).
    const val FIELD_FORMAT = "format"
    const val FIELD_VERSION = "version"
    const val FIELD_KDF = "kdf"
    const val FIELD_KDF_ALGORITHM = "algorithm"
    const val FIELD_KDF_ITERATIONS = "iterations"
    const val FIELD_KDF_SALT = "salt"
    const val FIELD_CIPHER = "cipher"
    const val FIELD_CIPHER_ALGORITHM = "algorithm"
    const val FIELD_CIPHER_NONCE = "nonce"
    const val FIELD_CIPHERTEXT = "ciphertext"
}

/** Native crypto is missing/unusable. Fail closed: no plaintext storage. */
class CryptoUnavailableException(message: String) : Exception(message)

/**
 * A crypto operation ran but failed (bad ciphertext, tampering, IO).
 * Messages must never contain plaintext, keys, or cookie/token values.
 */
class CryptoOperationException(message: String) : Exception(message)

/**
 * Error carrying a stable, secret-free code (the Flutter build's channel
 * error codes, kept identical). Messages are static strings: never embed
 * plaintext, passphrases, keys, ciphertext, or file contents in them.
 */
class NativeCryptoException(val code: String, message: String) : Exception(message) {
    companion object {
        const val CRYPTO_UNAVAILABLE = "CRYPTO_UNAVAILABLE"
        const val CRYPTO_FAILED = "CRYPTO_FAILED"
        const val BAD_ARGS = "BAD_ARGS"
        const val INVALID_PATH = "INVALID_PATH"
        const val FILE_FAILED = "FILE_FAILED"
    }
}
