package io.github.cfmulti.cf_multi

import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.OpenMode
import io.github.cfmulti.cf_multi.core.CfSettings
import io.github.cfmulti.cf_multi.core.InMemoryKvStore
import io.github.cfmulti.cf_multi.core.IsoTime
import io.github.cfmulti.cf_multi.core.MiniJson
import io.github.cfmulti.cf_multi.core.SettingsStore
import io.github.cfmulti.cf_multi.core.UiStateStore
import io.github.cfmulti.cf_multi.core.isAllowedDashboardUrl
import io.github.cfmulti.cf_multi.core.stableColorForId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CoreJsonModelsTest {

    @Test
    fun writerMatchesDartJsonEncodeEscaping() {
        val value = linkedMapOf<String, Any?>(
            "text" to "主账号 \"quoted\" \\ slash/ \n\t\u0001",
            "n" to 42L,
            "neg" to -7L,
            "b" to true,
            "z" to null,
            "list" to listOf(1L, "二", false),
            "nested" to linkedMapOf<String, Any?>("k" to "v"),
        )
        assertEquals(
            """{"text":"主账号 \"quoted\" \\ slash/ \n\t\u0001","n":42,"neg":-7,""" +
                """"b":true,"z":null,"list":[1,"二",false],"nested":{"k":"v"}}""",
            MiniJson.stringify(value),
        )
    }

    @Test
    fun parserRoundTripsAndTypesNumbers() {
        val parsed = MiniJson.parseObject(
            """{"i":310000,"f":1.5,"e":1e3,"s":"aé\ud83d\ude00",""" +
                """"arr":[true,null],"obj":{}}""",
        )
        assertEquals(310000L, parsed["i"])
        assertEquals(1.5, parsed["f"])
        assertEquals(1000.0, parsed["e"])
        assertEquals("aé😀", parsed["s"])
        assertEquals(listOf(true, null), parsed["arr"])
        assertEquals(emptyMap<String, Any?>(), parsed["obj"])
    }

    @Test
    fun parserRejectsMalformedInput() {
        val bad = listOf(
            "",
            "{",
            """{"a":1,}""",
            """{"a":1,"a":2}""", // duplicate key
            """{"a":01}""", // leading zero
            """{"a":1} trailing""",
            "[1,2",
            "\"unterminated",
            "\"bad\\xescape\"",
            "tru",
            "01",
            "-",
            "1.",
            ".5",
            "{'a':1}",
        )
        for (input in bad) {
            try {
                MiniJson.parse(input)
                fail("accepted malformed JSON: $input")
            } catch (expected: IllegalArgumentException) {
                // expected
            }
        }
        // Raw control character inside a string.
        try {
            MiniJson.parse("\"a\u0001b\"")
            fail("accepted control char in string")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun isoTimeFormatsLikeDartAndParsesOffsets() {
        assertEquals("1970-01-01T00:00:00.000Z", IsoTime.formatUtc(0))
        assertEquals(
            "2026-12-31T04:00:00.123Z",
            IsoTime.formatUtc(1798689600123L),
        )
        assertEquals(0L, IsoTime.parseToMillis("1970-01-01T00:00:00.000Z"))
        assertEquals(
            1798689600123L,
            IsoTime.parseToMillis("2026-12-31T04:00:00.123Z"),
        )
        // Dart microsecond precision truncates to millis.
        assertEquals(
            1798689600123L,
            IsoTime.parseToMillis("2026-12-31T04:00:00.123456Z"),
        )
        // Offsets.
        assertEquals(
            IsoTime.parseToMillis("2026-12-31T04:00:00.000Z"),
            IsoTime.parseToMillis("2026-12-31T12:00:00.000+08:00"),
        )
        assertEquals(
            IsoTime.parseToMillis("2026-12-31T04:00:00.000Z"),
            IsoTime.parseToMillis("2026-12-31T12:00:00+0800"),
        )
        // Leap day + pre-epoch.
        assertEquals(
            "2024-02-29T23:59:59.999Z",
            IsoTime.formatUtc(IsoTime.parseToMillis("2024-02-29T23:59:59.999Z")!!),
        )
        assertEquals("1969-12-31T23:59:59.999Z", IsoTime.formatUtc(-1))
        assertNull(IsoTime.parseToMillis("not a date"))
        assertNull(IsoTime.parseToMillis("2026-13-01T00:00:00Z"))
        assertNull(IsoTime.parseToMillis(""))
    }

    @Test
    fun dashboardUrlAllowlist() {
        assertTrue(isAllowedDashboardUrl("https://dash.cloudflare.com/"))
        assertTrue(isAllowedDashboardUrl("https://cloudflare.com"))
        assertTrue(isAllowedDashboardUrl("https://a.b.cloudflare.com/x?y=1"))
        assertFalse(isAllowedDashboardUrl("http://dash.cloudflare.com/"))
        assertFalse(isAllowedDashboardUrl("https://cloudflare.com.evil.com/"))
        assertFalse(isAllowedDashboardUrl("https://evilcloudflare.com/"))
        assertFalse(isAllowedDashboardUrl("https://dash.cloudflare.com@evil.com/"))
        assertFalse(isAllowedDashboardUrl("https://user@dash.cloudflare.com/"))
        assertFalse(isAllowedDashboardUrl("javascript:alert(1)"))
        assertFalse(isAllowedDashboardUrl(""))
    }

    @Test
    fun settingsFromJsonSanitizesUntrustedInput() {
        val defaults = CfSettings.fromJson(emptyMap())
        assertEquals("https://dash.cloudflare.com/", defaults.dashboardUrl)
        assertEquals("", defaults.userAgentOverride)
        assertEquals(0, defaults.themeModeIndex)

        val sanitized = CfSettings.fromJson(
            mapOf(
                "dashboardUrl" to "https://evil.example/",
                "userAgentOverride" to " UA\r\nInjected ",
                "themeModeIndex" to 99L,
            ),
        )
        assertEquals("https://dash.cloudflare.com/", sanitized.dashboardUrl)
        assertEquals("UA  Injected", sanitized.userAgentOverride)
        assertEquals(2, sanitized.themeModeIndex)

        val wrongTypes = CfSettings.fromJson(
            mapOf(
                "dashboardUrl" to 42L,
                "userAgentOverride" to true,
                "themeModeIndex" to "dark",
            ),
        )
        assertEquals(CfSettings(), wrongTypes)
    }

    @Test
    fun settingsStorePersistsExactPayloadAndRollsForwardOnlyOnSuccess() {
        val kv = InMemoryKvStore()
        val store = SettingsStore(kv)
        store.load()
        assertEquals(CfSettings(), store.settings)
        val dark = CfSettings(themeModeIndex = 2, userAgentOverride = "UA/1")
        store.update(dark)
        assertEquals(
            """{"dashboardUrl":"https://dash.cloudflare.com/",""" +
                """"userAgentOverride":"UA/1","themeModeIndex":2,"webViewPoolCap":4,""" +
                """"sensitiveNavConfirmEnabled":true,"sensitiveNavPatterns":null,""" +
                """"sensitivePageLayerInjectionEnabled":false}""",
            kv.read("settings.v1"),
        )
        val reloaded = SettingsStore(kv)
        reloaded.load()
        assertEquals(dark, reloaded.settings)
        // Corrupt payload throws, never silently resets.
        kv.write("settings.v1", "[1,2]")
        try {
            SettingsStore(kv).load()
            fail("accepted malformed settings")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun uiStateStoreDropsDeadActiveIdAndPersistsExactPayload() {
        val kv = InMemoryKvStore()
        kv.write("ui-state.v1", """{"version":1,"activeAccountId":"ghost"}""")
        val store = UiStateStore(kv)
        store.load { id -> id == "live" }
        assertNull(store.activeAccountId)
        store.setActive("live")
        assertEquals(
            """{"version":1,"activeAccountId":"live","sortByUsage":false,"collapsedGroups":[],"loginExpiredAccountIds":[]}""",
            kv.read("ui-state.v1"),
        )
        store.setActive(null)
        assertEquals(
            """{"version":1,"activeAccountId":null,"sortByUsage":false,"collapsedGroups":[],"loginExpiredAccountIds":[]}""",
            kv.read("ui-state.v1"),
        )
    }

    @Test
    fun stableColorIsDeterministicAndInPalette() {
        val palette = setOf(
            0xFF4B67B4.toInt(), 0xFF236185.toInt(), 0xFF726291.toInt(),
            0xFF34766F.toInt(), 0xFF97464F.toInt(), 0xFF90561A.toInt(),
            0xFF336F43.toInt(), 0xFF6A499B.toInt(),
        )
        for (id in listOf("acct-1", "acct-2", "主账号", "")) {
            assertTrue(stableColorForId(id) in palette)
            assertEquals(stableColorForId(id), stableColorForId(id))
        }
    }

    // --- Items 6+2: note / openMode / customOpenUrl / lastUrl -----------

    @Test
    fun accountOldJsonDefaultsAppendedFields() {
        // Pre-item-6/2 payload: no note/openMode/customOpenUrl/lastUrl.
        val a = Account.fromJson(
            MiniJson.parseObject(
                """{"id":"a1","label":"Main","email":null,""" +
                    """"cloudflareAccountId":null,"tags":[],"credentialKind":"none",""" +
                    """"colorValue":null,"loginState":"unknown","sortOrder":0,""" +
                    """"createdAt":"2026-01-01T00:00:00.000Z",""" +
                    """"updatedAt":"2026-01-01T00:00:00.000Z","lastVerifiedAt":null}""",
            ),
        )
        assertNull(a.note)
        assertEquals(OpenMode.HOME, a.openMode)
        assertNull(a.customOpenUrl)
        assertNull(a.lastUrl)
        assertEquals("Main", a.displayName)
        assertEquals("M", a.avatarInitial)
    }

    @Test
    fun accountFromJsonIgnoresUnknownKeysAndValidatesAppended() {
        val a = Account.fromJson(
            mapOf(
                "id" to "a1", "label" to "Main",
                "futureField" to mapOf("x" to 1L), // unknown key: ignored
                "note" to "  主力号  ",
                "openMode" to "bogus",
                "customOpenUrl" to " https://dash.cloudflare.com/x ",
                "lastUrl" to 42L, // wrong type -> default
            ),
        )
        assertEquals("主力号", a.note)
        assertEquals(OpenMode.HOME, a.openMode) // invalid mode falls back
        assertEquals("https://dash.cloudflare.com/x", a.customOpenUrl)
        assertNull(a.lastUrl)
        assertEquals("主力号", a.displayName)
        assertEquals("主", a.avatarInitial)
        assertEquals("主", a.initial)
        for (mode in listOf("home", "last", "custom", " LAST ")) {
            val m = Account.fromJson(
                mapOf("id" to "a", "label" to "L", "openMode" to mode),
            )
            assertEquals(OpenMode.fromWireName(mode), m.openMode)
        }
        // Note capped at 200 chars.
        val long = Account.fromJson(
            mapOf("id" to "a", "label" to "L", "note" to "x".repeat(250)),
        )
        assertEquals(200, long.note!!.length)
        // Blank note -> label wins for display/avatar.
        val blank = Account.fromJson(
            mapOf("id" to "a", "label" to "Label", "note" to "   "),
        )
        assertEquals("Label", blank.displayName)
        assertEquals("L", blank.avatarInitial)
    }

    @Test
    fun accountAppendedFieldsRoundTripWithAppendedKeyOrder() {
        val a = Account(
            id = "a1", label = "Main", createdAtMillis = 1000,
            updatedAtMillis = 2000, note = "备注一", openMode = OpenMode.CUSTOM,
            customOpenUrl = "https://dash.cloudflare.com/abc",
            lastUrl = "https://dash.cloudflare.com/xyz",
        )
        val json = a.toJson()
        assertEquals(
            listOf(
                "id", "label", "email", "cloudflareAccountId", "tags",
                "credentialKind", "colorValue", "loginState", "sortOrder",
                "createdAt", "updatedAt", "lastVerifiedAt",
                "note", "openMode", "customOpenUrl", "lastUrl", "group",
            ),
            json.keys.toList(),
        )
        val restored = Account.fromJson(MiniJson.parseObject(MiniJson.stringify(json)))
        assertEquals(a, restored)
    }

    @Test
    fun settingsWebViewPoolCapDefaultsClampsAndRoundTrips() {
        assertEquals(4, CfSettings().webViewPoolCap)
        assertEquals(4, CfSettings.fromJson(emptyMap()).webViewPoolCap)
        assertEquals(2, CfSettings.fromJson(mapOf("webViewPoolCap" to 1L)).webViewPoolCap)
        assertEquals(8, CfSettings.fromJson(mapOf("webViewPoolCap" to 99L)).webViewPoolCap)
        assertEquals(6, CfSettings.fromJson(mapOf("webViewPoolCap" to 6L)).webViewPoolCap)
        assertEquals(
            4,
            CfSettings.fromJson(mapOf("webViewPoolCap" to "six")).webViewPoolCap,
        )
        val s = CfSettings(webViewPoolCap = 3)
        assertEquals(
            listOf(
                "dashboardUrl", "userAgentOverride", "themeModeIndex",
                "webViewPoolCap", "sensitiveNavConfirmEnabled",
                "sensitiveNavPatterns",
                "sensitivePageLayerInjectionEnabled",
            ),
            s.toJson().keys.toList(),
        )
        assertEquals(s, CfSettings.fromJson(s.toJson()))
        // Direct out-of-range construction clamps on write/effective read.
        assertEquals(8, CfSettings(webViewPoolCap = 100).effectiveWebViewPoolCap)
        assertEquals(2, CfSettings(webViewPoolCap = 0).effectiveWebViewPoolCap)
    }
}
