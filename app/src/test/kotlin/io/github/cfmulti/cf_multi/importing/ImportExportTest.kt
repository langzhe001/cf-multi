package io.github.cfmulti.cf_multi.importing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Port of Flutter test/core_test.dart export/import checks + handlers. */
class ImportExportTest {

    private fun account(id: String, label: String, state: String = "unknown") =
        MetadataAccount(
            id = id,
            label = label,
            email = "hint@example.com",
            cloudflareAccountId = "acc-$id",
            loginState = state,
            createdAt = "2026-01-01T00:00:00.000Z",
            updatedAt = "2026-01-02T00:00:00.000Z",
        )

    @Test
    fun passphrasePolicy() {
        assertFalse(validatePassphrase("short").valid)
        assertFalse(validatePassphrase("aaaaaaaaaaaa").valid)
        assertTrue(validatePassphrase("correct horse battery staple").valid)
        assertTrue(validatePassphrase("abcd1234!@#x").valid)
    }

    @Test
    fun metadataRoundtripAndDowngrade() {
        val metadata = exportMetadata(
            listOf(
                account("a1", "Main", state = "loggedIn"),
                account("a2", "Second", state = "loginPending"),
            ),
            exportedAtMs = 1_800_000_000_000L,
        )
        assertFalse(metadata.contains("SECRET"))
        val imported = importMetadata(metadata)
        assertEquals(2, imported.size)
        assertEquals("Main", imported.first().label)
        // Claimed live/pending logins never import.
        assertTrue(imported.all { it.loginState == "unknown" })
    }

    @Test
    fun metadataRejectsSecretKeysFormatVersionDuplicates() {
        assertThrowsExport {
            importMetadata(
                """{"format":"cf-multi.metadata","version":1,"accounts":""" +
                    """[{"id":"x","label":"y","token":"abc"}]}""",
            )
        }
        assertThrowsExport {
            importMetadata("""{"format":"other","version":1,"accounts":[]}""")
        }
        assertThrowsExport {
            importMetadata(
                """{"format":"cf-multi.metadata","version":99,"accounts":[]}""",
            )
        }
        assertThrowsExport {
            importMetadata(
                """{"format":"cf-multi.metadata","version":1,"accounts":""" +
                    """[{"id":"x","label":"a"},{"id":"x","label":"b"}]}""",
            )
        }
        assertThrowsExport { importMetadata("not json") }
    }

    @Test
    fun envelopeRoundtripAndValidation() {
        val envelope = buildCredentialsEnvelope(
            ciphertext = ByteArray(48) { it.toByte() },
            salt = ByteArray(16) { (it + 1).toByte() },
            nonce = ByteArray(12) { (it + 2).toByte() },
            passphrase = "correct horse battery staple",
        )
        val encoded = envelope.encode()
        val decoded = decodeCredentialsEnvelope(encoded)
        assertEquals(CryptoContract.ENVELOPE_VERSION, decoded.version)
        assertEquals(CryptoContract.KDF_ALGORITHM, decoded.kdfAlgorithm)
        assertEquals(CryptoContract.DEFAULT_KDF_ITERATIONS, decoded.kdfIterations)
        assertEquals(48, decoded.ciphertextBytes.size)
        assertEquals(16, decoded.saltBytes.size)
        assertEquals(12, decoded.nonceBytes.size)
        assertFalse(encoded.contains("correct horse"))

        assertThrowsExport {
            buildCredentialsEnvelope(
                ByteArray(1), ByteArray(16), ByteArray(12), "short",
            )
        }
        assertThrowsExport {
            buildCredentialsEnvelope(
                ByteArray(1), ByteArray(4), ByteArray(12),
                "correct horse battery staple",
            )
        }
        assertThrowsExport {
            decodeCredentialsEnvelope(encoded.replace("\"version\": 1", "\"version\": 99"))
        }
        assertThrowsExport {
            decodeCredentialsEnvelope(
                encoded.replace(CryptoContract.CIPHER_ALGORITHM, "AES-128-CBC"),
            )
        }
        assertThrowsExport {
            decodeCredentialsEnvelope(
                encoded.replace(
                    "\"iterations\": ${CryptoContract.DEFAULT_KDF_ITERATIONS}",
                    "\"iterations\": 1000",
                ),
            )
        }
        assertThrowsExport { decodeCredentialsEnvelope("{}") }
        assertThrowsExport { decodeCredentialsEnvelope("[]") }
    }

    // --- handlers with fakes ---------------------------------------------------

    private class FakeStore(
        var metadata: List<MetadataAccount>,
    ) : ImportAccountStore {
        var prefill: Triple<String, String?, String?>? = null
        var pending: Pair<String, String>? = null
        var replaced: List<MetadataAccount>? = null
        override fun accounts() = metadata.map {
            ImportAccountRef(it.id, it.label, "未检测")
        }
        override fun activeAccountId() = metadata.firstOrNull()?.id
        override fun applyTokenPrefill(
            accountId: String,
            email: String?,
            cloudflareAccountId: String?,
        ) {
            prefill = Triple(accountId, email, cloudflareAccountId)
        }
        override fun markLoginPending(accountId: String, credentialKind: String) {
            pending = accountId to credentialKind
        }
        override fun metadataAccounts() = metadata
        override fun replaceAllFromImport(accounts: List<MetadataAccount>) {
            replaced = accounts
            metadata = accounts
        }
    }

    private class FakeSink(var supported: Boolean = true) : ProfileCookieSink {
        var imported: Pair<String, List<CookieEntry>>? = null
        val deleted = mutableListOf<String>()
        override fun multiProfileSupported() = supported
        override fun importCookies(accountId: String, cookies: List<CookieEntry>) {
            imported = accountId to cookies
        }
        override fun deleteProfile(accountId: String) {
            deleted += accountId
        }
    }

    /** Identity "crypto" producing a structurally valid envelope. */
    private class FakeCrypto : PassphraseCrypto {
        var lastPlaintext: String? = null
        override fun encrypt(plaintext: String, passphrase: String): String {
            lastPlaintext = plaintext
            return buildCredentialsEnvelope(
                plaintext.toByteArray(),
                ByteArray(16) { 1 },
                ByteArray(12) { 2 },
                passphrase,
            ).encode()
        }
        override fun decrypt(envelope: String, passphrase: String): String =
            String(decodeCredentialsEnvelope(envelope).ciphertextBytes)
    }

    private fun handlers(
        store: FakeStore,
        sink: FakeSink,
        http: TokenHttpGet = TokenHttpGet { TokenHttpResponse(500, "") },
    ) = ImportHandlers(store, sink, FakeCrypto(), http)

    @Test
    fun cookieHandlerFailClosedWithoutMultiProfile() {
        val store = FakeStore(listOf(account("a1", "Main")))
        val sink = FakeSink(supported = false)
        try {
            handlers(store, sink).applyCookies("a1", "a=b", CookieFormat.HEADER)
            fail("unsupported MULTI_PROFILE must refuse")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("MULTI_PROFILE"))
        }
        assertEquals(null, sink.imported)
        assertEquals(null, store.pending)
    }

    @Test
    fun cookieHandlerImportsAndMarksPendingNotLoggedIn() {
        val store = FakeStore(listOf(account("a1", "Main")))
        val sink = FakeSink()
        handlers(store, sink).applyCookies(
            "a1", "cf_clearance=SECRET; __cf_bm=SECRET2", CookieFormat.HEADER,
        )
        assertEquals(2, sink.imported!!.second.size)
        assertEquals("a1" to "cookie", store.pending)
    }

    @Test
    fun tokenHandlerPrefillsOnly() {
        val store = FakeStore(listOf(account("a1", "Main")))
        val http = TokenHttpGet { req ->
            when {
                req.uri.path.endsWith("/user/tokens/verify") -> TokenHttpResponse(
                    200,
                    """{"success":true,"result":{"id":"t1","status":"active"}}""",
                )
                req.uri.path.endsWith("/accounts") -> TokenHttpResponse(
                    200,
                    """{"success":true,"result":[{"id":"acc9","name":"Main"}]}""",
                )
                else -> TokenHttpResponse(
                    200,
                    """{"success":true,"result":{"email":"me@example.com"}}""",
                )
            }
        }
        handlers(store, FakeSink(), http).applyToken(
            "a1", "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-AB",
        )
        assertEquals(Triple("a1", "me@example.com", "acc9"), store.prefill)
        assertEquals(null, store.pending)
    }

    @Test
    fun metadataHandlerReplaceDeletesRemovedProfiles() {
        val store = FakeStore(
            listOf(account("a1", "Main"), account("gone", "Old")),
        )
        val sink = FakeSink()
        val h = handlers(store, sink)
        val envelope = h.exportMetadataEncrypted("correct horse battery staple")
        // Import a list without "gone": its profile must be deleted.
        val other = FakeStore(listOf(account("a1", "Main")))
        val incoming = handlers(other, FakeSink())
            .exportMetadataEncrypted("correct horse battery staple")
        h.importMetadataEncrypted(incoming, "correct horse battery staple")
        assertEquals(listOf("gone"), sink.deleted)
        assertEquals(listOf("a1"), store.replaced!!.map { it.id })
        assertTrue(envelope.contains(CryptoContract.CREDENTIALS_FORMAT))
    }

    @Test
    fun metadataCarriesNoteAndOpenFields() {
        val withFields = MetadataAccount(
            id = "a1", label = "Main",
            createdAt = "2026-01-01T00:00:00.000Z",
            updatedAt = "2026-01-02T00:00:00.000Z",
            note = "备注一", openMode = "custom",
            customOpenUrl = "https://dash.cloudflare.com/abc",
            lastUrl = "https://dash.cloudflare.com/xyz",
        )
        assertEquals(
            listOf(
                "id", "label", "email", "cloudflareAccountId", "tags",
                "credentialKind", "colorValue", "loginState", "sortOrder",
                "createdAt", "updatedAt", "lastVerifiedAt",
                "note", "openMode", "customOpenUrl", "lastUrl", "group",
            ),
            withFields.toJson().keys.toList(),
        )
        val imported = importMetadata(
            exportMetadata(listOf(withFields), exportedAtMs = 1_800_000_000_000L),
        ).single()
        assertEquals("备注一", imported.note)
        assertEquals("custom", imported.openMode)
        assertEquals("https://dash.cloudflare.com/abc", imported.customOpenUrl)
        assertEquals("https://dash.cloudflare.com/xyz", imported.lastUrl)
    }

    @Test
    fun metadataOldJsonDefaultsAndInvalidModeFallsBack() {
        // Old export without appended keys; unknown key ignored.
        val old = importMetadata(
            """{"format":"cf-multi.metadata","version":1,"accounts":[""" +
                """{"id":"x","label":"y","futureField":1}]}""",
        ).single()
        assertEquals("", old.note)
        assertEquals("home", old.openMode)
        assertEquals("", old.customOpenUrl)
        assertEquals("", old.lastUrl)
        val invalid = importMetadata(
            """{"format":"cf-multi.metadata","version":1,"accounts":[""" +
                """{"id":"x","label":"y","note":"  n  ","openMode":"bogus",""" +
                """"customOpenUrl":" https://dash.cloudflare.com/c "}]}""",
        ).single()
        assertEquals("n", invalid.note)
        assertEquals("home", invalid.openMode)
        assertEquals("https://dash.cloudflare.com/c", invalid.customOpenUrl)
        // Note capped at 200 on import.
        val longNote = "x".repeat(250)
        val capped = importMetadata(
            """{"format":"cf-multi.metadata","version":1,"accounts":[""" +
                """{"id":"x","label":"y","note":"$longNote"}]}""",
        ).single()
        assertEquals(200, capped.note.length)
    }

    private fun assertThrowsExport(block: () -> Unit) {
        try {
            block()
            fail("expected ExportImportException")
        } catch (_: ExportImportException) {
        }
    }
}
