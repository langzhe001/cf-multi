package io.github.cfmulti.cf_multi.core

import android.content.Context
import java.io.File

/**
 * Injected persistence (core `KvStore`, account_store.dart:188-192).
 * Implementations that touch disk MUST encrypt ([EncryptedFileKvStore]);
 * this interface only moves opaque strings. Synchronous: the Flutter
 * build serialized every mutation on one background thread, and the
 * native stores do the same with synchronized blocks — callers must not
 * invoke load/save on the UI thread for large payloads, but account
 * payloads are small and PBKDF2 never runs on this path.
 */
interface KvStore {
    fun read(key: String): String?
    fun write(key: String, value: String)
    fun delete(key: String)
}

/** Test/dev only. Never use for real credentials on device. */
class InMemoryKvStore : KvStore {
    private val data = HashMap<String, String>()

    @Synchronized
    override fun read(key: String): String? = data[key]

    @Synchronized
    override fun write(key: String, value: String) {
        data[key] = value
    }

    @Synchronized
    override fun delete(key: String) {
        data.remove(key)
    }
}

/** Text envelope crypto seam; [KeystoreEnvelope] is the real one. */
interface TextEnvelope {
    fun encrypt(plaintext: String): String
    fun decrypt(ciphertext: String): String
    fun isAvailable(): Boolean
}

/**
 * Encrypted file persistence — the native equivalent of the Flutter
 * build's `ChannelKvStore` (lib/core/channel_store.dart) plus the
 * `CfNativePlugin` file methods, collapsed into one direct call now
 * that there is no platform channel. The on-disk result is identical:
 *
 *  - key `accounts.v1` -> `<filesDir>/cf-multi/accounts.v1.enc`
 *    (directory `cf-multi`, `.enc` suffix, key charset `[A-Za-z0-9._-]`,
 *    no `..`);
 *  - file contents are exactly the [KeystoreEnvelope] base64 frame
 *    (single master key alias `cf-multi.master.v1`), UTF-8, no newline;
 *  - writes are atomic (tmp + fsync + rename) via [AtomicFiles].
 *
 * Fail-closed contract (channel_store.dart): values are encrypted
 * BEFORE any file write and decrypted only after a file read. Empty
 * ciphertext or a plaintext echo throws [CryptoUnavailableException]
 * and writes NOTHING. There is no plaintext fallback path in this file.
 */
class EncryptedFileKvStore(
    baseDir: File,
    private val envelope: TextEnvelope = KeystoreEnvelope(),
    private val directory: String = DEFAULT_DIRECTORY,
) : KvStore {

    private val files = AtomicFiles(baseDir)

    constructor(
        context: Context,
        envelope: TextEnvelope = KeystoreEnvelope(),
        directory: String = DEFAULT_DIRECTORY,
    ) : this(context.applicationContext.filesDir, envelope, directory)

    private fun pathFor(key: String): String {
        if (key.isEmpty() || key.contains("..") || !KEY_PATTERN.matches(key)) {
            throw IllegalArgumentException("unsafe storage key")
        }
        return "$directory/$key.enc"
    }

    /** True only if crypto positively reports usable (fail closed). */
    fun isCryptoAvailable(): Boolean = try {
        envelope.isAvailable()
    } catch (e: Exception) {
        false
    }

    @Synchronized
    override fun write(key: String, value: String) {
        val path = pathFor(key)
        val ciphertext = try {
            envelope.encrypt(value)
        } catch (e: CryptoUnavailableException) {
            throw e
        } catch (e: Exception) {
            // Do not embed the underlying error: it could contain plaintext.
            throw CryptoUnavailableException(
                "native encrypt failed; refusing plaintext fallback",
            )
        }
        if (ciphertext.isEmpty()) {
            throw CryptoUnavailableException(
                "native encrypt returned no ciphertext; refusing plaintext fallback",
            )
        }
        if (ciphertext == value) {
            throw CryptoUnavailableException(
                "native encrypt echoed plaintext; refusing to store it",
            )
        }
        val ok = try {
            files.write(path, ciphertext)
        } catch (e: Exception) {
            throw CryptoOperationException("native file write did not confirm")
        }
        if (!ok) throw CryptoOperationException("native file write did not confirm")
    }

    @Synchronized
    override fun read(key: String): String? {
        val path = pathFor(key)
        val contents = try {
            files.read(path)
        } catch (e: Exception) {
            throw CryptoOperationException("native file read failed")
        } ?: return null // genuinely absent
        if (contents.isEmpty()) {
            throw CryptoOperationException("stored ciphertext is malformed")
        }
        val plaintext = try {
            envelope.decrypt(contents)
        } catch (e: CryptoUnavailableException) {
            throw e
        } catch (e: Exception) {
            throw CryptoUnavailableException(
                "native decrypt returned no plaintext; refusing plaintext fallback",
            )
        }
        return plaintext
    }

    @Synchronized
    override fun delete(key: String) {
        val ok = try {
            files.delete(pathFor(key))
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: Exception) {
            throw CryptoOperationException("native file delete did not confirm")
        }
        if (!ok) throw CryptoOperationException("native file delete did not confirm")
    }

    companion object {
        const val DEFAULT_DIRECTORY = "cf-multi"
        private val KEY_PATTERN = Regex("^[A-Za-z0-9._-]+$")
    }
}
