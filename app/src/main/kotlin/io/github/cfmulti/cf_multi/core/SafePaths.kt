package io.github.cfmulti.cf_multi.core

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Path validation for sandboxed file IO, ported verbatim from
 * `CfNativePlugin.kt` (Flutter tree). Pure JVM (only [File]) so it is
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
 * Sandboxed text-file IO under a base directory (the app's filesDir),
 * ported from `CfNativePlugin` readFile/writeFile/deleteFile with the
 * same limits and error codes:
 *  - read: null if absent; >16 MiB or non-file -> FILE_FAILED;
 *  - write: atomic publish (tmp in same dir + fsync + rename), so a
 *    crash mid-write leaves the previous ciphertext intact;
 *  - delete: true if deleted or already absent.
 * Contents are opaque here; callers pass ciphertext only (see
 * [EncryptedFileKvStore]). Nothing here logs.
 */
class AtomicFiles(private val baseDir: File) {

    fun read(path: String): String? {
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

    fun write(path: String, contents: String): Boolean {
        val file = resolveOrThrow(path)
        val parent = file.parentFile ?: throw fileFailed("file write failed")
        try {
            if (!parent.exists() && !parent.mkdirs()) {
                throw fileFailed("file write failed")
            }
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

    fun delete(path: String): Boolean {
        val file = resolveOrThrow(path)
        if (!file.exists()) return true
        if (!file.isFile) throw fileFailed("path is not a file")
        return file.delete()
    }

    private fun resolveOrThrow(path: String): File =
        SafePaths.resolve(baseDir, path)
            ?: throw NativeCryptoException(
                NativeCryptoException.INVALID_PATH,
                "unsafe file path",
            )

    private fun fileFailed(message: String): NativeCryptoException =
        NativeCryptoException(NativeCryptoException.FILE_FAILED, message)

    companion object {
        const val MAX_FILE_BYTES = 16L * 1024 * 1024
    }
}
