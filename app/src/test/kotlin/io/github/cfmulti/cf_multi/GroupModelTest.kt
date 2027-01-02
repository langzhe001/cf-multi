package io.github.cfmulti.cf_multi

import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.AccountStore
import io.github.cfmulti.cf_multi.core.InMemoryKvStore
import io.github.cfmulti.cf_multi.core.KvStore
import io.github.cfmulti.cf_multi.core.MiniJson
import io.github.cfmulti.cf_multi.core.UiState
import io.github.cfmulti.cf_multi.core.UiStateStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Account group (分组) model + UiState sort/collapsed persistence:
 * normalization (control/format stripping, whitespace collapse,
 * cap), appended-JSON compat, copyUi, search scoring, and the
 * UiStateStore preserve/rollback contract.
 */
class GroupModelTest {

    private fun account(group: String? = null): Account = Account(
        id = "a1", label = "Main",
        createdAtMillis = 1_700_000_000_000L,
        updatedAtMillis = 1_700_000_000_000L,
        group = group,
    )

    @Test
    fun normalizeGroupTrimsCollapsesAndStrips() {
        assertEquals("主力 号", Account.normalizeGroup("  主力   号  "))
        // Tab/newline/NBSP are whitespace: collapse to one space.
        assertEquals("a b c", Account.normalizeGroup("a\tb\nc"))
        assertEquals("a b", Account.normalizeGroup("a\u00A0b"))
        // ISO controls stripped outright (no space left behind).
        assertEquals("ab", Account.normalizeGroup("a\u0007b"))
        assertEquals("ab", Account.normalizeGroup("a\u0085b"))
        assertEquals("ab", Account.normalizeGroup("\u0000a\u001Fb"))
        // Format chars (Cf): bidi override/isolate, ZWJ, ZWNJ, ZWSP,
        // BOM, soft hyphen — all stripped, ZWJ included.
        assertEquals("ab", Account.normalizeGroup("a\u202Eb"))
        assertEquals("ab", Account.normalizeGroup("a\u2066b\u2069"))
        assertEquals("ab", Account.normalizeGroup("a\u200Db"))
        assertEquals("ab", Account.normalizeGroup("a\u200Cb"))
        assertEquals("ab", Account.normalizeGroup("a\u200Bb"))
        assertEquals("ab", Account.normalizeGroup("\uFEFFab"))
        assertEquals("ab", Account.normalizeGroup("a\u00ADb"))
        // Blank / all-stripped -> empty (callers store null).
        assertEquals("", Account.normalizeGroup("   "))
        assertEquals("", Account.normalizeGroup("\u202E\u200D"))
        assertEquals("", Account.normalizeGroup(""))
    }

    @Test
    fun normalizeGroupCapsAt40SurrogateSafe() {
        assertEquals(40, Account.MAX_GROUP_LENGTH)
        assertEquals("x".repeat(40), Account.normalizeGroup("x".repeat(50)))
        // 38 chars + emoji (2 units) = exactly 40: kept whole.
        val fits = "x".repeat(38) + "\uD83D\uDE00"
        assertEquals(fits, Account.normalizeGroup(fits + "tail"))
        // 39 chars + emoji would split the pair at 40: emoji dropped.
        assertEquals(
            "x".repeat(39),
            Account.normalizeGroup("x".repeat(39) + "\uD83D\uDE00"),
        )
        // Cap landing on the collapsed space trims it.
        assertEquals(
            "x".repeat(39),
            Account.normalizeGroup("x".repeat(39) + " y"),
        )
    }

    @Test
    fun groupJsonRoundTripAndOldPayload() {
        val grouped = account(group = "  主力  号 ")
        val json = grouped.toJson()
        // Appended key, written normalized; "" when ungrouped.
        assertEquals("group", json.keys.last())
        assertEquals("主力 号", json["group"])
        assertEquals("主力 号", Account.fromJson(json).group)
        assertEquals("", account().toJson()["group"])
        assertNull(Account.fromJson(account().toJson()).group)

        // Old payload without the group key -> ungrouped.
        val old = Account.fromJson(
            MiniJson.parseObject(
                """{"id":"a1","label":"Main","email":null,""" +
                    """"cloudflareAccountId":null,"tags":[],"credentialKind":"none",""" +
                    """"colorValue":null,"loginState":"unknown","sortOrder":0,""" +
                    """"createdAt":"2026-01-01T00:00:00.000Z",""" +
                    """"updatedAt":"2026-01-01T00:00:00.000Z","lastVerifiedAt":null,""" +
                    """"note":"","openMode":"home","customOpenUrl":"","lastUrl":""}""",
            ),
        )
        assertNull(old.group)
        // Wrong-typed / blank group -> ungrouped; stored value normalized.
        val base = mapOf("id" to "a1", "label" to "Main")
        assertNull(Account.fromJson(base + ("group" to 42L)).group)
        assertNull(Account.fromJson(base + ("group" to "   ")).group)
        assertEquals(
            "a b",
            Account.fromJson(base + ("group" to " a  b ")).group,
        )
    }

    @Test
    fun copyUiGroupSetClearAndKeep() {
        val grouped = account(group = "主力")
        assertEquals("主力", grouped.copyUi().group) // omitted: kept
        assertEquals("备用", grouped.copyUi(group = " 备用 ").group)
        assertNull(grouped.copyUi(clearGroup = true).group)
        // Non-null blank clears too (must not keep the old value).
        assertNull(grouped.copyUi(group = "  ").group)
        assertNull(account().copyUi().group)
        assertEquals("新组", account().copyUi(group = "新组").group)
    }

    @Test
    fun searchScoresGroupBetweenCfIdAndTags() {
        var seq = 0
        val store = AccountStore(
            kv = InMemoryKvStore(),
            nowMillis = { 1_700_000_000_000L },
            idGenerator = { "acct-${++seq}" },
        )
        // Manual order is the reverse of expected score order.
        store.add(label = "taggy", tags = listOf("hit"))
        store.add(label = "groupy", group = "hit 组")
        store.add(label = "idgy", cloudflareAccountId = "hit-123")
        store.add(label = "mailgy", email = "hit@example.com")
        store.add(label = "hit-label")
        store.add(label = "plain", note = "my HIT note")
        store.add(label = "nomatch", group = "other")
        assertEquals(
            listOf(
                "plain", "hit-label", "mailgy", "idgy", "groupy", "taggy",
            ),
            store.search("hit").map { it.label },
        )
        // Group stored normalized on add; update() edit wins for group.
        val added = store.add(label = "g", group = "  a   b ")
        assertEquals("a b", added.group)
        val edited = store.update(added.copyUi(group = "c"))
        assertEquals("c", edited?.group)
        assertNull(store.update(added.copyUi(clearGroup = true))?.group)
    }

    @Test
    fun uiStateJsonRoundTripAndTolerant() {
        val state = UiState(
            activeAccountId = "a1",
            sortByUsage = true,
            collapsedGroups = setOf("主力", "备用"),
        )
        val json = state.toJson()
        assertEquals(
            listOf("version", "activeAccountId", "sortByUsage", "collapsedGroups"),
            json.keys.toList(),
        )
        assertEquals(true, json["sortByUsage"])
        // Written as a sorted list for a stable payload.
        assertEquals(listOf("主力", "备用"), json["collapsedGroups"])
        assertEquals(state, UiState.fromJson(json))
        assertEquals(
            state,
            UiState.fromJson(MiniJson.parseObject(MiniJson.stringify(json))),
        )

        // Old payload: appended keys missing -> defaults.
        val old = UiState.fromJson(
            MiniJson.parseObject("""{"version":1,"activeAccountId":"a1"}"""),
        )
        assertEquals(UiState(activeAccountId = "a1"), old)
        // Wrong types degrade to defaults, never throw.
        val wrong = UiState.fromJson(
            mapOf(
                "activeAccountId" to 42L,
                "sortByUsage" to "yes",
                "collapsedGroups" to "主力",
            ),
        )
        assertEquals(UiState(), wrong)
        // Collapsed names normalized, blanks/non-strings dropped, deduped.
        val messy = UiState.fromJson(
            mapOf(
                "collapsedGroups" to listOf(
                    " 主力 ", "主力", "", 42L, "a\u202Eb", null,
                ),
            ),
        )
        assertEquals(setOf("主力", "ab"), messy.collapsedGroups)
        // Cap: 200 entries max, first ones win.
        val many = UiState.fromJson(
            mapOf("collapsedGroups" to (1..250).map { "g$it" }),
        )
        assertEquals(200, many.collapsedGroups.size)
        assertTrue("g1" in many.collapsedGroups)
        assertFalse("g250" in many.collapsedGroups)
    }

    @Test
    fun uiStateStorePreservesFieldsAcrossMutations() {
        val kv = InMemoryKvStore()
        kv.write(
            "ui-state.v1",
            """{"version":1,"activeAccountId":"ghost","sortByUsage":true,""" +
                """"collapsedGroups":["主力"]}""",
        )
        val store = UiStateStore(kv)
        // Dead active id dropped; sort/collapsed preserved.
        store.load { id -> id == "live" }
        assertNull(store.activeAccountId)
        assertTrue(store.sortByUsage)
        assertEquals(setOf("主力"), store.collapsedGroups)

        // setActive preserves the appended fields, in memory and on disk.
        store.setActive("live")
        assertTrue(store.sortByUsage)
        assertEquals(setOf("主力"), store.collapsedGroups)
        val reloaded = UiStateStore(kv)
        reloaded.load { true }
        assertEquals("live", reloaded.activeAccountId)
        assertTrue(reloaded.sortByUsage)
        assertEquals(setOf("主力"), reloaded.collapsedGroups)

        // New setters persist and preserve the rest.
        store.setSortByUsage(false)
        store.setCollapsedGroups(setOf(" 备用 ", "主力"))
        assertEquals("live", store.activeAccountId)
        assertFalse(store.sortByUsage)
        assertEquals(setOf("备用", "主力"), store.collapsedGroups)
        val again = UiStateStore(kv)
        again.load { true }
        assertEquals(store.state, again.state)

        // restoreActive (rollback helper) preserves the rest too.
        store.restoreActive(null)
        assertNull(store.activeAccountId)
        assertEquals(setOf("备用", "主力"), store.collapsedGroups)
    }

    @Test
    fun uiStateStoreRollsBackOnPersistFailure() {
        val backing = InMemoryKvStore()
        var failWrites = false
        val kv = object : KvStore {
            override fun read(key: String): String? = backing.read(key)
            override fun write(key: String, value: String) {
                if (failWrites) throw IllegalStateException("disk full")
                backing.write(key, value)
            }
            override fun delete(key: String) = backing.delete(key)
        }
        val store = UiStateStore(kv)
        store.load()
        store.setActive("a1")
        store.setSortByUsage(true)
        store.setCollapsedGroups(setOf("主力"))

        failWrites = true
        for (mutate in listOf<() -> Unit>(
            { store.setActive("a2") },
            { store.setSortByUsage(false) },
            { store.setCollapsedGroups(emptySet()) },
        )) {
            try {
                mutate()
                fail("expected persist failure to propagate")
            } catch (expected: IllegalStateException) {
                // expected
            }
            // In-memory state rolled back after each failure.
            assertEquals("a1", store.activeAccountId)
            assertTrue(store.sortByUsage)
            assertEquals(setOf("主力"), store.collapsedGroups)
        }
    }
}
