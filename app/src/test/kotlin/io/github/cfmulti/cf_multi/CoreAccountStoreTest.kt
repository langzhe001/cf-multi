package io.github.cfmulti.cf_multi

import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.OpenMode
import io.github.cfmulti.cf_multi.core.AccountSort
import io.github.cfmulti.cf_multi.core.AccountStore
import io.github.cfmulti.cf_multi.core.CredentialKind
import io.github.cfmulti.cf_multi.core.InMemoryKvStore
import io.github.cfmulti.cf_multi.core.LoginState
import io.github.cfmulti.cf_multi.core.MiniJson
import io.github.cfmulti.cf_multi.core.PersistentAccountStore
import io.github.cfmulti.cf_multi.core.UiLoginState
import io.github.cfmulti.cf_multi.core.applyCoreLoginState
import io.github.cfmulti.cf_multi.core.planCoreLoginTransition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CoreAccountStoreTest {

    private var tick = 1_700_000_000_000L
    private var idSeq = 0

    private fun newStore(kv: InMemoryKvStore = InMemoryKvStore()): AccountStore =
        AccountStore(
            kv = kv,
            nowMillis = { tick += 1000; tick },
            idGenerator = { "acct-${++idSeq}" },
        )

    @Test
    fun addTrimsLowercasesAndDefaults() {
        val store = newStore()
        val a = store.add(
            label = "  Main  ",
            email = "  User@Example.COM ",
            cloudflareAccountId = " cf123 ",
            tags = listOf(" prod ", "", "eu"),
        )
        assertEquals("Main", a.label)
        assertEquals("user@example.com", a.email)
        assertEquals("cf123", a.cloudflareAccountId)
        assertEquals(listOf("prod", "eu"), a.tags)
        assertEquals(LoginState.UNKNOWN, a.loginState)
        assertEquals(CredentialKind.NONE, a.credentialKind)
        assertEquals(0, a.sortOrder)
    }

    @Test
    fun addRejectsBlankLabelAndDuplicateEmailPlusCfId() {
        val store = newStore()
        assertThrows<IllegalArgumentException> { store.add(label = "  ") }
        store.add(label = "A", email = "a@x.com", cloudflareAccountId = "cf1")
        assertThrows<IllegalArgumentException> {
            store.add(label = "B", email = "A@x.com", cloudflareAccountId = "cf1")
        }
        // Same email, different Cloudflare account: allowed.
        store.add(label = "B", email = "a@x.com", cloudflareAccountId = "cf2")
        assertEquals(2, store.accounts.size)
    }

    @Test
    fun searchIsCaseInsensitiveOverLabelEmailIdTags() {
        val store = newStore()
        store.add(label = "Alpha", email = "alpha@x.com", tags = listOf("Prod"))
        store.add(label = "beta", cloudflareAccountId = "CF-999")
        assertEquals(2, store.search("").size)
        assertEquals(2, store.search("  ").size)
        assertEquals(listOf("Alpha"), store.search("ALP").map { it.label })
        assertEquals(listOf("Alpha"), store.search("prod").map { it.label })
        assertEquals(listOf("beta"), store.search("cf-99").map { it.label })
        assertTrue(store.search("nope").isEmpty())
    }

    @Test
    fun reorderByIndexClampsAndRenumbers() {
        val store = newStore()
        val a = store.add(label = "A")
        store.add(label = "B")
        val c = store.add(label = "C")
        store.reorder(c.id, 0)
        assertEquals(listOf("C", "A", "B"), store.accounts.map { it.label })
        assertEquals(listOf(0, 1, 2), store.accounts.map { it.sortOrder })
        store.reorder(a.id, 99)
        assertEquals(listOf("C", "B", "A"), store.accounts.map { it.label })
        assertThrows<IllegalArgumentException> { store.reorder("missing", 0) }
    }

    @Test
    fun reorderByIdListNeverDropsOrDuplicates() {
        val store = newStore()
        val a = store.add(label = "A")
        val b = store.add(label = "B")
        store.add(label = "C")
        // Forgotten C stays, repeated B appears once, unknown id ignored.
        store.reorder(listOf(b.id, b.id, "ghost", a.id))
        assertEquals(listOf("B", "A", "C"), store.accounts.map { it.label })
    }

    @Test
    fun deleteRenumbersAndReportsMissing() {
        val store = newStore()
        val a = store.add(label = "A")
        store.add(label = "B")
        assertTrue(store.delete(a.id))
        assertFalse(store.delete(a.id))
        assertEquals(listOf("B"), store.accounts.map { it.label })
        assertEquals(0, store.accounts[0].sortOrder)
    }

    @Test
    fun sortedViewsDoNotMutateManualOrder() {
        val store = newStore()
        store.add(label = "charlie")
        store.add(label = "Alpha")
        store.add(label = "bravo")
        assertEquals(
            listOf("Alpha", "bravo", "charlie"),
            store.sorted(AccountSort.LABEL_ASC).map { it.label },
        )
        assertEquals(
            listOf("charlie", "bravo", "Alpha"),
            store.sorted(AccountSort.LABEL_DESC).map { it.label },
        )
        assertEquals(
            listOf("charlie", "Alpha", "bravo"),
            store.accounts.map { it.label },
        )
    }

    // --- State machine ---------------------------------------------------

    @Test
    fun loggedInRequiresPendingAndVerified() {
        val store = newStore()
        val a = store.add(label = "A")
        // unknown -> loggedIn is not even a legal edge.
        assertThrows<IllegalStateException> {
            store.transitionLogin(a.id, LoginState.LOGGED_IN, verified = true)
        }
        store.transitionLogin(a.id, LoginState.LOGIN_PENDING)
        // Pending but unverified: still refused.
        assertThrows<IllegalStateException> {
            store.transitionLogin(a.id, LoginState.LOGGED_IN, verified = false)
        }
        val loggedIn =
            store.transitionLogin(a.id, LoginState.LOGGED_IN, verified = true)
        assertEquals(LoginState.LOGGED_IN, loggedIn.loginState)
        assertTrue(loggedIn.lastVerifiedAtMillis != null)
    }

    @Test
    fun illegalTransitionsThrow() {
        val store = newStore()
        val a = store.add(label = "A")
        assertThrows<IllegalStateException> {
            store.transitionLogin(a.id, LoginState.EXPIRED)
        }
        assertThrows<IllegalStateException> {
            store.transitionLogin(a.id, LoginState.UNKNOWN)
        }
        assertThrows<IllegalArgumentException> {
            store.transitionLogin("missing", LoginState.LOGGED_OUT)
        }
        store.transitionLogin(a.id, LoginState.LOGGED_OUT)
        assertThrows<IllegalStateException> {
            store.transitionLogin(a.id, LoginState.LOGGED_IN, verified = true)
        }
        assertThrows<IllegalStateException> {
            store.transitionLogin(a.id, LoginState.EXPIRED)
        }
    }

    @Test
    fun plannerWalksLegalPathAndNeverFakesLogin() {
        assertEquals(
            listOf(LoginState.LOGIN_PENDING, LoginState.LOGGED_IN),
            planCoreLoginTransition(
                LoginState.UNKNOWN, LoginState.LOGGED_IN, verified = true,
            ),
        )
        // Unverified loggedIn claim plans to ERROR, never to LOGGED_IN.
        val unverified = planCoreLoginTransition(
            LoginState.LOGIN_PENDING, LoginState.LOGGED_IN, verified = false,
        )
        assertEquals(listOf(LoginState.ERROR), unverified)
        // Already there: empty plan.
        assertTrue(
            planCoreLoginTransition(LoginState.EXPIRED, LoginState.EXPIRED)
                .isEmpty(),
        )
        // loggedIn -> unknown walks via error.
        assertEquals(
            listOf(LoginState.ERROR, LoginState.UNKNOWN),
            planCoreLoginTransition(LoginState.LOGGED_IN, LoginState.UNKNOWN),
        )
    }

    @Test
    fun applyCoreLoginStateEndsInErrorOnUnverifiedClaim() {
        val store = newStore()
        val a = store.add(label = "A")
        val result = applyCoreLoginState(
            store, a.id, LoginState.LOGGED_IN, verified = false,
        )
        assertEquals(LoginState.ERROR, result?.loginState)
        assertNull(applyCoreLoginState(store, "missing", LoginState.LOGGED_OUT))
    }

    // --- Persistence -----------------------------------------------------

    @Test
    fun saveLoadRoundTripWithExactKeysAndDowngrade() {
        val kv = InMemoryKvStore()
        val store = newStore(kv)
        val a = store.add(
            label = "主账号",
            email = "a@x.com",
            cloudflareAccountId = "cf1",
            tags = listOf("prod"),
            credentialKind = CredentialKind.COOKIE,
            colorValue = 0xFF4B67B4.toInt(),
        )
        store.transitionLogin(a.id, LoginState.LOGIN_PENDING)
        store.transitionLogin(a.id, LoginState.LOGGED_IN, verified = true)
        store.save()

        val raw = kv.read("accounts.v1")!!
        val payload = MiniJson.parseObject(raw)
        assertEquals(1L, payload["version"])
        @Suppress("UNCHECKED_CAST")
        val entry = (payload["accounts"] as List<Map<String, Any?>>)[0]
        assertEquals(
            listOf(
                "id", "label", "email", "cloudflareAccountId", "tags",
                "credentialKind", "colorValue", "loginState", "sortOrder",
                "createdAt", "updatedAt", "lastVerifiedAt",
                "note", "openMode", "customOpenUrl", "lastUrl", "group",
            ),
            entry.keys.toList(),
        )
        // Dart wrote the unsigned ARGB value, not a negative int.
        assertEquals(4283131828L, entry["colorValue"])
        assertEquals("loggedIn", entry["loginState"])
        assertTrue((entry["createdAt"] as String).endsWith("Z"))

        val reloaded = newStore(kv)
        reloaded.load()
        val restored = reloaded.accounts.single()
        // Persisted loggedIn downgrades to unknown on load.
        assertEquals(LoginState.UNKNOWN, restored.loginState)
        assertEquals("主账号", restored.label)
        assertEquals(0xFF4B67B4.toInt(), restored.colorValue)
        assertEquals(CredentialKind.COOKIE, restored.credentialKind)
        assertEquals(a.createdAtMillis, restored.createdAtMillis)
        assertTrue(restored.lastVerifiedAtMillis != null)
    }

    @Test
    fun loadAbsentIsEmptyAndCorruptThrows() {
        val kv = InMemoryKvStore()
        val store = newStore(kv)
        store.load()
        assertTrue(store.accounts.isEmpty())
        kv.write("accounts.v1", "not json")
        assertThrows<IllegalArgumentException> { store.load() }
        kv.write("accounts.v1", """{"version":1}""")
        assertThrows<IllegalArgumentException> { store.load() }
        kv.write(
            "accounts.v1",
            """{"version":1,"accounts":[{"id":"","label":"x"}]}""",
        )
        assertThrows<IllegalArgumentException> { store.load() }
    }

    @Test
    fun fromJsonDowngradesPendingAndDefaultsUnknownEnums() {
        val account = Account.fromJson(
            mapOf(
                "id" to "a1",
                "label" to "A",
                "loginState" to "loginPending",
                "credentialKind" to "bogus",
                "colorValue" to 1.0, // Double is not an int -> null
                "sortOrder" to "3",
            ),
        )
        assertEquals(LoginState.UNKNOWN, account.loginState)
        assertEquals(CredentialKind.NONE, account.credentialKind)
        assertNull(account.colorValue)
        assertEquals(0, account.sortOrder)
        assertEquals(0L, account.createdAtMillis)
    }

    @Test
    fun replaceAllRejectsDuplicateIdsBeforeMutating() {
        val store = newStore()
        val a = store.add(label = "A")
        assertThrows<IllegalArgumentException> {
            store.replaceAll(listOf(a, a.copy(label = "clone")))
        }
        assertEquals(listOf("A"), store.accounts.map { it.label })
    }

    @Test
    fun updatePreservesCoreOnlyFieldsAndLoginState() {
        val store = newStore()
        val a = store.add(
            label = "A",
            tags = listOf("prod"),
            credentialKind = CredentialKind.API_TOKEN,
        )
        store.transitionLogin(a.id, LoginState.LOGIN_PENDING)
        val edited = a.copy(
            label = "A2",
            email = "New@X.com",
            loginState = LoginState.LOGGED_IN, // stale UI claim: ignored
            tags = emptyList(),
            credentialKind = CredentialKind.NONE,
        )
        val merged = store.update(edited)!!
        assertEquals("A2", merged.label)
        assertEquals("new@x.com", merged.email)
        assertEquals(LoginState.LOGIN_PENDING, merged.loginState)
        assertEquals(listOf("prod"), merged.tags)
        assertEquals(CredentialKind.API_TOKEN, merged.credentialKind)
        assertNull(store.update(edited.copy(id = "missing")))
    }

    // --- Persistent facade ----------------------------------------------

    @Test
    fun persistentStoreRollsBackOnSaveFailure() {
        val failingKv = object : io.github.cfmulti.cf_multi.core.KvStore {
            val inner = InMemoryKvStore()
            var failWrites = false
            override fun read(key: String): String? = inner.read(key)
            override fun write(key: String, value: String) {
                if (failWrites) throw IllegalStateException("disk full")
                inner.write(key, value)
            }
            override fun delete(key: String) = inner.delete(key)
        }
        val store = PersistentAccountStore(failingKv)
        store.load()
        val a = store.add(name = "A", colorValue = 0xFF4B67B4.toInt())
        store.setActive(a.id)
        assertEquals(a.id, store.activeAccountId)

        failingKv.failWrites = true
        assertThrows<IllegalStateException> {
            store.add(name = "B", colorValue = 0)
        }
        // Rolled back: B never appears.
        assertEquals(listOf("A"), store.accounts.map { it.label })
        assertThrows<IllegalStateException> { store.remove(a.id) }
        assertEquals(listOf("A"), store.accounts.map { it.label })
        assertEquals(a.id, store.activeAccountId)
    }

    @Test
    fun persistentLoginStateGuards() {
        val kv = InMemoryKvStore()
        val store = PersistentAccountStore(kv)
        store.load()
        val a = store.add(name = "A", colorValue = 0)
        // Import path: pending, renders as unknown, never loggedIn.
        store.markLoginPending(a.id, CredentialKind.COOKIE)
        assertEquals(LoginState.LOGIN_PENDING, store.byId(a.id)?.loginState)
        assertEquals(UiLoginState.UNKNOWN, store.byId(a.id)?.uiLoginState)
        assertEquals(CredentialKind.COOKIE, store.byId(a.id)?.credentialKind)
        // Native unknown must not wash out the pending state.
        store.setLoginState(a.id, UiLoginState.UNKNOWN)
        assertEquals(LoginState.LOGIN_PENDING, store.byId(a.id)?.loginState)
        // Verified navigation lands loggedIn; unknown still cannot wash it.
        store.setLoginState(a.id, UiLoginState.LOGGED_IN)
        assertEquals(LoginState.LOGGED_IN, store.byId(a.id)?.loginState)
        store.setLoginState(a.id, UiLoginState.UNKNOWN)
        assertEquals(LoginState.LOGGED_IN, store.byId(a.id)?.loginState)
        // Token prefill does not touch login state.
        store.applyTokenPrefill(a.id, email = "T@X.com", cloudflareAccountId = "cf9")
        assertEquals(LoginState.LOGGED_IN, store.byId(a.id)?.loginState)
        assertEquals("t@x.com", store.byId(a.id)?.email)
        assertEquals(CredentialKind.API_TOKEN, store.byId(a.id)?.credentialKind)
        // Reload: loggedIn downgrades, active id survives if still live.
        store.setActive(a.id)
        val reloaded = PersistentAccountStore(kv)
        reloaded.load()
        assertEquals(LoginState.UNKNOWN, reloaded.byId(a.id)?.loginState)
        assertEquals(a.id, reloaded.activeAccountId)
        reloaded.remove(a.id)
        assertNull(reloaded.activeAccountId)
    }

    // --- Items 6+2: note search/sort + open-page fields ------------------

    @Test
    fun searchScoresNoteOverLabelEmailAccountIdTags() {
        val store = newStore()
        // Manual order is the reverse of expected score order.
        store.add(label = "taggy", tags = listOf("hit"))
        store.add(label = "idgy", cloudflareAccountId = "hit-123")
        store.add(label = "mailgy", email = "hit@example.com")
        store.add(label = "hit-label")
        store.add(label = "plain", note = "my HIT note")
        store.add(label = "nomatch")
        assertEquals(
            listOf("plain", "hit-label", "mailgy", "idgy", "taggy"),
            store.search("hit").map { it.label },
        )
        // Same score: manual order breaks the tie.
        val ties = newStore()
        ties.add(label = "first", note = "hit one")
        ties.add(label = "second", note = "hit two")
        assertEquals(
            listOf("first", "second"),
            ties.search("hit").map { it.label },
        )
    }

    @Test
    fun labelSortUsesDisplayNameNoteFirst() {
        val store = newStore()
        store.add(label = "zebra")
        store.add(label = "apple", note = "zulu-note")
        store.add(label = "mango")
        assertEquals(
            listOf("mango", "zebra", "apple"),
            store.sorted(AccountSort.LABEL_ASC).map { it.label },
        )
        assertEquals(
            listOf("apple", "zebra", "mango"),
            store.sorted(AccountSort.LABEL_DESC).map { it.label },
        )
        // Manual order untouched.
        assertEquals(
            listOf("zebra", "apple", "mango"),
            store.accounts.map { it.label },
        )
    }

    @Test
    fun updateMergesNoteAndOpenFieldsAndSetLastUrlIsPassive() {
        val kv = InMemoryKvStore()
        val store = newStore(kv)
        val a = store.add(
            label = "A", note = "old", openMode = OpenMode.LAST,
            lastUrl = "https://dash.cloudflare.com/keep",
        )
        assertEquals("old", a.note)
        assertEquals(OpenMode.LAST, a.openMode)
        // Stale edit (blank lastUrl) must not wipe the resume position.
        val merged = store.update(
            a.copy(
                note = " new note ", openMode = OpenMode.CUSTOM,
                customOpenUrl = "https://dash.cloudflare.com/c", lastUrl = "",
            ),
        )!!
        assertEquals("new note", merged.note)
        assertEquals(OpenMode.CUSTOM, merged.openMode)
        assertEquals("https://dash.cloudflare.com/c", merged.customOpenUrl)
        assertEquals("https://dash.cloudflare.com/keep", merged.lastUrl)
        // updateNoteAndOpen + invalid mode -> home; unknown id -> null.
        val prefs = store.updateNoteAndOpen(a.id, "n2", OpenMode.HOME, "")!!
        assertEquals(OpenMode.HOME, prefs.openMode)
        assertNull(store.updateNoteAndOpen("missing", "n", OpenMode.HOME, ""))
        // setLastUrl does not bump updatedAt and survives save/load.
        val before = store.getById(a.id)!!.updatedAtMillis
        store.setLastUrl(a.id, " https://dash.cloudflare.com/last ")
        assertEquals(before, store.getById(a.id)!!.updatedAtMillis)
        assertNull(store.setLastUrl("missing", "https://dash.cloudflare.com/"))
        store.save()
        val reloaded = newStore(kv)
        reloaded.load()
        val restored = reloaded.accounts.single()
        assertEquals("n2", restored.note)
        assertEquals("https://dash.cloudflare.com/last", restored.lastUrl)
    }

    @Test
    fun persistentSetLastUrlPersistsWithoutNotifying() {
        val kv = InMemoryKvStore()
        val store = PersistentAccountStore(kv)
        store.load()
        val a = store.addCore(label = "A", note = "备注", openMode = OpenMode.LAST)
        var notified = 0
        store.onChanged = { notified++ }
        store.setLastUrl(a.id, "https://dash.cloudflare.com/x")
        assertEquals(0, notified)
        store.updateNoteAndOpen(
            a.id, "备注2", OpenMode.CUSTOM, "https://dash.cloudflare.com/y",
        )
        assertEquals(1, notified)
        val reloaded = PersistentAccountStore(kv)
        reloaded.load()
        val restored = reloaded.byId(a.id)!!
        assertEquals("备注2", restored.note)
        assertEquals(OpenMode.CUSTOM, restored.openMode)
        assertEquals("https://dash.cloudflare.com/y", restored.customOpenUrl)
        assertEquals("https://dash.cloudflare.com/x", restored.lastUrl)
    }

    private inline fun <reified T : Throwable> assertThrows(block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            if (e is T) return
            fail("expected ${T::class.simpleName}, got ${e.javaClass.simpleName}: ${e.message}")
        }
        fail("expected ${T::class.simpleName}, nothing thrown")
    }
}
