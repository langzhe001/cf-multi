package io.github.cfmulti.cf_multi

import io.github.cfmulti.cf_multi.core.FingerprintConfig
import io.github.cfmulti.cf_multi.core.FingerprintPresets
import io.github.cfmulti.cf_multi.core.FingerprintSeed
import io.github.cfmulti.cf_multi.core.FingerprintSeverity
import io.github.cfmulti.cf_multi.core.FingerprintStore
import io.github.cfmulti.cf_multi.core.FingerprintValidator
import io.github.cfmulti.cf_multi.core.InMemoryKvStore
import io.github.cfmulti.cf_multi.web.FingerprintScript
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.random.Random

/**
 * Plan item 7: seed determinism, preset self-consistency, validation
 * rule table, encrypted-KV store round-trip, script content. Pure
 * JVM: FingerprintScript.buildScript/summary touch no Android APIs.
 */
class FingerprintTest {

    private fun pixel8(seed: String = "0123456789abcdef0123456789abcdef") =
        FingerprintPresets.byId("pixel-8")!!.toConfig(seed = seed)

    // ---- default off / zero injection ----

    @Test
    fun defaultConfigIsOffAndInjectsNothing() {
        val config = FingerprintConfig()
        assertFalse(config.enabled)
        assertEquals("", FingerprintScript.buildScript(config))
        assertTrue(FingerprintScript.summary(config).contains("未启用"))
        // Even a fully populated but disabled config injects nothing.
        assertEquals(
            "",
            FingerprintScript.buildScript(pixel8().copy(enabled = false)),
        )
    }

    @Test
    fun absentAccountConfigIsOffWithDerivedSeed() {
        val store = FingerprintStore(InMemoryKvStore())
        store.load()
        val config = store.configFor("acct-1")
        assertFalse(config.enabled)
        assertEquals(FingerprintSeed.derive("acct-1"), config.seed)
        assertEquals("", FingerprintScript.buildScript(config))
    }

    // ---- seed stability ----

    @Test
    fun derivedSeedIsStableAndPerAccount() {
        assertEquals(
            FingerprintSeed.derive("acct-1"),
            FingerprintSeed.derive("acct-1"),
        )
        assertNotEquals(
            FingerprintSeed.derive("acct-1"),
            FingerprintSeed.derive("acct-2"),
        )
        assertTrue(FingerprintSeed.isWellFormed(FingerprintSeed.derive("a")))
        assertTrue(FingerprintSeed.isWellFormed(FingerprintSeed.random()))
    }

    // ---- script determinism ----

    @Test
    fun sameConfigAndSeedGiveByteIdenticalScript() {
        val a = FingerprintScript.buildScript(pixel8())
        val b = FingerprintScript.buildScript(pixel8())
        assertTrue(a.isNotEmpty())
        assertEquals(a, b)
        assertTrue(a.toByteArray(Charsets.UTF_8)
            .contentEquals(b.toByteArray(Charsets.UTF_8)))
        // A different seed changes the noise script.
        assertNotEquals(
            a,
            FingerprintScript.buildScript(
                pixel8(seed = "fedcba9876543210fedcba9876543210"),
            ),
        )
    }

    @Test
    fun scriptCoversAllSurfacesAndStaysLocal() {
        val script = FingerprintScript.buildScript(pixel8())
        for (needle in listOf(
            "navigator", "\"language\"", "\"languages\"", "\"platform\"",
            "\"hardwareConcurrency\"", "\"deviceMemory\"",
            "\"maxTouchPoints\"", "userAgentData", "getHighEntropyValues",
            "Intl.DateTimeFormat", "getTimezoneOffset", "Asia/Shanghai",
            "\"width\"", "devicePixelRatio", "2.625",
            "toDataURL", "getImageData",
            "getParameter", "37445", "37446",
            "Google Inc. (ARM)", "Mali-G715",
            "AudioBuffer", "getChannelData",
            "document.fonts.check",
            "Pixel 8", // userAgentData model parsed from the UA
            "try{", "catch(e){}",
        )) {
            assertTrue("script missing $needle", script.contains(needle))
        }
        // Pure local: no network surface at all.
        for (forbidden in listOf(
            "fetch(", "XMLHttpRequest", "WebSocket", "http://", "https://",
            "sendBeacon", "console.",
        )) {
            assertFalse(
                "script must not contain $forbidden",
                script.contains(forbidden),
            )
        }
    }

    @Test
    fun noiseTogglesRemoveTheirSections() {
        val bare = pixel8().copy(
            noiseCanvas = false, noiseWebgl = false, noiseAudio = false,
        )
        val script = FingerprintScript.buildScript(bare)
        assertFalse(script.contains("toDataURL"))
        assertFalse(script.contains("getParameter"))
        assertFalse(script.contains("getChannelData"))
        // Identity overrides remain.
        assertTrue(script.contains("\"language\""))
        assertTrue(script.contains("getTimezoneOffset"))
    }

    @Test
    fun summaryIsViewableAndHonest() {
        val summary = FingerprintScript.summary(pixel8())
        assertTrue(summary.contains("Pixel 8"))
        assertTrue(summary.contains("Asia/Shanghai"))
        assertTrue(summary.contains("412×915"))
        assertTrue(summary.contains("Accept-Language"))
        assertTrue(summary.contains("TLS"))
    }

    @Test
    fun effectiveUserAgentPrefersPerAccount() {
        assertEquals(
            pixel8().userAgent,
            FingerprintScript.effectiveUserAgent(pixel8(), "global-ua"),
        )
        assertEquals(
            "global-ua",
            FingerprintScript.effectiveUserAgent(
                pixel8().copy(enabled = false), "global-ua",
            ),
        )
        assertEquals(
            "",
            FingerprintScript.effectiveUserAgent(FingerprintConfig(), ""),
        )
    }

    // ---- presets ----

    @Test
    fun presetsAreSelfConsistent() {
        assertTrue(FingerprintPresets.ALL.size >= 5)
        assertEquals(
            FingerprintPresets.ALL.size,
            FingerprintPresets.ALL.map { it.id }.toSet().size,
        )
        for (preset in FingerprintPresets.ALL) {
            val config = preset.toConfig(seed = FingerprintSeed.derive("x"))
            val issues = FingerprintValidator.validate(config)
            assertTrue(
                "preset ${preset.id} has issues: $issues",
                issues.isEmpty(),
            )
            assertTrue(preset.userAgent.contains("Mobile"))
            assertTrue(preset.userAgent.contains("Android"))
            assertTrue(preset.platform.startsWith("Linux"))
            assertTrue(preset.maxTouchPoints > 0)
            val physicalWidth = preset.screenWidth * preset.devicePixelRatio
            assertTrue(
                "preset ${preset.id} physical width $physicalWidth",
                physicalWidth in 720.0..1600.0,
            )
            assertTrue(preset.webglVendor.isNotBlank())
            assertTrue(preset.webglRenderer.isNotBlank())
        }
        // Named in the plan.
        for (id in listOf("pixel-8", "galaxy-s23", "pixel-7")) {
            assertTrue(FingerprintPresets.byId(id) != null)
        }
    }

    @Test
    fun randomConfigIsPresetBasedAndValid() {
        val a = FingerprintPresets.randomConfig("a".repeat(32), Random(42))
        val b = FingerprintPresets.randomConfig("a".repeat(32), Random(42))
        assertEquals(a, b) // seeded draw is reproducible in tests
        assertTrue(a.enabled)
        assertEquals("a".repeat(32), a.seed)
        assertTrue(FingerprintPresets.byId(a.presetId) != null)
        assertFalse(FingerprintValidator.hasErrors(a))
    }

    // ---- validation rule table ----

    private fun issuesOf(config: FingerprintConfig) =
        FingerprintValidator.validate(config)

    private fun assertHasError(config: FingerprintConfig, field: String) {
        assertTrue(
            "expected ERROR on $field, got ${issuesOf(config)}",
            issuesOf(config).any {
                it.field == field &&
                    it.severity == FingerprintSeverity.ERROR
            },
        )
    }

    private fun assertHasWarningOnly(config: FingerprintConfig, field: String) {
        val issues = issuesOf(config)
        assertTrue(
            "expected WARNING on $field, got $issues",
            issues.any {
                it.field == field &&
                    it.severity == FingerprintSeverity.WARNING
            },
        )
        assertFalse(
            "warning-only rule must not error: $issues",
            issues.any { it.severity == FingerprintSeverity.ERROR },
        )
    }

    @Test
    fun mobileUaRequiresTouch() {
        assertHasError(pixel8().copy(maxTouchPoints = 0), "maxTouchPoints")
    }

    @Test
    fun platformMustMatchUaOs() {
        assertHasError(pixel8().copy(platform = "Win32"), "platform")
        assertHasError(pixel8().copy(platform = "MacIntel"), "platform")
    }

    @Test
    fun iosUaIsRejected() {
        val ios = pixel8().copy(
            userAgent = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) " +
                "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 " +
                "Mobile/15E148 Safari/604.1",
            platform = "iPhone",
        )
        assertHasError(ios, "userAgent")
    }

    @Test
    fun blankUaAndBadValuesAreErrors() {
        assertHasError(pixel8().copy(userAgent = ""), "userAgent")
        assertHasError(
            pixel8().copy(userAgent = "Mozilla/5.0\r\nInjected: 1"),
            "userAgent",
        )
        assertHasError(pixel8().copy(screenHeight = 0), "screenWidth")
        assertHasError(pixel8().copy(devicePixelRatio = 9.0), "devicePixelRatio")
        assertHasError(pixel8().copy(deviceMemory = 3.0), "deviceMemory")
        assertHasError(pixel8().copy(timezone = "Mars/Olympus"), "timezone")
        assertHasError(pixel8().copy(language = "not a tag!"), "language")
        assertHasError(
            pixel8().copy(languages = listOf("en", "zh-CN")),
            "languages",
        )
    }

    @Test
    fun screenDprRatioWarnsOnly() {
        // 412 CSS px at DPR 1 = 412 physical px: no such phone panel.
        assertHasWarningOnly(
            pixel8().copy(devicePixelRatio = 1.0),
            "devicePixelRatio",
        )
    }

    @Test
    fun languageTimezonePairingWarnsOnly() {
        assertHasWarningOnly(
            pixel8().copy(timezone = "America/New_York"),
            "timezone",
        )
        // A matching pair stays silent.
        assertTrue(issuesOf(pixel8()).isEmpty())
    }

    @Test
    fun disabledConfigValidatesClean() {
        val contradictory = pixel8().copy(
            enabled = false,
            platform = "Win32",
            maxTouchPoints = 0,
            timezone = "Mars/Olympus",
        )
        assertTrue(issuesOf(contradictory).isEmpty())
    }

    @Test
    fun validationMessagesAreChinese() {
        val issues = issuesOf(pixel8().copy(maxTouchPoints = 0))
        assertTrue(issues.isNotEmpty())
        assertTrue(issues.all { issue ->
            issue.message.any { it in '\u4e00'..'\u9fff' }
        })
    }

    // ---- store ----

    @Test
    fun storeRoundTripsThroughFingerprintsKey() {
        val kv = InMemoryKvStore()
        val store = FingerprintStore(kv)
        store.load()
        var dirty: String? = null
        store.onChanged = { dirty = it }
        val saved = store.save("acct-1", pixel8(seed = ""))
        // Blank seed filled with the derived stable seed.
        assertEquals(FingerprintSeed.derive("acct-1"), saved.seed)
        assertEquals("acct-1", dirty)
        assertTrue(kv.read(FingerprintStore.FINGERPRINTS_KEY) != null)
        assertEquals("fingerprints.v1", FingerprintStore.FINGERPRINTS_KEY)

        val reloaded = FingerprintStore(kv)
        reloaded.load()
        assertEquals(saved, reloaded.configFor("acct-1"))
        // Other accounts stay default-off.
        assertFalse(reloaded.configFor("acct-2").enabled)

        reloaded.remove("acct-1")
        assertFalse(reloaded.configFor("acct-1").enabled)
    }

    @Test
    fun storeSerializationIsDeterministic() {
        fun payload(): String {
            val kv = InMemoryKvStore()
            val store = FingerprintStore(kv)
            store.load()
            store.save("b-acct", pixel8())
            store.save("a-acct", pixel8())
            return kv.read(FingerprintStore.FINGERPRINTS_KEY)!!
        }
        assertEquals(payload(), payload())
    }

    @Test
    fun storeRefusesInvalidEnabledConfig() {
        val kv = InMemoryKvStore()
        val store = FingerprintStore(kv)
        store.load()
        try {
            store.save("acct-1", pixel8().copy(maxTouchPoints = 0))
            fail("invalid enabled config was saved")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("Mobile"))
        }
        // Nothing persisted, account still default-off.
        assertEquals(null, kv.read(FingerprintStore.FINGERPRINTS_KEY))
        assertFalse(store.configFor("acct-1").enabled)
        // The same values save fine while disabled (dormant draft).
        store.save(
            "acct-1",
            pixel8().copy(enabled = false, maxTouchPoints = 0),
        )
        assertFalse(store.configFor("acct-1").enabled)
    }

    @Test
    fun fromJsonDegradesUntrustedData() {
        val config = FingerprintConfig.fromJson(
            mapOf(
                "enabled" to "yes", // not a Boolean: stays off
                "userAgent" to "Mozilla/5.0\r\nInjected: 1",
                "screenWidth" to "wide",
                "devicePixelRatio" to Double.NaN,
                "languages" to listOf("zh-CN", 42, ""),
                "seed" to "ZZ-not-hex!!",
            ),
        )
        assertFalse(config.enabled)
        assertFalse(config.userAgent.contains('\n'))
        assertEquals(0, config.screenWidth)
        assertEquals(0.0, config.devicePixelRatio, 0.0)
        assertEquals(listOf("zh-CN"), config.languages)
        assertEquals("", config.seed)
    }

    @Test
    fun jsonRoundTripPreservesConfig() {
        val config = pixel8()
        assertEquals(config, FingerprintConfig.fromJson(config.toJson()))
    }
}
