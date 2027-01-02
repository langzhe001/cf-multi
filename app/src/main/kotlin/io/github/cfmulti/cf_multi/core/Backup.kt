package io.github.cfmulti.cf_multi.core

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Full-app backup / restore (Phase 3 slice A). Pure JVM: no Android
 * APIs, so the whole format + merge + atomic-apply logic is host
 * unit-testable; the UI/SAF glue lives in ui/BackupPage.kt and
 * MainActivity.
 *
 * ## What is backed up — the complete inventory
 *
 * Every persisted app datum lives in the encrypted KV
 * ([EncryptedFileKvStore], `<filesDir>/cf-multi/<key>.enc`, single
 * Keystore master key) except the items in [BackupEngine.EXCLUDED].
 * [BackupEngine.INVENTORY] lists every KV key that exists in the app
 * (grep-audited: every `kv.read/write/delete` call site):
 *
 * | key | store | contents | secret |
 * |---|---|---|---|
 * | accounts.v1 | AccountStore | account metadata (no secrets) | no |
 * | ui-state.v1 | UiStateStore | active id, sort, collapsed groups, login-expired badges | no |
 * | settings.v1 | SettingsStore | dashboard URL, UA override, theme, pool cap | no |
 * | vault.v1 | VaultStore | passwords + TOTP secrets + vault settings + passphrase verifier hash | YES |
 * | tokens.v1 | ResourcesStore | opt-in saved API tokens per account | YES |
 * | resources.v1 | ResourcesStore | resources snapshot cache per account | no |
 * | usage.v1 | UsageStore | GraphQL usage cache per account | no |
 * | fingerprints.v1 | FingerprintStore | per-account fingerprint configs | no |
 * | recents.v1 | RecentVisitsStore | recent dashboard paths + enabled flag | no |
 * | templates.v1 | TemplateStore | enabled template + custom HTML template | no |
 * | mcp.v1 | McpSettingsStore | MCP relay URL + relay key + pinned main public key + patterns | YES |
 * | mcp-audit.v1 | McpService/McpAuditLog | redacted MCP audit entries | no |
 * | mcp.inCounter | McpService | MCP replay counter (monotonic) | no |
 * | mcp.outCounter | McpService | MCP send counter (monotonic) | no |
 *
 * Excluded, explicitly (see [BackupEngine.EXCLUDED] for the copy):
 * WebView profiles/cookies/web storage (per-account login sessions —
 * AndroidX multi-profile data has no export API, cookie values are
 * live session credentials that must not leave the device profile,
 * and a restored cookie jar on another device would silently clone
 * sessions; the user re-logs-in, vault/TOTP in the backup make that
 * practical), the pending-profile-delete SharedPreferences queue
 * (device-local transient; restoring it would queue profile
 * deletions on the target), the shared static-asset cache (rebuildable
 * cache, no login data), and the Android Keystore keys themselves
 * (`cf-multi.master.v1`, `cf-multi.mcp.identity.v1` — non-exportable
 * by design; the backup is passphrase-encrypted precisely so it does
 * not depend on them, and the MCP identity is regenerated/re-paired
 * on the new device while mcp.v1 config is restored).
 *
 * ## File format v1 (single file, no compression)
 *
 * ```
 * header (also the AES-GCM AAD, byte for byte):
 *   magic "CFMBACKUP" (9 bytes) | version u16 BE (=1)
 *   | iterations u32 BE | saltLen u8 | salt (32 random bytes)
 *   | nonceLen u8 | nonce (12 random bytes)
 * ciphertext: AES-256-GCM(key, nonce, AAD=header, plaintext) || tag
 * key: PBKDF2-HMAC-SHA256(passphrase UTF-8, salt, 600_000) — the
 *   OWASP-recommended iteration count for PBKDF2-HMAC-SHA256.
 * plaintext: UTF-8 JSON
 *   {"format":"cf-multi.backup","version":1,"createdAtMillis":...,
 *    "appVersion":"0.7.22",
 *    "manifest":[{"name":"accounts.v1","size":123,"sha256":"<hex>",
 *                 "count":3}, ...],
 *    "entries":{"accounts.v1":"<raw store payload>", ...}}
 * ```
 *
 * The manifest is inside the ciphertext and re-verified after
 * decrypt (name set, per-entry byte size, SHA-256, item count), so a
 * truncated/reordered/substituted entry is caught even beyond the
 * GCM tag. Unknown format version, unknown entry key, oversize file
 * (>64 MiB), too many entries (>64), oversize entry (>16 MiB) or
 * total plaintext (>48 MiB) all fail closed before anything is
 * applied. No compression, so there is no decompression-bomb surface.
 * Wrong passphrase and tampering are indistinguishable
 * ([BackupException.AUTH_FAILED]), by design.
 *
 * ## Restore semantics
 *
 * [BackupMode.OVERWRITE] replaces every inventory key with the
 * backup's (a key absent from the backup is deleted locally).
 * [BackupMode.MERGE] unions, with **existing data winning every
 * conflict**: accounts by id (an incoming account whose
 * email+Cloudflare-account-id already exists under a different id is
 * skipped as a conflict, together with its per-account dependent
 * entries), vault entries by accountId, token/resource/usage/
 * fingerprint entries by accountId, recents by (accountId, path),
 * audit entries by id; singleton stores (settings, ui-state,
 * templates, MCP settings, vault settings/verifier) keep the
 * existing payload whole. The one exception in BOTH modes: the MCP
 * counters take max(existing, incoming) — they are replay/nonce
 * counters and must never roll back.
 *
 * ## Atomicity
 *
 * [BackupEngine.apply] snapshots the current raw values, writes a
 * journal entry (`backup-journal.v1`, inside the same encrypted KV,
 * never itself backed up) holding snapshot+staged, applies, then
 * deletes the journal. Any failure rolls back to the snapshot; if
 * the process dies mid-apply, [BackupEngine.recoverIfNeeded] at
 * next startup restores the snapshot from the journal before any
 * store loads. There is no half-applied state.
 *
 * Passphrases travel as [CharArray] and are wiped by the caller;
 * derived keys and plaintext buffers are wiped here. Nothing in
 * this file logs, and exception messages never contain payloads,
 * passphrases, or file contents.
 */

enum class BackupMode { MERGE, OVERWRITE }

/** Secret-free backup failure with a stable machine-readable [code]. */
class BackupException(val code: String, message: String) : Exception(message) {
    companion object {
        const val WEAK_PASSPHRASE = "WEAK_PASSPHRASE"
        const val MALFORMED = "MALFORMED"
        const val UNKNOWN_VERSION = "UNKNOWN_VERSION"
        const val UNKNOWN_ENTRY = "UNKNOWN_ENTRY"
        const val TOO_LARGE = "TOO_LARGE"
        const val AUTH_FAILED = "AUTH_FAILED"
        const val MANIFEST_MISMATCH = "MANIFEST_MISMATCH"
        const val CURRENT_MALFORMED = "CURRENT_MALFORMED"
        const val APPLY_FAILED = "APPLY_FAILED"
        const val APPLY_ROLLBACK_FAILED = "APPLY_ROLLBACK_FAILED"
        const val JOURNAL_CORRUPT = "JOURNAL_CORRUPT"
    }
}

/** One backed-up KV key. [label] is the Chinese UI name. */
data class BackupEntrySpec(
    val key: String,
    val label: String,
    val secret: Boolean,
)

/** Inventory row for the export/import preview. [count] null = unknown. */
data class BackupInventoryRow(
    val spec: BackupEntrySpec,
    val present: Boolean,
    val bytes: Int,
    val count: Int?,
)

data class BackupManifestEntry(
    val name: String,
    val size: Int,
    val sha256: String,
    val count: Int?,
)

/** Decrypted backup. Holds credentials in memory; discard promptly. */
class BackupPayload(
    val createdAtMillis: Long,
    val appVersion: String?,
    val entries: Map<String, String>,
    val manifest: List<BackupManifestEntry>,
) {
    override fun toString(): String =
        "BackupPayload(createdAtMillis=$createdAtMillis, " +
            "entries=${entries.keys.sorted()})"
}

/** Per-section current-vs-incoming counts for the import preview. */
data class BackupSectionPreview(
    val spec: BackupEntrySpec,
    val currentPresent: Boolean,
    val incomingPresent: Boolean,
    val currentCount: Int?,
    val incomingCount: Int?,
    /** Items the merge would add (null = not computable). */
    val newCount: Int?,
    /** Items present on both sides (existing wins in a merge). */
    val conflictCount: Int?,
)

data class BackupPreview(
    val createdAtMillis: Long,
    val appVersion: String?,
    val sections: List<BackupSectionPreview>,
    /** Incoming accounts whose email+CF id exists under another id. */
    val accountEmailConflicts: Int?,
    val totalIncomingBytes: Int,
)

/**
 * Raw KV seam for backup. The production adapter wraps the app's
 * encrypted KvStore; keeping the interface here (instead of reusing
 * KvStore, whose file imports android.content.Context) keeps this
 * file pure-JVM for host tests.
 */
interface BackupRawKv {
    fun read(key: String): String?
    fun write(key: String, value: String)
    fun delete(key: String)
}

object BackupEngine {

    const val FORMAT = "cf-multi.backup"
    const val VERSION = 1
    const val MAGIC = "CFMBACKUP"

    /** OWASP-recommended PBKDF2-HMAC-SHA256 iteration count. */
    const val ITERATIONS = 600_000

    /** Accepted range on import (hostile-file CPU-DoS ceiling). */
    const val MIN_ITERATIONS = 600_000
    const val MAX_ITERATIONS = 2_000_000
    const val SALT_BYTES = 32
    const val NONCE_BYTES = 12
    const val MIN_PASSPHRASE_LENGTH = PassphraseEnvelope.MIN_PASSPHRASE_LENGTH

    const val MAX_FILE_BYTES = 64 * 1024 * 1024
    const val MAX_ENTRIES = 64
    const val MAX_ENTRY_BYTES = 16 * 1024 * 1024
    const val MAX_PLAINTEXT_BYTES = 48 * 1024 * 1024

    /** Transient atomic-apply journal; never part of a backup. */
    const val JOURNAL_KEY = "backup-journal.v1"

    const val KEY_ACCOUNTS = "accounts.v1"
    const val KEY_UI_STATE = "ui-state.v1"
    const val KEY_SETTINGS = "settings.v1"
    const val KEY_VAULT = "vault.v1"
    const val KEY_TOKENS = "tokens.v1"
    const val KEY_RESOURCES = "resources.v1"
    const val KEY_USAGE = "usage.v1"
    const val KEY_FINGERPRINTS = "fingerprints.v1"
    const val KEY_RECENTS = "recents.v1"
    const val KEY_TEMPLATES = "templates.v1"
    const val KEY_MCP = "mcp.v1"
    const val KEY_MCP_AUDIT = "mcp-audit.v1"
    const val KEY_MCP_IN_COUNTER = "mcp.inCounter"
    const val KEY_MCP_OUT_COUNTER = "mcp.outCounter"

    /** Every persisted KV key in the app, in preview order. */
    val INVENTORY: List<BackupEntrySpec> = listOf(
        BackupEntrySpec(KEY_ACCOUNTS, "账号", secret = false),
        BackupEntrySpec(KEY_VAULT, "密码库（密码与 TOTP）", secret = true),
        BackupEntrySpec(KEY_TOKENS, "已保存的 API Token", secret = true),
        BackupEntrySpec(KEY_SETTINGS, "应用设置", secret = false),
        BackupEntrySpec(KEY_UI_STATE, "界面状态", secret = false),
        BackupEntrySpec(KEY_FINGERPRINTS, "浏览器指纹配置", secret = false),
        BackupEntrySpec(KEY_RESOURCES, "资源快照缓存", secret = false),
        BackupEntrySpec(KEY_USAGE, "用量缓存", secret = false),
        BackupEntrySpec(KEY_RECENTS, "最近访问", secret = false),
        BackupEntrySpec(KEY_TEMPLATES, "界面模板", secret = false),
        BackupEntrySpec(KEY_MCP, "MCP 中继设置（含中继密钥）", secret = true),
        BackupEntrySpec(KEY_MCP_AUDIT, "MCP 审计日志", secret = false),
        BackupEntrySpec(KEY_MCP_IN_COUNTER, "MCP 接收计数器", secret = false),
        BackupEntrySpec(KEY_MCP_OUT_COUNTER, "MCP 发送计数器", secret = false),
    )

    private val INVENTORY_KEYS: Set<String> =
        INVENTORY.map { it.key }.toSet()

    private val BY_ACCOUNT_KEYS = setOf(KEY_TOKENS, KEY_RESOURCES, KEY_USAGE)
    private val SINGLETON_KEYS =
        setOf(KEY_SETTINGS, KEY_UI_STATE, KEY_TEMPLATES, KEY_MCP)
    private val COUNTER_KEYS =
        setOf(KEY_MCP_IN_COUNTER, KEY_MCP_OUT_COUNTER)

    /**
     * Persisted data deliberately NOT in the backup, with the reason
     * shown in the UI security notes. Label to reason.
     */
    val EXCLUDED: List<Pair<String, String>> = listOf(
        "各账号网页登录状态（Cookie 与网页存储）" to
            "隔离 profile 没有导出接口，Cookie 等同于活的登录凭据、" +
            "不应离开本机 profile；恢复后用备份中的密码库重新登录即可。",
        "待删除 profile 队列" to
            "本机临时状态，恢复到另一台设备会误触发 profile 删除。",
        "共享静态资源缓存" to "可重建的缓存，不含登录数据。",
        "本机密钥（Keystore 主密钥与 MCP 身份密钥）" to
            "系统密钥不可导出；备份用口令加密、不依赖它们，" +
            "MCP 身份在新设备重新生成并配对，MCP 设置本身会恢复。",
    )

    private val secureRandom = SecureRandom()

    // ------------------------------------------------------------------
    // Collect / inventory
    // ------------------------------------------------------------------

    /** Raw payloads of every inventory key currently present. */
    fun collect(kv: BackupRawKv): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (spec in INVENTORY) {
            kv.read(spec.key)?.let { out[spec.key] = it }
        }
        return out
    }

    fun inventory(kv: BackupRawKv): List<BackupInventoryRow> =
        inventoryOf(collect(kv))

    fun inventoryOf(entries: Map<String, String>): List<BackupInventoryRow> =
        INVENTORY.map { spec ->
            val raw = entries[spec.key]
            BackupInventoryRow(
                spec = spec,
                present = raw != null,
                bytes = raw?.toByteArray(Charsets.UTF_8)?.size ?: 0,
                count = raw?.let { countFor(spec.key, it) },
            )
        }

    /**
     * Item count for previews/manifest, or null when the payload is
     * not parseable enough to count (the raw payload is still backed
     * up verbatim; import-side structural validation decides whether
     * it may be applied).
     */
    fun countFor(key: String, raw: String): Int? = try {
        when (key) {
            KEY_ACCOUNTS ->
                (parseObject(raw)?.get("accounts") as? List<*>)?.size
            KEY_VAULT ->
                (parseObject(raw)?.get("entries") as? List<*>)?.size
            in BY_ACCOUNT_KEYS ->
                (parseObject(raw)?.get("byAccount") as? Map<*, *>)?.size
            KEY_FINGERPRINTS ->
                (parseObject(raw)?.get("accounts") as? Map<*, *>)?.size
            KEY_RECENTS ->
                (parseObject(raw)?.get("entries") as? List<*>)?.size
            KEY_MCP_AUDIT -> parseList(raw)?.size
            in COUNTER_KEYS -> if (raw.toLongOrNull() != null) 1 else null
            in SINGLETON_KEYS -> if (parseObject(raw) != null) 1 else null
            else -> null
        }
    } catch (e: Exception) {
        null
    }

    // ------------------------------------------------------------------
    // Encrypt / decrypt
    // ------------------------------------------------------------------

    /**
     * Encrypt [entries] (raw store payloads, inventory keys only)
     * under [passphrase]. The caller wipes [passphrase] afterwards;
     * it is not retained here.
     */
    fun encrypt(
        entries: Map<String, String>,
        passphrase: CharArray,
        createdAtMillis: Long,
        appVersion: String?,
    ): ByteArray = encrypt(entries, passphrase, createdAtMillis,
        appVersion, ITERATIONS)

    internal fun encrypt(
        entries: Map<String, String>,
        passphrase: CharArray,
        createdAtMillis: Long,
        appVersion: String?,
        iterations: Int,
    ): ByteArray {
        enforcePassphrase(passphrase)
        validateEntries(entries)
        val manifest = INVENTORY.mapNotNull { spec ->
            entries[spec.key]?.let { raw ->
                val bytes = raw.toByteArray(Charsets.UTF_8)
                BackupManifestEntry(
                    name = spec.key,
                    size = bytes.size,
                    sha256 = sha256Hex(bytes),
                    count = countFor(spec.key, raw),
                )
            }
        }
        val plaintextJson = MiniJson.stringify(linkedMapOf<String, Any?>(
            "format" to FORMAT,
            "version" to VERSION.toLong(),
            "createdAtMillis" to createdAtMillis,
            "appVersion" to appVersion,
            "manifest" to manifest.map { entry ->
                linkedMapOf<String, Any?>(
                    "name" to entry.name,
                    "size" to entry.size.toLong(),
                    "sha256" to entry.sha256,
                    "count" to entry.count?.toLong(),
                )
            },
            "entries" to LinkedHashMap<String, Any?>(entries),
        ))
        return seal(plaintextJson.toByteArray(Charsets.UTF_8),
            passphrase, iterations)
    }

    /** Seal an already-built plaintext. Internal test seam. */
    internal fun seal(
        plaintext: ByteArray,
        passphrase: CharArray,
        iterations: Int,
    ): ByteArray {
        if (plaintext.size > MAX_PLAINTEXT_BYTES) {
            throw BackupException(BackupException.TOO_LARGE,
                "backup plaintext too large")
        }
        val salt = ByteArray(SALT_BYTES).also { secureRandom.nextBytes(it) }
        val nonce = ByteArray(NONCE_BYTES).also { secureRandom.nextBytes(it) }
        val header = ByteArrayOutputStream().apply {
            write(MAGIC.toByteArray(Charsets.US_ASCII))
            write((VERSION ushr 8) and 0xFF)
            write(VERSION and 0xFF)
            write((iterations ushr 24) and 0xFF)
            write((iterations ushr 16) and 0xFF)
            write((iterations ushr 8) and 0xFF)
            write(iterations and 0xFF)
            write(salt.size)
            write(salt)
            write(nonce.size)
            write(nonce)
        }.toByteArray()
        val key = derive(passphrase, salt, iterations)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, nonce))
            cipher.updateAAD(header)
            val ciphertext = cipher.doFinal(plaintext)
            return header + ciphertext
        } catch (e: BackupException) {
            throw e
        } catch (e: Exception) {
            throw BackupException(BackupException.AUTH_FAILED,
                "backup encryption failed")
        } finally {
            key.fill(0)
            plaintext.fill(0)
        }
    }

    /**
     * Decrypt and fully validate a backup file. Any failure throws
     * [BackupException] and nothing is applied anywhere — this
     * function is pure.
     */
    fun decrypt(bytes: ByteArray, passphrase: CharArray): BackupPayload =
        decrypt(bytes, passphrase, MIN_ITERATIONS)

    internal fun decrypt(
        bytes: ByteArray,
        passphrase: CharArray,
        minIterations: Int,
    ): BackupPayload {
        enforcePassphrase(passphrase)
        if (bytes.size > MAX_FILE_BYTES) {
            throw BackupException(BackupException.TOO_LARGE,
                "backup file too large")
        }
        val magicBytes = MAGIC.toByteArray(Charsets.US_ASCII)
        // magic + version + iterations + saltLen + nonceLen minimum.
        if (bytes.size < magicBytes.size + 2 + 4 + 1 + 1 + 16) {
            throw malformed()
        }
        if (!bytes.copyOfRange(0, magicBytes.size)
                .contentEquals(magicBytes)) {
            throw malformed()
        }
        var offset = magicBytes.size
        val version = ((bytes[offset].toInt() and 0xFF) shl 8) or
            (bytes[offset + 1].toInt() and 0xFF)
        offset += 2
        if (version != VERSION) {
            throw BackupException(BackupException.UNKNOWN_VERSION,
                "unsupported backup version")
        }
        val iterations = ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)
        offset += 4
        if (iterations < minIterations || iterations > MAX_ITERATIONS) {
            throw malformed()
        }
        val saltLen = bytes[offset].toInt() and 0xFF
        offset += 1
        if (saltLen < 16 || saltLen > 64 ||
            offset + saltLen + 1 > bytes.size) {
            throw malformed()
        }
        val salt = bytes.copyOfRange(offset, offset + saltLen)
        offset += saltLen
        val nonceLen = bytes[offset].toInt() and 0xFF
        offset += 1
        if (nonceLen != NONCE_BYTES ||
            offset + nonceLen + 16 > bytes.size) {
            throw malformed()
        }
        val nonce = bytes.copyOfRange(offset, offset + nonceLen)
        offset += nonceLen
        val header = bytes.copyOfRange(0, offset)
        val ciphertext = bytes.copyOfRange(offset, bytes.size)
        if (ciphertext.size - 16 > MAX_PLAINTEXT_BYTES) {
            throw BackupException(BackupException.TOO_LARGE,
                "backup plaintext too large")
        }
        val key = derive(passphrase, salt, iterations)
        val plaintext = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, nonce))
            cipher.updateAAD(header)
            cipher.doFinal(ciphertext)
        } catch (e: AEADBadTagException) {
            throw BackupException(BackupException.AUTH_FAILED,
                "decryption failed (wrong passphrase or corrupted backup)")
        } catch (e: BackupException) {
            throw e
        } catch (e: Exception) {
            throw BackupException(BackupException.AUTH_FAILED,
                "backup decryption failed")
        } finally {
            key.fill(0)
        }
        try {
            return parsePayload(plaintext)
        } finally {
            plaintext.fill(0)
        }
    }

    private fun parsePayload(plaintext: ByteArray): BackupPayload {
        val root = try {
            MiniJson.parseObject(String(plaintext, Charsets.UTF_8))
        } catch (e: Exception) {
            throw malformed()
        }
        if (root["format"] != FORMAT) throw malformed()
        val version = root["version"] as? Long ?: throw malformed()
        if (version != VERSION.toLong()) {
            throw BackupException(BackupException.UNKNOWN_VERSION,
                "unsupported backup version")
        }
        val createdAt = (root["createdAtMillis"] as? Number)?.toLong()
            ?: throw malformed()
        val appVersion = root["appVersion"] as? String
        val rawEntries = root["entries"] as? Map<*, *> ?: throw malformed()
        if (rawEntries.size > MAX_ENTRIES) {
            throw BackupException(BackupException.TOO_LARGE,
                "backup has too many entries")
        }
        val entries = LinkedHashMap<String, String>()
        for ((name, value) in rawEntries) {
            val key = name as? String ?: throw malformed()
            val raw = value as? String ?: throw malformed()
            entries[key] = raw
        }
        validateEntries(entries)
        // Manifest: exact name set + size + SHA-256 + count per entry.
        val rawManifest = root["manifest"] as? List<*> ?: throw malformed()
        if (rawManifest.size != entries.size) throw manifestMismatch()
        val manifest = ArrayList<BackupManifestEntry>()
        val seen = HashSet<String>()
        for (item in rawManifest) {
            val map = item as? Map<*, *> ?: throw manifestMismatch()
            val name = map["name"] as? String ?: throw manifestMismatch()
            val size = (map["size"] as? Number)?.toLong()
                ?: throw manifestMismatch()
            val sha = map["sha256"] as? String ?: throw manifestMismatch()
            val count = when (val c = map["count"]) {
                null -> null
                is Number -> c.toInt()
                else -> throw manifestMismatch()
            }
            if (!seen.add(name)) throw manifestMismatch()
            val raw = entries[name] ?: throw manifestMismatch()
            val rawBytes = raw.toByteArray(Charsets.UTF_8)
            if (size != rawBytes.size.toLong() ||
                sha != sha256Hex(rawBytes) ||
                count != countFor(name, raw)) {
                throw manifestMismatch()
            }
            manifest.add(BackupManifestEntry(name, rawBytes.size, sha, count))
        }
        if (seen != entries.keys) throw manifestMismatch()
        return BackupPayload(createdAt, appVersion, entries, manifest)
    }

    /**
     * Structural validation of raw store payloads, applied to
     * incoming entries before preview/plan and to outgoing entries
     * at export. Identity-bearing payloads (accounts, vault) are
     * checked strictly (unique non-blank ids); cache-shaped payloads
     * only for their outer shape, matching each store's own tolerant
     * reader. Unknown keys fail closed so a newer app's data is
     * never silently dropped by an older importer.
     */
    fun validateEntries(entries: Map<String, String>) {
        if (entries.size > MAX_ENTRIES) {
            throw BackupException(BackupException.TOO_LARGE,
                "backup has too many entries")
        }
        var total = 0L
        for ((key, raw) in entries) {
            if (key !in INVENTORY_KEYS) {
                throw BackupException(BackupException.UNKNOWN_ENTRY,
                    "backup contains an unknown entry")
            }
            val size = raw.toByteArray(Charsets.UTF_8).size
            if (size > MAX_ENTRY_BYTES) {
                throw BackupException(BackupException.TOO_LARGE,
                    "backup entry too large")
            }
            total += size
            if (total > MAX_PLAINTEXT_BYTES) {
                throw BackupException(BackupException.TOO_LARGE,
                    "backup too large")
            }
            validateEntry(key, raw)
        }
    }

    private fun validateEntry(key: String, raw: String) {
        when (key) {
            in COUNTER_KEYS -> {
                val value = raw.toLongOrNull()
                if (value == null || value < -1L) throw malformed()
            }
            KEY_ACCOUNTS -> {
                val accounts = parseObject(raw)?.get("accounts") as? List<*>
                    ?: throw malformed()
                val ids = HashSet<String>()
                for (item in accounts) {
                    val map = item as? Map<*, *> ?: throw malformed()
                    val id = map["id"] as? String
                    if (id.isNullOrBlank() || !ids.add(id)) {
                        throw malformed()
                    }
                }
            }
            KEY_VAULT -> {
                val root = parseObject(raw) ?: throw malformed()
                val v = root["v"] as? Long
                if (v != null && v != 1L) {
                    throw BackupException(
                        BackupException.UNKNOWN_VERSION,
                        "unsupported vault document version")
                }
                val kem = root["kem"]
                if (kem != null && kem != "none") {
                    throw BackupException(
                        BackupException.UNKNOWN_VERSION,
                        "unsupported vault kem")
                }
                val entries = root["entries"] as? List<*>
                    ?: throw malformed()
                val ids = HashSet<String>()
                for (item in entries) {
                    val map = item as? Map<*, *> ?: throw malformed()
                    val id = map["accountId"] as? String
                    if (id.isNullOrBlank() || !ids.add(id)) {
                        throw malformed()
                    }
                }
            }
            in BY_ACCOUNT_KEYS -> {
                val root = parseObject(raw) ?: throw malformed()
                val byAccount = root["byAccount"]
                if (byAccount != null && byAccount !is Map<*, *>) {
                    throw malformed()
                }
            }
            KEY_FINGERPRINTS -> {
                val root = parseObject(raw) ?: throw malformed()
                val accounts = root["accounts"]
                if (accounts != null && accounts !is Map<*, *>) {
                    throw malformed()
                }
            }
            KEY_RECENTS -> {
                val root = parseObject(raw) ?: throw malformed()
                val entries = root["entries"]
                if (entries != null && entries !is List<*>) {
                    throw malformed()
                }
            }
            KEY_MCP_AUDIT -> {
                if (parseList(raw) == null) throw malformed()
            }
            in SINGLETON_KEYS -> {
                if (parseObject(raw) == null) throw malformed()
            }
            else -> throw BackupException(
                BackupException.UNKNOWN_ENTRY,
                "backup contains an unknown entry")
        }
    }

    // ------------------------------------------------------------------
    // Preview / plan (merge + overwrite)
    // ------------------------------------------------------------------

    /**
     * Current-vs-incoming preview. [current] maps every inventory
     * key to its raw payload or null when absent.
     */
    fun preview(
        current: Map<String, String?>,
        payload: BackupPayload,
    ): BackupPreview {
        val sections = INVENTORY.map { spec ->
            val cur = current[spec.key]
            val inc = payload.entries[spec.key]
            val (newCount, conflictCount) = diffCounts(spec.key, cur, inc)
            BackupSectionPreview(
                spec = spec,
                currentPresent = cur != null,
                incomingPresent = inc != null,
                currentCount = cur?.let { countFor(spec.key, it) },
                incomingCount = inc?.let { countFor(spec.key, it) },
                newCount = newCount,
                conflictCount = conflictCount,
            )
        }
        return BackupPreview(
            createdAtMillis = payload.createdAtMillis,
            appVersion = payload.appVersion,
            sections = sections,
            accountEmailConflicts = accountEmailConflicts(
                current[KEY_ACCOUNTS], payload.entries[KEY_ACCOUNTS]),
            totalIncomingBytes = payload.entries.values.sumOf {
                it.toByteArray(Charsets.UTF_8).size
            },
        )
    }

    /**
     * Compute the staged final raw value for every inventory key
     * (null = absent/delete). Pure: nothing is written here.
     */
    fun plan(
        current: Map<String, String?>,
        payload: BackupPayload,
        mode: BackupMode,
    ): Map<String, String?> {
        validateEntries(payload.entries)
        val incoming = payload.entries
        val staged = LinkedHashMap<String, String?>()
        if (mode == BackupMode.OVERWRITE) {
            for (spec in INVENTORY) {
                staged[spec.key] = if (spec.key in COUNTER_KEYS) {
                    counterMax(current[spec.key], incoming[spec.key])
                } else {
                    incoming[spec.key]
                }
            }
            return staged
        }
        // MERGE, existing wins. Accounts first: skipped incoming
        // account ids filter their dependent per-account entries.
        val (mergedAccounts, skippedIds) = mergeAccounts(
            current[KEY_ACCOUNTS], incoming[KEY_ACCOUNTS])
        staged[KEY_ACCOUNTS] = mergedAccounts
        staged[KEY_VAULT] = mergeVault(
            current[KEY_VAULT], incoming[KEY_VAULT], skippedIds)
        for (key in BY_ACCOUNT_KEYS) {
            staged[key] = mergeByAccount(
                current[key], incoming[key], "byAccount", skippedIds)
        }
        staged[KEY_FINGERPRINTS] = mergeByAccount(
            current[KEY_FINGERPRINTS], incoming[KEY_FINGERPRINTS],
            "accounts", skippedIds)
        staged[KEY_RECENTS] = mergeRecents(
            current[KEY_RECENTS], incoming[KEY_RECENTS], skippedIds)
        staged[KEY_MCP_AUDIT] = mergeAudit(
            current[KEY_MCP_AUDIT], incoming[KEY_MCP_AUDIT])
        for (key in SINGLETON_KEYS) {
            staged[key] = current[key] ?: incoming[key]
        }
        for (key in COUNTER_KEYS) {
            staged[key] = counterMax(current[key], incoming[key])
        }
        // Return in inventory order for deterministic apply/journal.
        val ordered = LinkedHashMap<String, String?>()
        for (spec in INVENTORY) ordered[spec.key] = staged[spec.key]
        return ordered
    }

    private fun counterMax(current: String?, incoming: String?): String? {
        val cur = current?.toLongOrNull()
        val inc = incoming?.toLongOrNull()
        if (cur == null && inc == null) return null
        return maxOf(cur ?: Long.MIN_VALUE, inc ?: Long.MIN_VALUE)
            .toString()
    }

    /** Returns merged payload + incoming account ids skipped. */
    private fun mergeAccounts(
        current: String?,
        incoming: String?,
    ): Pair<String?, Set<String>> {
        if (incoming == null) return current to emptySet()
        if (current == null) return incoming to emptySet()
        val curRoot = parseObject(current) ?: throw currentMalformed()
        val incRoot = parseObject(incoming) ?: throw malformed()
        val curList = curRoot["accounts"] as? List<*>
            ?: throw currentMalformed()
        val incList = incRoot["accounts"] as? List<*> ?: throw malformed()
        val existingIds = HashSet<String>()
        val existingEmailCf = HashSet<Pair<String, String?>>()
        val result = ArrayList<Any?>()
        for (item in curList) {
            val map = item as? Map<*, *> ?: throw currentMalformed()
            (map["id"] as? String)?.let { existingIds.add(it) }
            emailCfKey(map)?.let { existingEmailCf.add(it) }
            result.add(deepCopy(map))
        }
        val skipped = LinkedHashSet<String>()
        var appended = false
        val incomingSorted = incList
            .filterIsInstance<Map<*, *>>()
            .sortedBy { (it["sortOrder"] as? Number)?.toLong() ?: 0L }
        for (map in incomingSorted) {
            val id = map["id"] as? String ?: continue
            if (id in existingIds) continue // conflict: existing wins
            val emailCf = emailCfKey(map)
            if (emailCf != null && emailCf in existingEmailCf) {
                skipped.add(id) // same person, different local id
                continue
            }
            existingIds.add(id)
            if (emailCf != null) existingEmailCf.add(emailCf)
            result.add(deepCopy(map))
            appended = true
        }
        if (!appended) return current to skipped
        // Renumber sortOrder to list position so appended accounts
        // land after existing ones in manual order.
        result.forEachIndexed { index, item ->
            @Suppress("UNCHECKED_CAST")
            (item as? MutableMap<String, Any?>)
                ?.set("sortOrder", index.toLong())
        }
        val root = LinkedHashMap<String, Any?>(curRoot)
        root["accounts"] = result
        return MiniJson.stringify(root) to skipped
    }

    private fun emailCfKey(map: Map<*, *>): Pair<String, String?>? {
        val email = (map["email"] as? String)?.trim()?.lowercase()
        if (email.isNullOrEmpty()) return null
        return email to (map["cloudflareAccountId"] as? String)
    }

    private fun accountEmailConflicts(
        current: String?,
        incoming: String?,
    ): Int? {
        if (current == null || incoming == null) return 0
        val curList = parseObject(current)?.get("accounts") as? List<*>
            ?: return null
        val incList = parseObject(incoming)?.get("accounts") as? List<*>
            ?: return null
        val existingIds = HashSet<String>()
        val existingEmailCf = HashSet<Pair<String, String?>>()
        for (item in curList) {
            val map = item as? Map<*, *> ?: continue
            (map["id"] as? String)?.let { existingIds.add(it) }
            emailCfKey(map)?.let { existingEmailCf.add(it) }
        }
        var conflicts = 0
        for (item in incList) {
            val map = item as? Map<*, *> ?: continue
            val id = map["id"] as? String ?: continue
            if (id in existingIds) continue
            val emailCf = emailCfKey(map)
            if (emailCf != null && emailCf in existingEmailCf) conflicts++
        }
        return conflicts
    }

    private fun mergeVault(
        current: String?,
        incoming: String?,
        skippedIds: Set<String>,
    ): String? {
        if (incoming == null) return current
        if (current == null) {
            // Still drop entries for accounts skipped by email
            // conflict (can only happen when current accounts exist
            // but no current vault).
            if (skippedIds.isEmpty()) return incoming
            val root = parseObject(incoming) ?: throw malformed()
            val entries = root["entries"] as? List<*> ?: throw malformed()
            val kept = entries.filter { item ->
                (item as? Map<*, *>)?.get("accountId") !in skippedIds
            }
            if (kept.size == entries.size) return incoming
            val out = LinkedHashMap<String, Any?>(root)
            out["entries"] = kept.map { deepCopy(it) }
            return MiniJson.stringify(out)
        }
        val curRoot = parseObject(current) ?: throw currentMalformed()
        val incRoot = parseObject(incoming) ?: throw malformed()
        val curEntries = curRoot["entries"] as? List<*>
            ?: throw currentMalformed()
        val incEntries = incRoot["entries"] as? List<*>
            ?: throw malformed()
        val existingIds = HashSet<String>()
        val result = ArrayList<Any?>()
        for (item in curEntries) {
            val map = item as? Map<*, *> ?: throw currentMalformed()
            (map["accountId"] as? String)?.let { existingIds.add(it) }
            result.add(deepCopy(map))
        }
        var appended = false
        for (item in incEntries) {
            val map = item as? Map<*, *> ?: continue
            val id = map["accountId"] as? String ?: continue
            if (id in existingIds || id in skippedIds) continue
            existingIds.add(id)
            result.add(deepCopy(map))
            appended = true
        }
        if (!appended) return current
        // Vault settings + passphrase verifier: existing wins (the
        // current root is kept whole, only entries grow).
        val root = LinkedHashMap<String, Any?>(curRoot)
        root["entries"] = result
        return MiniJson.stringify(root)
    }

    /** Union of a per-account map ([field] = byAccount / accounts). */
    private fun mergeByAccount(
        current: String?,
        incoming: String?,
        field: String,
        skippedIds: Set<String>,
    ): String? {
        if (incoming == null) return current
        if (current == null) {
            if (skippedIds.isEmpty()) return incoming
            val root = parseObject(incoming) ?: throw malformed()
            val map = root[field] as? Map<*, *> ?: return incoming
            val kept = LinkedHashMap<String, Any?>()
            for ((k, v) in map) {
                if (k is String && k !in skippedIds) kept[k] = deepCopy(v)
            }
            if (kept.size == map.size) return incoming
            val out = LinkedHashMap<String, Any?>(root)
            out[field] = kept
            return MiniJson.stringify(out)
        }
        val curRoot = parseObject(current) ?: throw currentMalformed()
        val incRoot = parseObject(incoming) ?: throw malformed()
        val curMap = curRoot[field] as? Map<*, *> ?: emptyMap<Any?, Any?>()
        val incMap = incRoot[field] as? Map<*, *> ?: emptyMap<Any?, Any?>()
        val result = LinkedHashMap<String, Any?>()
        for ((k, v) in curMap) {
            if (k is String) result[k] = deepCopy(v)
        }
        var appended = false
        for ((k, v) in incMap) {
            if (k !is String || k in result || k in skippedIds) continue
            result[k] = deepCopy(v)
            appended = true
        }
        if (!appended) return current
        val root = LinkedHashMap<String, Any?>(curRoot)
        root[field] = result
        return MiniJson.stringify(root)
    }

    private fun mergeRecents(
        current: String?,
        incoming: String?,
        skippedIds: Set<String>,
    ): String? {
        if (incoming == null) return current
        if (current == null) return incoming
        val curRoot = parseObject(current) ?: throw currentMalformed()
        val incRoot = parseObject(incoming) ?: throw malformed()
        val curEntries = curRoot["entries"] as? List<*> ?: emptyList<Any?>()
        val incEntries = incRoot["entries"] as? List<*> ?: emptyList<Any?>()
        val seen = HashSet<Pair<String, String>>()
        val result = ArrayList<Map<*, *>>()
        for (item in curEntries) {
            val map = item as? Map<*, *> ?: continue
            val a = map["a"] as? String ?: continue
            val p = map["p"] as? String ?: continue
            if (seen.add(a to p)) result.add(map)
        }
        var appended = false
        for (item in incEntries) {
            val map = item as? Map<*, *> ?: continue
            val a = map["a"] as? String ?: continue
            val p = map["p"] as? String ?: continue
            if (a in skippedIds) continue
            if (seen.add(a to p)) {
                result.add(map)
                appended = true
            }
        }
        if (!appended) return current
        val sorted = result
            .sortedByDescending { (it["t"] as? Number)?.toLong() ?: 0L }
            .take(RecentVisitsCap)
        val root = LinkedHashMap<String, Any?>(curRoot)
        root["entries"] = sorted.map { deepCopy(it) }
        return MiniJson.stringify(root)
    }

    private fun mergeAudit(current: String?, incoming: String?): String? {
        if (incoming == null) return current
        if (current == null) return incoming
        val curList = parseList(current) ?: throw currentMalformed()
        val incList = parseList(incoming) ?: throw malformed()
        val seen = HashSet<String>()
        val result = ArrayList<Map<*, *>>()
        for (item in curList) {
            val map = item as? Map<*, *> ?: continue
            val id = map["id"] as? String
            if (id == null || seen.add(id)) result.add(map)
        }
        var appended = false
        for (item in incList) {
            val map = item as? Map<*, *> ?: continue
            val id = map["id"] as? String
            if (id != null && !seen.add(id)) continue
            result.add(map)
            appended = true
        }
        if (!appended) return current
        val sorted = result
            .sortedBy { (it["timestampMs"] as? Number)?.toLong() ?: 0L }
            .takeLast(AuditCap)
        return MiniJson.stringify(sorted.map { deepCopy(it) })
    }

    /** Mirrors RecentVisitsStore.MAX_ENTRIES without an Android dep. */
    private const val RecentVisitsCap = 50

    /** Mirrors McpAuditRetention default maxEntries. */
    private const val AuditCap = 500

    /** (new, conflict) counts for one section; nulls if unparseable. */
    private fun diffCounts(
        key: String,
        current: String?,
        incoming: String?,
    ): Pair<Int?, Int?> {
        if (incoming == null) return 0 to 0
        if (current == null) return countFor(key, incoming) to 0
        return try {
            when (key) {
                KEY_ACCOUNTS -> {
                    val curIds = accountIds(current)
                    val incIds = accountIds(incoming)
                    if (curIds == null || incIds == null) {
                        null to null
                    } else {
                        val emailConflicts = accountEmailConflicts(
                            current, incoming) ?: 0
                        val conflicts = incIds.count { it in curIds } +
                            emailConflicts
                        (incIds.size - conflicts) to conflicts
                    }
                }
                KEY_VAULT -> idDiff(
                    vaultIds(current), vaultIds(incoming))
                in BY_ACCOUNT_KEYS -> idDiff(
                    mapKeys(current, "byAccount"),
                    mapKeys(incoming, "byAccount"))
                KEY_FINGERPRINTS -> idDiff(
                    mapKeys(current, "accounts"),
                    mapKeys(incoming, "accounts"))
                KEY_RECENTS -> idDiff(
                    recentKeys(current), recentKeys(incoming))
                KEY_MCP_AUDIT -> idDiff(
                    auditIds(current), auditIds(incoming))
                in COUNTER_KEYS -> 0 to 0
                in SINGLETON_KEYS ->
                    0 to if (current == incoming) 0 else 1
                else -> null to null
            }
        } catch (e: Exception) {
            null to null
        }
    }

    private fun idDiff(
        current: Set<String>?,
        incoming: Set<String>?,
    ): Pair<Int?, Int?> {
        if (current == null || incoming == null) return null to null
        val conflicts = incoming.count { it in current }
        return (incoming.size - conflicts) to conflicts
    }

    private fun accountIds(raw: String): Set<String>? {
        val list = parseObject(raw)?.get("accounts") as? List<*>
            ?: return null
        return list.mapNotNull {
            (it as? Map<*, *>)?.get("id") as? String
        }.toSet()
    }

    private fun vaultIds(raw: String): Set<String>? {
        val list = parseObject(raw)?.get("entries") as? List<*>
            ?: return null
        return list.mapNotNull {
            (it as? Map<*, *>)?.get("accountId") as? String
        }.toSet()
    }

    private fun mapKeys(raw: String, field: String): Set<String>? {
        val map = parseObject(raw)?.get(field) as? Map<*, *> ?: return null
        return map.keys.filterIsInstance<String>().toSet()
    }

    private fun recentKeys(raw: String): Set<String>? {
        val list = parseObject(raw)?.get("entries") as? List<*>
            ?: return null
        return list.mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            val a = map["a"] as? String ?: return@mapNotNull null
            val p = map["p"] as? String ?: return@mapNotNull null
            "$a\u0000$p"
        }.toSet()
    }

    private fun auditIds(raw: String): Set<String>? {
        val list = parseList(raw) ?: return null
        return list.mapNotNull {
            (it as? Map<*, *>)?.get("id") as? String
        }.toSet()
    }

    /**
     * Account ids in an accounts.v1 payload (empty when absent or
     * unparseable). The host uses this after an overwrite import to
     * delete WebView profiles of accounts that no longer exist, so
     * their sessions do not linger orphaned on the device.
     */
    fun accountIdsOf(raw: String?): Set<String> =
        raw?.let { accountIds(it) } ?: emptySet()

    // ------------------------------------------------------------------
    // Atomic apply + journal recovery
    // ------------------------------------------------------------------

    /**
     * Apply [staged] (from [plan]) atomically: snapshot, journal,
     * write/delete, drop journal. On any failure the snapshot is
     * restored before rethrowing; if even rollback fails the journal
     * is left in place for [recoverIfNeeded] at next startup.
     * Callers must quiesce writers first (stop MCP, lock vault):
     * this function serializes its own writes, not other stores'.
     */
    fun apply(kv: BackupRawKv, staged: Map<String, String?>) {
        for (key in staged.keys) {
            if (key !in INVENTORY_KEYS) {
                throw BackupException(BackupException.UNKNOWN_ENTRY,
                    "staged entry is not in the backup inventory")
            }
        }
        val snapshot = LinkedHashMap<String, String?>()
        for (key in staged.keys) snapshot[key] = kv.read(key)
        val changed = staged.filter { (key, value) ->
            snapshot[key] != value
        }
        if (changed.isEmpty()) return
        val journal = MiniJson.stringify(linkedMapOf<String, Any?>(
            "v" to 1L,
            "snapshot" to LinkedHashMap<String, Any?>(snapshot),
            "staged" to LinkedHashMap<String, Any?>(staged),
        ))
        try {
            kv.write(JOURNAL_KEY, journal)
        } catch (e: Exception) {
            throw BackupException(BackupException.APPLY_FAILED,
                "backup apply aborted before any change")
        }
        try {
            for ((key, value) in changed) {
                if (value == null) kv.delete(key) else kv.write(key, value)
            }
            kv.delete(JOURNAL_KEY)
        } catch (e: Exception) {
            try {
                restoreSnapshot(kv, snapshot)
                kv.delete(JOURNAL_KEY)
            } catch (rollbackError: Exception) {
                throw BackupException(
                    BackupException.APPLY_ROLLBACK_FAILED,
                    "backup apply failed and rollback did not complete; " +
                        "restart the app to finish recovery")
            }
            throw BackupException(BackupException.APPLY_FAILED,
                "backup apply failed; previous data restored")
        }
    }

    /**
     * Startup recovery: if a journal survives, a previous apply was
     * interrupted (process death) — restore its snapshot before any
     * store loads. Returns true when a recovery ran. A corrupt
     * journal fails closed ([BackupException.JOURNAL_CORRUPT])
     * rather than guessing which generation is live.
     */
    fun recoverIfNeeded(kv: BackupRawKv): Boolean {
        val raw = kv.read(JOURNAL_KEY) ?: return false
        val root = try {
            MiniJson.parseObject(raw)
        } catch (e: Exception) {
            throw journalCorrupt()
        }
        if (root["v"] != 1L) throw journalCorrupt()
        val snapshotRaw = root["snapshot"] as? Map<*, *>
            ?: throw journalCorrupt()
        val snapshot = LinkedHashMap<String, String?>()
        for ((key, value) in snapshotRaw) {
            if (key !is String || key !in INVENTORY_KEYS) {
                throw journalCorrupt()
            }
            if (value != null && value !is String) throw journalCorrupt()
            snapshot[key] = value as String?
        }
        restoreSnapshot(kv, snapshot)
        kv.delete(JOURNAL_KEY)
        return true
    }

    private fun restoreSnapshot(
        kv: BackupRawKv,
        snapshot: Map<String, String?>,
    ) {
        for ((key, value) in snapshot) {
            if (kv.read(key) == value) continue
            if (value == null) kv.delete(key) else kv.write(key, value)
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun enforcePassphrase(passphrase: CharArray) {
        try {
            PassphraseEnvelope.enforcePassphrasePolicy(String(passphrase))
        } catch (e: NativeCryptoException) {
            throw BackupException(BackupException.WEAK_PASSPHRASE,
                "passphrase must be at least " +
                    "$MIN_PASSPHRASE_LENGTH characters and not a " +
                    "single repeated character")
        }
    }

    private fun derive(
        passphrase: CharArray,
        salt: ByteArray,
        iterations: Int,
    ): ByteArray = try {
        PassphraseEnvelope.deriveKey(String(passphrase), salt, iterations)
    } catch (e: Exception) {
        throw BackupException(BackupException.AUTH_FAILED,
            "key derivation failed")
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun parseObject(raw: String): Map<String, Any?>? = try {
        MiniJson.parseObject(raw)
    } catch (e: Exception) {
        null
    }

    private fun parseList(raw: String): List<*>? = try {
        MiniJson.parse(raw) as? List<*>
    } catch (e: Exception) {
        null
    }

    /** Deep copy through JSON so merged maps are safely mutable. */
    private fun deepCopy(value: Any?): Any? =
        MiniJson.parse(MiniJson.stringify(value))

    private fun malformed() = BackupException(
        BackupException.MALFORMED, "malformed backup file")

    private fun manifestMismatch() = BackupException(
        BackupException.MANIFEST_MISMATCH,
        "backup manifest does not match its contents")

    private fun currentMalformed() = BackupException(
        BackupException.CURRENT_MALFORMED,
        "current stored data is malformed; merge aborted, " +
            "nothing changed")

    private fun journalCorrupt() = BackupException(
        BackupException.JOURNAL_CORRUPT,
        "interrupted backup recovery data is corrupt")
}
