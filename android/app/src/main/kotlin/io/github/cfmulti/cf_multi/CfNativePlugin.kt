package io.github.cfmulti.cf_multi

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.Executors

/**
 * Path validation for the file methods. Pure JVM (only [File]) so it is
 * host-unit-testable. A path is accepted only if it is a relative,
 * slash-separated name using a conservative charset, contains no `..`,
 * `.` or empty segments, and its canonical form stays strictly inside
 * the base directory (which also defeats symlink escapes).
 */
object SafePaths {
    private val ALLOWED = Regex("^[A-Za-z0-9._/-]+$")

    fun isValidRelativePath(path: String): Boolean {
        if (path.isEmpty() || path.length > 512) return false
        if (!ALLOWED.matches(path)) return false
        if (path.startsWith("/") || path.endsWith("/")) return false
        if (path.contains("..")) return false
        return path.split('/').all { it.isNotEmpty() && it != "." && it != ".." }
    }

    /** Resolved file inside [baseDir], or null if [path] is unsafe. */
    fun resolve(baseDir: File, path: String): File? {
        if (!isValidRelativePath(path)) return null
        val base = try {
            baseDir.canonicalFile
        } catch (e: IOException) {
            return null
        }
        val target = try {
            File(base, path).canonicalFile
        } catch (e: IOException) {
            return null
        }
        val basePrefix = base.path + File.separator
        if (!target.path.startsWith(basePrefix)) return null
        return target
    }
}

/**
 * `cf-multi/native` method channel: Keystore envelope crypto, passphrase
 * export crypto, and sandboxed file IO (see
 * `lib/core/crypto_contract.dart` for the Dart side of the contract).
 *
 * Methods:
 * - `encrypt {plaintext}` -> base64 Keystore envelope
 * - `decrypt {ciphertext}` -> plaintext
 * - `encryptWithPassphrase {plaintext, passphrase}` -> JSON envelope
 * - `decryptWithPassphrase {ciphertext, passphrase}` -> plaintext
 *   (`ciphertext` here is the whole JSON envelope string)
 * - `readFile {path}` -> contents, or null if absent
 * - `writeFile {path, contents}` -> true (atomic tmp + rename)
 * - `deleteFile {path}` -> true if deleted or already absent
 * - `cryptoAvailable {}` -> bool (Keystore probe round-trip)
 *
 * All work runs on a single background thread (PBKDF2 at 310k iterations
 * must not block the UI thread; serialization also keeps file writes
 * atomic with respect to each other) and results are posted back to the
 * main thread, as [MethodChannel.Result] requires.
 *
 * Errors are [NativeCryptoException] codes (`CRYPTO_UNAVAILABLE`,
 * `CRYPTO_FAILED`, `BAD_ARGS`, `INVALID_PATH`, `FILE_FAILED`) with
 * static messages — never plaintext, passphrases, keys, or contents.
 * Nothing here logs.
 *
 * Slice A wiring: `CfNativePlugin(this).register(flutterEngine.dartExecutor.binaryMessenger)`
 * from MainActivity.
 */
class CfNativePlugin(context: Context) {

    private val appContext: Context = context.applicationContext
    private val keystoreEnvelope = KeystoreEnvelope()
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun register(messenger: BinaryMessenger) {
        MethodChannel(messenger, CHANNEL_NAME).setMethodCallHandler { call, result ->
            executor.execute {
                try {
                    val value = dispatch(call)
                    mainHandler.post { result.success(value) }
                } catch (e: NativeCryptoException) {
                    mainHandler.post { result.error(e.code, e.message, null) }
                } catch (e: NotImplementedException) {
                    mainHandler.post { result.notImplemented() }
                } catch (e: Exception) {
                    // Deliberately generic: exception text could embed
                    // argument values, which may be secret material.
                    mainHandler.post {
                        result.error(
                            NativeCryptoException.CRYPTO_FAILED,
                            "native operation failed",
                            null,
                        )
                    }
                }
            }
        }
    }

    private class NotImplementedException : Exception()

    private fun dispatch(call: MethodCall): Any? = when (call.method) {
        "encrypt" -> keystoreEnvelope.encrypt(stringArg(call, "plaintext"))
        "decrypt" -> keystoreEnvelope.decrypt(stringArg(call, "ciphertext"))
        "encryptWithPassphrase" -> PassphraseEnvelope.encrypt(
            stringArg(call, "plaintext"),
            stringArg(call, "passphrase"),
        )
        "decryptWithPassphrase" -> PassphraseEnvelope.decrypt(
            stringArg(call, "ciphertext"),
            stringArg(call, "passphrase"),
        )
        "readFile" -> readFile(stringArg(call, "path"))
        "writeFile" -> writeFile(
            stringArg(call, "path"),
            stringArg(call, "contents"),
        )
        "deleteFile" -> deleteFile(stringArg(call, "path"))
        "cryptoAvailable" -> keystoreEnvelope.isAvailable()
        else -> throw NotImplementedException()
    }

    private fun stringArg(call: MethodCall, name: String): String {
        val args = call.arguments as? Map<*, *>
            ?: throw NativeCryptoException(
                NativeCryptoException.BAD_ARGS,
                "missing arguments",
            )
        return args[name] as? String
            ?: throw NativeCryptoException(
                NativeCryptoException.BAD_ARGS,
                "missing or non-string argument: $name",
            )
    }

    private fun resolveOrThrow(path: String): File =
        SafePaths.resolve(appContext.filesDir, path)
            ?: throw NativeCryptoException(
                NativeCryptoException.INVALID_PATH,
                "unsafe file path",
            )

    private fun readFile(path: String): String? {
        val file = resolveOrThrow(path)
        if (!file.exists()) return null
        if (!file.isFile) throw fileFailed("path is not a file")
        if (file.length() > MAX_FILE_BYTES) throw fileFailed("file too large")
        return try {
            file.readText(Charsets.UTF_8)
        } catch (e: IOException) {
            throw fileFailed("file read failed")
        }
    }

    private fun writeFile(path: String, contents: String): Boolean {
        val file = resolveOrThrow(path)
        val parent = file.parentFile ?: throw fileFailed("file write failed")
        try {
            if (!parent.exists() && !parent.mkdirs()) {
                throw fileFailed("file write failed")
            }
            // Atomic publish: write + fsync a temp file in the same
            // directory, then rename over the target. A crash mid-write
            // leaves the previous ciphertext intact, never a torn file.
            val tmp = File(parent, file.name + ".tmp")
            try {
                FileOutputStream(tmp).use { out ->
                    out.write(contents.toByteArray(Charsets.UTF_8))
                    out.flush()
                    out.channel.force(true)
                }
                if (!tmp.renameTo(file)) {
                    throw fileFailed("file write failed")
                }
            } finally {
                if (tmp.exists()) tmp.delete()
            }
            return true
        } catch (e: NativeCryptoException) {
            throw e
        } catch (e: IOException) {
            throw fileFailed("file write failed")
        }
    }

    private fun deleteFile(path: String): Boolean {
        val file = resolveOrThrow(path)
        if (!file.exists()) return true
        if (!file.isFile) throw fileFailed("path is not a file")
        return file.delete()
    }

    private fun fileFailed(message: String): NativeCryptoException =
        NativeCryptoException(NativeCryptoException.FILE_FAILED, message)

    companion object {
        const val CHANNEL_NAME = "cf-multi/native"
        private const val MAX_FILE_BYTES = 16L * 1024 * 1024
    }
}
