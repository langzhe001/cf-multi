package io.github.cfmulti.cf_multi

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SafePathsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun acceptsNormalRelativePaths() {
        val base = tempFolder.root
        for (path in listOf(
            "accounts.enc",
            "cf-multi/accounts.enc",
            "cf-multi/a_b-c.d/e.enc",
            "a",
        )) {
            assertTrue(path, SafePaths.isValidRelativePath(path))
            val resolved = SafePaths.resolve(base, path)
            assertNotNull(path, resolved)
            assertTrue(
                resolved!!.path.startsWith(base.canonicalFile.path + File.separator),
            )
        }
        assertEquals(
            File(base.canonicalFile, "cf-multi/accounts.enc").path,
            SafePaths.resolve(base, "cf-multi/accounts.enc")!!.path,
        )
    }

    @Test
    fun rejectsTraversalAndAbsolutePaths() {
        val base = tempFolder.root
        for (path in listOf(
            "..",
            "../secret.enc",
            "cf-multi/../../secret.enc",
            "a/..",
            "a/../b",
            "/etc/passwd",
            "/cf-multi/accounts.enc",
            "cf-multi//accounts.enc",
            "cf-multi/./accounts.enc",
            "./accounts.enc",
            "cf-multi/",
            "",
            "a..b", // conservative: any ".." substring is rejected
        )) {
            assertFalse(path, SafePaths.isValidRelativePath(path))
            assertNull(path, SafePaths.resolve(base, path))
        }
    }

    @Test
    fun rejectsUnsafeCharacters() {
        val base = tempFolder.root
        for (path in listOf(
            "cf-multi\\accounts.enc",
            "cf-multi/accounts .enc",
            "cf-multi/accounts.enc ",
            "cf-multi/账号.enc",
            "cf-multi/accounts.enc\u0000",
            "C:/accounts.enc",
            "~/accounts.enc",
            "cf-multi/accounts.enc?x=1",
        )) {
            assertFalse(path, SafePaths.isValidRelativePath(path))
            assertNull(path, SafePaths.resolve(base, path))
        }
    }

    @Test
    fun rejectsSymlinkEscape() {
        val base = tempFolder.newFolder("files")
        val outside = tempFolder.newFolder("outside")
        val link = File(base, "link")
        try {
            Files.createSymbolicLink(link.toPath(), outside.toPath())
        } catch (e: Exception) {
            assumeTrue("symlinks unavailable on this host", false)
        }
        // Lexically valid, but canonical path escapes the base directory.
        assertTrue(SafePaths.isValidRelativePath("link/secret.enc"))
        assertNull(SafePaths.resolve(base, "link/secret.enc"))
    }

    @Test
    fun resolvedPathIsNotBaseItself() {
        val base = tempFolder.root
        assertNull(SafePaths.resolve(base, "."))
    }
}
