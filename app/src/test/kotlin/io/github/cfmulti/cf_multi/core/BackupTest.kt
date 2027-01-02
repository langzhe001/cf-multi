package io.github.cfmulti.cf_multi.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Full-app backup (Phase 3 slice A): format crypto, caps, manifest,
 * merge/overwrite planning, atomic apply + journal recovery.
 * Fast iterations via the internal seam; one test pins the real
 * 600k header.
 */
class BackupTest {

    private val pass = "correct horse battery".toCharArray()
    private val fastIterations = 1_000

    private fun sampleEntries(): Map<String, String> = linkedMapOf(
        BackupEngine.KEY_ACCOUNTS to """{"version":1,"accounts":[
            {"id":"a1","label":"One","email":"one@example.com",
             "cloudflareAccountId":"cf1","sortOrder":0},
            {"id":"a2","label":"Two","email":"two@example.com",
             "cloudflareAccountId":"cf2","sortOrder":1}]}""",
        BackupEngine.KEY_VAULT to """{"v":1,"kem":"none",
            "cipher":"AES-256-GCM","settings":{"autoLockMinutes":5},
            "entries":[{"accountId":"a1","email":"one@example.com",
            "password":"s3cret","totpSecret":"JBSWY3DPEHPK3PXP"}]}""",
        BackupEngine.KEY_TOKENS to """{"v":1,"byAccount":{"a1":
            {"kind":"API_TOKEN","token":"tok-1","savedAtMillis":1}}}""",
        BackupEngine.KEY_SETTINGS to """{"dashboardUrl":
            "https://dash.cloudflare.com/","userAgentOverride":"",
            "themeModeIndex":2,"webViewPoolCap":4}""",
        BackupEngine.KEY_MCP_IN_COUNTER to "41",
        BackupEngine.KEY_MCP_OUT_COUNTER to "7",
    )

    private fun encryptFast(
        entries: Map<String, String> = sampleEntries(),
    ): ByteArray = BackupEngine.encrypt(
        entries, pass.copyOf(), 1_700_000_000_000L, "0.7.22",
        fastIterations)

    private fun decryptFast(bytes: ByteArray): BackupPayload =
        BackupEngine.decrypt(bytes, pass.copyOf(), 1)

    private fun expectCode(code: String, block: () -> Unit) {
        try {
            block()
            fail("expected BackupException $code")
        } catch (e: BackupException) {
            assertEquals(code, e.code)
        }
    }

    @Test
    fun roundtripPreservesEntriesAndManifest() {
        val entries = sampleEntries()
        val payload = decryptFast(encryptFast(entries))
        assertEquals(entries, payload.entries)
        assertEquals(1_700_000_000_000L, payload.createdAtMillis)
        assertEquals("0.7.22", payload.appVersion)
        assertEquals(entries.size, payload.manifest.size)
        val accounts = payload.manifest.first {
            it.name == BackupEngine.KEY_ACCOUNTS
        }
        assertEquals(2, accounts.count)
        assertEquals(64, accounts.sha256.length)
    }

    @Test
    fun defaultIterationsAre600kInHeader() {
        val bytes = BackupEngine.encrypt(
            sampleEntries(), pass.copyOf(), 1L, "0.7.22")
        val offset = BackupEngine.MAGIC.length + 2
        val iterations = ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)
        assertEquals(600_000, iterations)
        assertEquals(600_000, BackupEngine.ITERATIONS)
        // And the public decrypt path accepts it.
        val payload = BackupEngine.decrypt(bytes, pass.copyOf())
        assertEquals(sampleEntries(), payload.entries)
    }

    @Test
    fun wrongPassphraseFailsClean() {
        val bytes = encryptFast()
        expectCode(BackupException.AUTH_FAILED) {
            BackupEngine.decrypt(
                bytes, "wrong horse battery".toCharArray(), 1)
        }
    }

    @Test
    fun tamperedCiphertextFailsClean() {
        val bytes = encryptFast()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 1)
            .toByte()
        expectCode(BackupException.AUTH_FAILED) { decryptFast(bytes) }
    }

    @Test
    fun tamperedHeaderFailsAad() {
        val bytes = encryptFast()
        // Flip a salt byte: header is the AAD, so this must fail
        // even though the ciphertext is untouched.
        val saltOffset = BackupEngine.MAGIC.length + 2 + 4 + 1
        bytes[saltOffset] = (bytes[saltOffset].toInt() xor 1).toByte()
        expectCode(BackupException.AUTH_FAILED) { decryptFast(bytes) }
    }

    @Test
    fun unknownVersionFailsClosed() {
        val bytes = encryptFast()
        val versionOffset = BackupEngine.MAGIC.length
        bytes[versionOffset + 1] = 99
        expectCode(BackupException.UNKNOWN_VERSION) {
            decryptFast(bytes)
        }
    }

    @Test
    fun weakPassphraseRejectedBothWays() {
        expectCode(BackupException.WEAK_PASSPHRASE) {
            BackupEngine.encrypt(sampleEntries(), "short".toCharArray(),
                1L, null, fastIterations)
        }
        expectCode(BackupException.WEAK_PASSPHRASE) {
            BackupEngine.encrypt(sampleEntries(),
                "aaaaaaaaaaaa".toCharArray(), 1L, null, fastIterations)
        }
        val bytes = encryptFast()
        expectCode(BackupException.WEAK_PASSPHRASE) {
            BackupEngine.decrypt(bytes, "short".toCharArray(), 1)
        }
    }

    @Test
    fun oversizeFileRejectedBeforeKdf() {
        val bytes = ByteArray(BackupEngine.MAX_FILE_BYTES + 1)
        expectCode(BackupException.TOO_LARGE) { decryptFast(bytes) }
    }

    @Test
    fun unknownEntryRejected() {
        expectCode(BackupException.UNKNOWN_ENTRY) {
            BackupEngine.validateEntries(mapOf("future.v9" to "{}"))
        }
    }

    @Test
    fun manifestMismatchRejected() {
        // Hand-seal a payload whose manifest lies about the size.
        val entries = sampleEntries()
        val plaintext = MiniJson.stringify(linkedMapOf<String, Any?>(
            "format" to BackupEngine.FORMAT,
            "version" to 1L,
            "createdAtMillis" to 1L,
            "appVersion" to null,
            "manifest" to entries.keys.map { name ->
                linkedMapOf<String, Any?>(
                    "name" to name, "size" to 1L,
                    "sha256" to "0".repeat(64), "count" to null)
            },
            "entries" to LinkedHashMap<String, Any?>(entries),
        ))
        val bytes = BackupEngine.seal(
            plaintext.toByteArray(Charsets.UTF_8), pass.copyOf(),
            fastIterations)
        expectCode(BackupException.MANIFEST_MISMATCH) {
            decryptFast(bytes)
        }
    }

    @Test
    fun inventoryCoversEveryKeyWithCounts() {
        val rows = BackupEngine.inventoryOf(sampleEntries())
        assertEquals(BackupEngine.INVENTORY.size, rows.size)
        assertEquals(14, rows.size)
        val byKey = rows.associateBy { it.spec.key }
        assertEquals(2, byKey.getValue(BackupEngine.KEY_ACCOUNTS).count)
        assertEquals(1, byKey.getValue(BackupEngine.KEY_VAULT).count)
        assertTrue(byKey.getValue(BackupEngine.KEY_VAULT).spec.secret)
        assertTrue(byKey.getValue(BackupEngine.KEY_TOKENS).spec.secret)
        assertTrue(!byKey.getValue(BackupEngine.KEY_RECENTS).present)
    }

    private fun payloadOf(entries: Map<String, String>): BackupPayload =
        decryptFast(encryptFast(entries))

    private fun currentOf(
        entries: Map<String, String>,
    ): Map<String, String?> =
        BackupEngine.INVENTORY.associate { it.key to entries[it.key] }

    @Test
    fun mergeExistingWinsAndUnions() {
        val current = sampleEntries()
        val incoming = linkedMapOf(
            BackupEngine.KEY_ACCOUNTS to """{"version":1,"accounts":[
                {"id":"a1","label":"Renamed","email":"one@example.com",
                 "cloudflareAccountId":"cf1","sortOrder":0},
                {"id":"a3","label":"Three","email":"three@example.com",
                 "cloudflareAccountId":"cf3","sortOrder":1},
                {"id":"aX","label":"Dupe","email":"two@example.com",
                 "cloudflareAccountId":"cf2","sortOrder":2}]}""",
            BackupEngine.KEY_VAULT to """{"v":1,"kem":"none",
                "settings":{"autoLockMinutes":15},"entries":[
                {"accountId":"a1","password":"other"},
                {"accountId":"a3","password":"pw3"},
                {"accountId":"aX","password":"pwX"}]}""",
            BackupEngine.KEY_SETTINGS to """{"dashboardUrl":
                "https://dash.cloudflare.com/","themeModeIndex":1}""",
            BackupEngine.KEY_MCP_IN_COUNTER to "10",
            BackupEngine.KEY_MCP_OUT_COUNTER to "99",
        )
        val payload = payloadOf(incoming)
        val preview = BackupEngine.preview(currentOf(current), payload)
        assertEquals(1, preview.accountEmailConflicts)
        val accountsSection = preview.sections.first {
            it.spec.key == BackupEngine.KEY_ACCOUNTS
        }
        assertEquals(1, accountsSection.newCount)
        assertEquals(2, accountsSection.conflictCount)

        val staged = BackupEngine.plan(
            currentOf(current), payload, BackupMode.MERGE)
        val accounts = MiniJson.parseObject(
            staged.getValue(BackupEngine.KEY_ACCOUNTS)!!)
        @Suppress("UNCHECKED_CAST")
        val list = accounts["accounts"] as List<Map<String, Any?>>
        assertEquals(listOf("a1", "a2", "a3"), list.map { it["id"] })
        // Existing label wins; sortOrder renumbered in order.
        assertEquals("One", list[0]["label"])
        assertEquals(listOf(0L, 1L, 2L), list.map { it["sortOrder"] })
        val vault = MiniJson.parseObject(
            staged.getValue(BackupEngine.KEY_VAULT)!!)
        @Suppress("UNCHECKED_CAST")
        val vaultEntries = vault["entries"] as List<Map<String, Any?>>
        // a1 existing wins, a3 added, aX skipped with its account.
        assertEquals(listOf("a1", "a3"),
            vaultEntries.map { it["accountId"] })
        assertEquals("s3cret", vaultEntries[0]["password"])
        // Singleton settings: existing wins whole.
        assertEquals(current[BackupEngine.KEY_SETTINGS],
            staged[BackupEngine.KEY_SETTINGS])
        // Counters never roll back, either direction.
        assertEquals("41", staged[BackupEngine.KEY_MCP_IN_COUNTER])
        assertEquals("99", staged[BackupEngine.KEY_MCP_OUT_COUNTER])
    }

    @Test
    fun overwriteReplacesAndDeletesAbsent() {
        val current = sampleEntries()
        val incoming = mapOf(
            BackupEngine.KEY_ACCOUNTS to
                """{"version":1,"accounts":[]}""",
            BackupEngine.KEY_MCP_IN_COUNTER to "1",
        )
        val staged = BackupEngine.plan(
            currentOf(current), payloadOf(incoming),
            BackupMode.OVERWRITE)
        assertEquals(incoming[BackupEngine.KEY_ACCOUNTS],
            staged[BackupEngine.KEY_ACCOUNTS])
        assertNull(staged[BackupEngine.KEY_VAULT])
        assertNull(staged[BackupEngine.KEY_SETTINGS])
        // Counter exception: max, even in overwrite.
        assertEquals("41", staged[BackupEngine.KEY_MCP_IN_COUNTER])
        assertEquals("7", staged[BackupEngine.KEY_MCP_OUT_COUNTER])
    }

    private class FakeKv(
        initial: Map<String, String> = emptyMap(),
        var failOnWriteKey: String? = null,
    ) : BackupRawKv {
        val data = HashMap(initial)
        override fun read(key: String): String? = data[key]
        override fun write(key: String, value: String) {
            if (key == failOnWriteKey) {
                failOnWriteKey = null
                throw IllegalStateException("injected write failure")
            }
            data[key] = value
        }
        override fun delete(key: String) {
            data.remove(key)
        }
    }

    @Test
    fun applyWritesStagedAndDropsJournal() {
        val kv = FakeKv(sampleEntries())
        val staged = BackupEngine.plan(
            currentOf(sampleEntries()),
            payloadOf(mapOf(BackupEngine.KEY_ACCOUNTS to
                """{"version":1,"accounts":[]}""")),
            BackupMode.OVERWRITE)
        BackupEngine.apply(kv, staged)
        assertEquals("""{"version":1,"accounts":[]}""",
            kv.data[BackupEngine.KEY_ACCOUNTS])
        assertNull(kv.data[BackupEngine.KEY_VAULT])
        assertNull(kv.data[BackupEngine.JOURNAL_KEY])
        // Counters kept at max.
        assertEquals("41", kv.data[BackupEngine.KEY_MCP_IN_COUNTER])
    }

    @Test
    fun applyFailureRollsBackAtomically() {
        val original = sampleEntries()
        val kv = FakeKv(original,
            failOnWriteKey = BackupEngine.KEY_SETTINGS)
        val staged = currentOf(original).toMutableMap()
        staged[BackupEngine.KEY_ACCOUNTS] =
            """{"version":1,"accounts":[]}"""
        staged[BackupEngine.KEY_SETTINGS] =
            """{"themeModeIndex":1}"""
        staged[BackupEngine.KEY_VAULT] = null
        expectCode(BackupException.APPLY_FAILED) {
            BackupEngine.apply(kv, staged)
        }
        assertEquals(original, kv.data)
        assertNull(kv.data[BackupEngine.JOURNAL_KEY])
    }

    @Test
    fun journalRecoveryRestoresSnapshot() {
        val original = sampleEntries()
        val kv = FakeKv(original)
        // Simulate process death mid-apply: journal present, some
        // keys already swapped.
        val journal = MiniJson.stringify(linkedMapOf<String, Any?>(
            "v" to 1L,
            "snapshot" to LinkedHashMap<String, Any?>(original),
            "staged" to linkedMapOf<String, Any?>(
                BackupEngine.KEY_ACCOUNTS to
                    """{"version":1,"accounts":[]}"""),
        ))
        kv.data[BackupEngine.JOURNAL_KEY] = journal
        kv.data[BackupEngine.KEY_ACCOUNTS] =
            """{"version":1,"accounts":[]}"""
        kv.data.remove(BackupEngine.KEY_VAULT)
        assertTrue(BackupEngine.recoverIfNeeded(kv))
        assertEquals(original, kv.data)
        assertNull(kv.data[BackupEngine.JOURNAL_KEY])
        // Second call: nothing to recover.
        assertTrue(!BackupEngine.recoverIfNeeded(kv))
    }

    @Test
    fun corruptJournalFailsClosed() {
        val kv = FakeKv(mapOf(BackupEngine.JOURNAL_KEY to "not json"))
        expectCode(BackupException.JOURNAL_CORRUPT) {
            BackupEngine.recoverIfNeeded(kv)
        }
    }

    @Test
    fun charArrayDeriveMatchesStringDerive() {
        val salt = ByteArray(16) { it.toByte() }
        val fromString = PassphraseEnvelope.deriveKey(
            "pässwörd-12345", salt, 100)
        val fromChars = PassphraseEnvelope.deriveKey(
            String("pässwörd-12345".toCharArray()), salt, 100)
        assertTrue(fromString.contentEquals(fromChars))
    }
}
