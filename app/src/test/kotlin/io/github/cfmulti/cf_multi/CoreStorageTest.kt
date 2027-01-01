package io.github.cfmulti.cf_multi

import io.github.cfmulti.cf_multi.core.AtomicFiles
import io.github.cfmulti.cf_multi.core.CryptoUnavailableException
import io.github.cfmulti.cf_multi.core.EncryptedFileKvStore
import io.github.cfmulti.cf_multi.core.NativeCryptoException
import io.github.cfmulti.cf_multi.core.SafePaths
import io.github.cfmulti.cf_multi.core.TextEnvelope
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CoreStorageTest {

    private fun tempDir(): File =
        Files.createTempDirectory("cf-multi-core-test").toFile()

    @Test
    fun safePathsRejectsEscapes() {
        val base = tempDir()
        assertTrue(SafePaths.isValidRelativePath("cf-multi/accounts.v1.enc"))
        for (bad in listOf(
            "",
            "/etc/passwd",
            "../secret",
            "cf-multi/../secret",
            "cf-multi//accounts.enc",
            "cf-multi/./accounts.enc",
            "cf-multi/accounts.enc/",
            "cf-multi/acc ounts.enc",
            "cf-multi\\accounts.enc",
            "a".repeat(513),
        )) {
            assertFalse("accepted: $bad", SafePaths.isValidRelativePath(bad))
            assertNull(SafePaths.resolve(base, bad))
        }
        val resolved = SafePaths.resolve(base, "cf-multi/accounts.v1.enc")!!
        assertTrue(
            resolved.path.startsWith(base.canonicalFile.path + File.separator),
        )
    }

    @Test
    fun atomicFilesWriteReadDeleteAndNoTmpLeftBehind() {
        val base = tempDir()
        val files = AtomicFiles(base)
        assertNull(files.read("cf-multi/accounts.v1.enc"))
        assertTrue(files.write("cf-multi/accounts.v1.enc", "ciphertext-1"))
        assertEquals("ciphertext-1", files.read("cf-multi/accounts.v1.enc"))
        assertTrue(files.write("cf-multi/accounts.v1.enc", "ciphertext-2"))
        assertEquals("ciphertext-2", files.read("cf-multi/accounts.v1.enc"))
        val dir = File(base, "cf-multi")
        assertEquals(
            listOf("accounts.v1.enc"),
            dir.list()!!.sorted(),
        )
        assertTrue(files.delete("cf-multi/accounts.v1.enc"))
        assertTrue(files.delete("cf-multi/accounts.v1.enc")) // already absent
        assertNull(files.read("cf-multi/accounts.v1.enc"))
        try {
            files.write("../escape", "x")
            fail("expected INVALID_PATH")
        } catch (e: NativeCryptoException) {
            assertEquals(NativeCryptoException.INVALID_PATH, e.code)
        }
    }

    /** Reversible fake envelope: prefix + reversed text. Never identity. */
    private class FakeEnvelope : TextEnvelope {
        var failEncrypt = false
        var echoPlaintext = false
        override fun encrypt(plaintext: String): String {
            if (failEncrypt) throw IllegalStateException("no keystore")
            if (echoPlaintext) return plaintext
            return "enc:" + plaintext.reversed()
        }
        override fun decrypt(ciphertext: String): String {
            if (!ciphertext.startsWith("enc:")) {
                throw IllegalStateException("bad envelope")
            }
            return ciphertext.removePrefix("enc:").reversed()
        }
        override fun isAvailable(): Boolean = !failEncrypt
    }

    @Test
    fun encryptedKvUsesFlutterPathsAndCiphertextOnly() {
        val base = tempDir()
        val kv = EncryptedFileKvStore(base, FakeEnvelope())
        assertNull(kv.read("accounts.v1"))
        kv.write("accounts.v1", """{"version":1,"accounts":[]}""")
        val onDisk = File(base, "cf-multi/accounts.v1.enc")
        assertTrue(onDisk.isFile)
        val contents = onDisk.readText(Charsets.UTF_8)
        assertTrue(contents.startsWith("enc:"))
        assertFalse(contents.contains("accounts"))
        assertEquals("""{"version":1,"accounts":[]}""", kv.read("accounts.v1"))
        kv.delete("accounts.v1")
        assertNull(kv.read("accounts.v1"))
        // Unsafe keys are rejected before touching disk.
        for (bad in listOf("", "..", "a/b", "a..b", "a b")) {
            try {
                kv.write(bad, "x")
                fail("accepted unsafe key: $bad")
            } catch (expected: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun encryptedKvFailsClosedWithoutWritingPlaintext() {
        val base = tempDir()
        val envelope = FakeEnvelope()
        val kv = EncryptedFileKvStore(base, envelope)
        assertTrue(kv.isCryptoAvailable())

        envelope.failEncrypt = true
        assertFalse(kv.isCryptoAvailable())
        try {
            kv.write("accounts.v1", "secret-payload")
            fail("expected CryptoUnavailableException")
        } catch (expected: CryptoUnavailableException) {
            // expected
        }
        assertFalse(File(base, "cf-multi/accounts.v1.enc").exists())

        envelope.failEncrypt = false
        envelope.echoPlaintext = true
        try {
            kv.write("accounts.v1", "secret-payload")
            fail("expected CryptoUnavailableException on plaintext echo")
        } catch (expected: CryptoUnavailableException) {
            // expected
        }
        assertFalse(File(base, "cf-multi/accounts.v1.enc").exists())

        // Corrupt stored ciphertext surfaces as unavailable, not plaintext.
        envelope.echoPlaintext = false
        val dir = File(base, "cf-multi").apply { mkdirs() }
        File(dir, "accounts.v1.enc").writeText("not-an-envelope")
        try {
            kv.read("accounts.v1")
            fail("expected CryptoUnavailableException on corrupt ciphertext")
        } catch (expected: CryptoUnavailableException) {
            // expected
        }
        // Empty stored file is malformed, not "absent".
        File(dir, "accounts.v1.enc").writeText("")
        try {
            kv.read("accounts.v1")
            fail("expected CryptoOperationException on empty ciphertext")
        } catch (expected: io.github.cfmulti.cf_multi.core.CryptoOperationException) {
            // expected
        }
    }
}
