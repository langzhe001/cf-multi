package io.github.cfmulti.cf_multi.importing

import java.time.Instant
import java.util.Base64

/**
 * Export/import formats. Pure format encode/decode + validation only: the
 * actual passphrase KDF and AES-GCM encryption run in core
 * PassphraseEnvelope (PBKDF2-HMAC-SHA256 + AES-256-GCM, envelope v1);
 * this file builds/parses the envelope around ciphertext bytes and the
 * metadata plaintext inside it. Port of Flutter v0.1.15
 * lib/core/export_import.dart + lib/core/crypto_contract.dart constants.
 *
 * Two very different exports, kept separate on purpose:
 * - Metadata export: account labels/ids/tags only. Safe to share; import
 *   actively REJECTS payloads containing secret-looking keys.
 * - Credentials envelope: passphrase-encrypted, self-describing
 *   (version + KDF params) so future versions can still read it. The
 *   metadata backup the UI ships is this envelope around metadata JSON.
 */
class ExportImportException(message: String) : Exception(message) {
    override fun toString(): String = "ExportImportException: $message"
}

/** Envelope constants; must match core PassphraseEnvelope / crypto_contract. */
object CryptoContract {
    const val ENVELOPE_VERSION = 1
    const val CREDENTIALS_FORMAT = "cf-multi.credentials"
    const val METADATA_FORMAT = "cf-multi.metadata"
    const val KDF_ALGORITHM = "PBKDF2-HMAC-SHA256"
    const val DEFAULT_KDF_ITERATIONS = 310_000
    const val MIN_KDF_ITERATIONS = 100_000

    /** Native decryptor cap (hostile-file CPU DoS guard); validated here too. */
    const val MAX_KDF_ITERATIONS = 2_000_000
    const val CIPHER_ALGORITHM = "AES-256-GCM"
    const val SALT_BYTES = 16
    const val MAX_SALT_BYTES = 64
    const val NONCE_BYTES = 12
    const val KEY_BYTES = 32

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

// --- Passphrase policy ------------------------------------------------------

class PassphrasePolicyResult(
    val valid: Boolean,
    val errors: List<String>,
    val warnings: List<String>,
)

const val MIN_PASSPHRASE_LENGTH = 12

/**
 * Hard rule: at least [MIN_PASSPHRASE_LENGTH] characters, not a single
 * repeated character. Character-class variety is a warning, not a hard
 * failure — a long passphrase of words is fine.
 */
fun validatePassphrase(passphrase: String): PassphrasePolicyResult {
    val errors = mutableListOf<String>()
    val warnings = mutableListOf<String>()
    if (passphrase.length < MIN_PASSPHRASE_LENGTH) {
        errors += "passphrase must be at least $MIN_PASSPHRASE_LENGTH characters"
    }
    if (passphrase.isNotEmpty() && passphrase.toSet().size == 1) {
        errors += "passphrase must not be a single repeated character"
    }
    val classes = listOf(
        Regex("[a-z]"), Regex("[A-Z]"), Regex("[0-9]"), Regex("[^A-Za-z0-9]"),
    ).count { it.containsMatchIn(passphrase) }
    if (classes < 3 && passphrase.length < 20) {
        warnings += "consider mixing cases/digits/symbols, or use 20+ characters"
    }
    return PassphrasePolicyResult(errors.isEmpty(), errors, warnings)
}

// --- Metadata account record ------------------------------------------------

/**
 * Metadata-only account record, field-for-field the core account JSON
 * (lib/core/account_store.dart Account.toJson). The import shard keeps its
 * own copy so the pure logic does not depend on shard A's model shape;
 * the coordinator maps core Account <-> MetadataAccount 1:1.
 * No secret fields exist on this model, so none can leak into an export.
 */
class MetadataAccount(
    val id: String,
    val label: String,
    val email: String? = null,
    val cloudflareAccountId: String? = null,
    val tags: List<String> = emptyList(),
    /** none | cookie | apiToken (core CredentialKind names). */
    val credentialKind: String = "none",
    val colorValue: Long? = null,
    /** unknown | loggedOut | loginPending | loggedIn | expired | error. */
    val loginState: String = "unknown",
    val sortOrder: Int = 0,
    val createdAt: String,
    val updatedAt: String,
    val lastVerifiedAt: String? = null,
    // Appended optional fields (items 6+2), mirroring core Account.
    /** User note; max 200 chars. */
    val note: String = "",
    /** home | last | custom. */
    val openMode: String = "home",
    val customOpenUrl: String = "",
    val lastUrl: String = "",
    /** Group tag (Phase1); empty = ungrouped. */
    val group: String = "",
) {
    fun toJson(): Map<String, Any?> = linkedMapOf(
        "id" to id,
        "label" to label,
        "email" to email,
        "cloudflareAccountId" to cloudflareAccountId,
        "tags" to tags,
        "credentialKind" to credentialKind,
        "colorValue" to colorValue,
        "loginState" to loginState,
        "sortOrder" to sortOrder,
        "createdAt" to createdAt,
        "updatedAt" to updatedAt,
        "lastVerifiedAt" to lastVerifiedAt,
        // Appended keys; old imports without them default, old builds
        // ignore them as unknown keys.
        "note" to normalizeNote(note),
        "openMode" to normalizeOpenMode(openMode),
        "customOpenUrl" to customOpenUrl.trim(),
        "lastUrl" to lastUrl.trim(),
        "group" to io.github.cfmulti.cf_multi.core.Account.normalizeGroup(group),
    )

    // No account label: toString ends up in logs/error text.
    override fun toString(): String = "MetadataAccount($id, $loginState)"

    companion object {
        private val LOGIN_STATES = setOf(
            "unknown", "loggedOut", "loginPending", "loggedIn", "expired", "error",
        )
        private val CREDENTIAL_KINDS = setOf("none", "cookie", "apiToken")
        private val OPEN_MODES = setOf("home", "last", "custom")

        /** Trim + cap at 200 chars (never splits a surrogate pair). */
        fun normalizeNote(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.length <= 200) return trimmed
            var end = 200
            if (Character.isHighSurrogate(trimmed[end - 1])) end--
            return trimmed.substring(0, end)
        }

        /** Whitelist open mode; anything else (incl. null) -> home. */
        fun normalizeOpenMode(raw: String?): String {
            val mode = raw?.trim()?.lowercase()
            return if (mode in OPEN_MODES) mode!! else "home"
        }

        /**
         * Parse one account entry. Login states are downgraded: a claimed
         * live/pending login is never imported (unknown instead).
         * Throws [ExportImportException] via caller wrapping, or
         * IllegalArgumentException with the source message.
         */
        fun fromJson(json: Map<*, *>): MetadataAccount {
            val id = json["id"] as? String
            val label = json["label"] as? String
            if (id.isNullOrEmpty() || label.isNullOrEmpty()) {
                throw IllegalArgumentException("account requires non-empty id and label")
            }
            var state = (json["loginState"] as? String)
                ?.takeIf { it in LOGIN_STATES } ?: "unknown"
            // Honest restore: never resurrect a claimed live/pending login.
            if (state == "loggedIn" || state == "loginPending") state = "unknown"
            val epoch = "1970-01-01T00:00:00.000Z"
            fun date(v: Any?, fallback: String): String {
                val s = v as? String ?: return fallback
                return try {
                    Instant.parse(s); s
                } catch (_: Exception) {
                    try {
                        java.time.OffsetDateTime.parse(s); s
                    } catch (_: Exception) {
                        fallback
                    }
                }
            }
            return MetadataAccount(
                id = id,
                label = label,
                email = json["email"] as? String,
                cloudflareAccountId = json["cloudflareAccountId"] as? String,
                tags = (json["tags"] as? List<*>)
                    ?.filterIsInstance<String>() ?: emptyList(),
                credentialKind = (json["credentialKind"] as? String)
                    ?.takeIf { it in CREDENTIAL_KINDS } ?: "none",
                // Dart: `json['colorValue'] is int` — integral JSON number.
                colorValue = (json["colorValue"] as? Double)
                    ?.takeIf { it == Math.floor(it) }?.toLong(),
                loginState = state,
                sortOrder = (json["sortOrder"] as? Double)
                    ?.takeIf { it == Math.floor(it) }?.toInt() ?: 0,
                createdAt = date(json["createdAt"], epoch),
                updatedAt = date(json["updatedAt"], epoch),
                lastVerifiedAt = (json["lastVerifiedAt"] as? String)
                    ?.let { date(it, "") }?.ifEmpty { null },
                // Appended keys: missing/wrong-typed -> defaults; unknown
                // keys are ignored. URLs raw (trimmed); allowlist is
                // enforced at resolve time by the caller.
                note = normalizeNote(json["note"] as? String ?: ""),
                openMode = normalizeOpenMode(json["openMode"] as? String),
                customOpenUrl = (json["customOpenUrl"] as? String)?.trim() ?: "",
                lastUrl = (json["lastUrl"] as? String)?.trim() ?: "",
                group = io.github.cfmulti.cf_multi.core.Account.normalizeGroup(
                    json["group"] as? String ?: ""),
            )
        }
    }
}

// --- Metadata export/import -------------------------------------------------

private val SECRET_KEYS = setOf(
    "token", "apitoken", "api_token", "cookie", "cookies", "password",
    "secret", "value", "authorization", "session", "credential",
    "credentials", "privatekey", "private_key",
)

private fun rejectSecretKeys(node: Any?, path: String) {
    when (node) {
        is Map<*, *> -> for ((k, v) in node) {
            val key = k.toString().lowercase()
            if (key in SECRET_KEYS) {
                throw ExportImportException(
                    "metadata payload contains secret-looking key \"$key\" at $path; " +
                        "use the encrypted credentials export instead",
                )
            }
            rejectSecretKeys(v, "$path.$key")
        }
        is List<*> -> node.forEachIndexed { i, item ->
            rejectSecretKeys(item, "$path[$i]")
        }
    }
}

fun exportMetadata(
    accounts: List<MetadataAccount>,
    exportedAtMs: Long = System.currentTimeMillis(),
): String {
    val payload = linkedMapOf<String, Any?>(
        CryptoContract.FIELD_FORMAT to CryptoContract.METADATA_FORMAT,
        CryptoContract.FIELD_VERSION to CryptoContract.ENVELOPE_VERSION,
        "exportedAt" to isoUtc(exportedAtMs),
        "accounts" to accounts.map { it.toJson() },
    )
    rejectSecretKeys(payload, "$")
    return JsonMini.encode(payload, indent = true)
}

/**
 * Validates format/version, rejects secret keys and duplicate ids.
 * Login states are downgraded by [MetadataAccount.fromJson].
 */
fun importMetadata(source: String): List<MetadataAccount> {
    val decoded: Any?
    try {
        decoded = JsonMini.parse(source)
    } catch (e: JsonMini.ParseException) {
        throw ExportImportException("metadata import is not valid JSON: ${e.message}")
    }
    if (decoded !is Map<*, *>) {
        throw ExportImportException("metadata import must be a JSON object")
    }
    if (decoded[CryptoContract.FIELD_FORMAT] != CryptoContract.METADATA_FORMAT) {
        throw ExportImportException(
            "unexpected format \"${decoded[CryptoContract.FIELD_FORMAT]}\", " +
                "expected ${CryptoContract.METADATA_FORMAT}",
        )
    }
    val version = decoded[CryptoContract.FIELD_VERSION]
    if (!isIntegral(version, CryptoContract.ENVELOPE_VERSION)) {
        throw ExportImportException("unsupported metadata version ${dartNum(version)}")
    }
    rejectSecretKeys(decoded, "$")
    val rawAccounts = decoded["accounts"] as? List<*>
        ?: throw ExportImportException("metadata import has no accounts list")
    val accounts = mutableListOf<MetadataAccount>()
    val ids = mutableSetOf<String>()
    for (entry in rawAccounts) {
        if (entry !is Map<*, *>) {
            throw ExportImportException("account entry is not an object")
        }
        val account = try {
            MetadataAccount.fromJson(entry)
        } catch (e: IllegalArgumentException) {
            throw ExportImportException("invalid account entry: ${e.message}")
        }
        if (!ids.add(account.id)) {
            throw ExportImportException("duplicate account id in import: ${account.id}")
        }
        accounts += account
    }
    return accounts
}

private fun isIntegral(v: Any?, expected: Int): Boolean =
    v is Double && v == expected.toDouble()

/** Dart interpolation of a JSON number: 99.0 prints as "99.0", 99 as "99". */
private fun dartNum(v: Any?): String = when (v) {
    is Double -> if (v == Math.floor(v)) "${v.toLong()}.0" else v.toString()
    else -> v.toString()
}

// --- Encrypted credentials envelope -----------------------------------------

class CredentialsEnvelope(
    val version: Int,
    val kdfAlgorithm: String,
    val kdfIterations: Int,
    val saltB64: String,
    val cipherAlgorithm: String,
    val nonceB64: String,
    val ciphertextB64: String,
) {
    val saltBytes: ByteArray get() = Base64.getDecoder().decode(saltB64)
    val nonceBytes: ByteArray get() = Base64.getDecoder().decode(nonceB64)
    val ciphertextBytes: ByteArray get() = Base64.getDecoder().decode(ciphertextB64)

    fun toJson(): Map<String, Any?> = linkedMapOf(
        CryptoContract.FIELD_FORMAT to CryptoContract.CREDENTIALS_FORMAT,
        CryptoContract.FIELD_VERSION to version,
        CryptoContract.FIELD_KDF to linkedMapOf<String, Any?>(
            CryptoContract.FIELD_KDF_ALGORITHM to kdfAlgorithm,
            CryptoContract.FIELD_KDF_ITERATIONS to kdfIterations,
            CryptoContract.FIELD_KDF_SALT to saltB64,
        ),
        CryptoContract.FIELD_CIPHER to linkedMapOf<String, Any?>(
            CryptoContract.FIELD_CIPHER_ALGORITHM to cipherAlgorithm,
            CryptoContract.FIELD_CIPHER_NONCE to nonceB64,
        ),
        CryptoContract.FIELD_CIPHERTEXT to ciphertextB64,
    )

    fun encode(): String = JsonMini.encode(toJson(), indent = true)

    override fun toString(): String =
        "CredentialsEnvelope(version: $version, kdf: $kdfAlgorithm/" +
            "$kdfIterations, cipher: $cipherAlgorithm, " +
            "ciphertext: <${ciphertextB64.length} b64 chars>)"
}

/**
 * Build an envelope around ciphertext produced by the native encryptor.
 * [passphrase] is only checked against policy here — it is never stored
 * in, or derivable from, the envelope.
 */
fun buildCredentialsEnvelope(
    ciphertext: ByteArray,
    salt: ByteArray,
    nonce: ByteArray,
    passphrase: String,
    kdfIterations: Int = CryptoContract.DEFAULT_KDF_ITERATIONS,
): CredentialsEnvelope {
    val policy = validatePassphrase(passphrase)
    if (!policy.valid) {
        throw ExportImportException(
            "passphrase rejected: ${policy.errors.joinToString("; ")}",
        )
    }
    if (ciphertext.isEmpty()) {
        throw ExportImportException("ciphertext must not be empty")
    }
    if (salt.size < CryptoContract.SALT_BYTES) {
        throw ExportImportException(
            "salt must be at least ${CryptoContract.SALT_BYTES} bytes",
        )
    }
    if (nonce.size != CryptoContract.NONCE_BYTES) {
        throw ExportImportException(
            "nonce must be exactly ${CryptoContract.NONCE_BYTES} bytes for " +
                CryptoContract.CIPHER_ALGORITHM,
        )
    }
    if (kdfIterations < CryptoContract.MIN_KDF_ITERATIONS) {
        throw ExportImportException(
            "kdf iterations $kdfIterations below minimum " +
                CryptoContract.MIN_KDF_ITERATIONS,
        )
    }
    val enc = Base64.getEncoder()
    return CredentialsEnvelope(
        version = CryptoContract.ENVELOPE_VERSION,
        kdfAlgorithm = CryptoContract.KDF_ALGORITHM,
        kdfIterations = kdfIterations,
        saltB64 = enc.encodeToString(salt),
        cipherAlgorithm = CryptoContract.CIPHER_ALGORITHM,
        nonceB64 = enc.encodeToString(nonce),
        ciphertextB64 = enc.encodeToString(ciphertext),
    )
}

/**
 * Parse + fully validate an envelope before handing it to the native
 * decryptor. Any structural problem throws [ExportImportException];
 * there is no lenient/best-effort mode for credential material.
 * (Adds the native decryptor's max-iterations / max-salt caps on top of
 * the Dart checks so a hostile file is refused before any KDF work.)
 */
fun decodeCredentialsEnvelope(source: String): CredentialsEnvelope {
    val decoded: Any?
    try {
        decoded = JsonMini.parse(source)
    } catch (e: JsonMini.ParseException) {
        throw ExportImportException(
            "credentials envelope is not valid JSON: ${e.message}",
        )
    }
    if (decoded !is Map<*, *>) {
        throw ExportImportException("credentials envelope must be a JSON object")
    }
    if (decoded[CryptoContract.FIELD_FORMAT] != CryptoContract.CREDENTIALS_FORMAT) {
        throw ExportImportException(
            "unexpected format \"${decoded[CryptoContract.FIELD_FORMAT]}\", " +
                "expected ${CryptoContract.CREDENTIALS_FORMAT}",
        )
    }
    val version = decoded[CryptoContract.FIELD_VERSION]
    if (!isIntegral(version, CryptoContract.ENVELOPE_VERSION)) {
        throw ExportImportException("unsupported envelope version ${dartNum(version)}")
    }
    val kdf = decoded[CryptoContract.FIELD_KDF] as? Map<*, *>
    val cipher = decoded[CryptoContract.FIELD_CIPHER] as? Map<*, *>
    if (kdf == null || cipher == null) {
        throw ExportImportException("envelope is missing kdf/cipher blocks")
    }
    val kdfAlgorithm = kdf[CryptoContract.FIELD_KDF_ALGORITHM]
    val iterations = kdf[CryptoContract.FIELD_KDF_ITERATIONS]
    val saltB64 = kdf[CryptoContract.FIELD_KDF_SALT]
    val cipherAlgorithm = cipher[CryptoContract.FIELD_CIPHER_ALGORITHM]
    val nonceB64 = cipher[CryptoContract.FIELD_CIPHER_NONCE]
    val ciphertextB64 = decoded[CryptoContract.FIELD_CIPHERTEXT]
    if (kdfAlgorithm != CryptoContract.KDF_ALGORITHM) {
        throw ExportImportException("unsupported kdf algorithm \"$kdfAlgorithm\"")
    }
    if (cipherAlgorithm != CryptoContract.CIPHER_ALGORITHM) {
        throw ExportImportException(
            "unsupported cipher algorithm \"$cipherAlgorithm\"",
        )
    }
    val iterationsInt = (iterations as? Double)
        ?.takeIf { it == Math.floor(it) }?.toInt()
    if (iterationsInt == null ||
        iterationsInt < CryptoContract.MIN_KDF_ITERATIONS
    ) {
        throw ExportImportException(
            "kdf iterations missing or below minimum " +
                CryptoContract.MIN_KDF_ITERATIONS,
        )
    }
    if (iterationsInt > CryptoContract.MAX_KDF_ITERATIONS) {
        throw ExportImportException(
            "kdf iterations above maximum ${CryptoContract.MAX_KDF_ITERATIONS}",
        )
    }
    fun decodeField(value: Any?, name: String): ByteArray {
        if (value !is String || value.isEmpty()) {
            throw ExportImportException("envelope field \"$name\" missing")
        }
        return try {
            Base64.getDecoder().decode(value)
        } catch (_: IllegalArgumentException) {
            throw ExportImportException("envelope field \"$name\" is not valid base64")
        }
    }
    val salt = decodeField(saltB64, CryptoContract.FIELD_KDF_SALT)
    val nonce = decodeField(nonceB64, CryptoContract.FIELD_CIPHER_NONCE)
    val ciphertext = decodeField(ciphertextB64, CryptoContract.FIELD_CIPHERTEXT)
    if (salt.size < CryptoContract.SALT_BYTES) {
        throw ExportImportException("envelope salt too short")
    }
    if (salt.size > CryptoContract.MAX_SALT_BYTES) {
        throw ExportImportException("envelope salt too long")
    }
    if (nonce.size != CryptoContract.NONCE_BYTES) {
        throw ExportImportException("envelope nonce has wrong length")
    }
    if (ciphertext.isEmpty()) {
        throw ExportImportException("envelope ciphertext is empty")
    }
    return CredentialsEnvelope(
        version = CryptoContract.ENVELOPE_VERSION,
        kdfAlgorithm = kdfAlgorithm as String,
        kdfIterations = iterationsInt,
        saltB64 = saltB64 as String,
        cipherAlgorithm = cipherAlgorithm as String,
        nonceB64 = nonceB64 as String,
        ciphertextB64 = ciphertextB64 as String,
    )
}
