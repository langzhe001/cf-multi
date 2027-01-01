package io.github.cfmulti.cf_multi.core

import android.content.Context
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.random.Random

/**
 * Per-account WebView fingerprint configuration (plan item 7).
 *
 * Storage: encrypted KV key `fingerprints.v1`, physically separate from
 * `accounts.v1` (account JSON is the Flutter-compatible format and must
 * not grow fingerprint fields). Payload shape:
 * `{"version":1,"accounts":{"<accountId>":{...config...},...}}` with
 * account ids sorted, so the same logical state serializes to the same
 * bytes.
 *
 * Default is OFF: an account with no stored config (or `enabled=false`)
 * gets zero script injection and no native UA override, i.e. exactly
 * the pre-item-7 behavior.
 *
 * Stability: [seed] is fixed per account. It is derived deterministically
 * from the account id ([FingerprintSeed.derive]) when first saved and
 * then stored, so the same account keeps the same noise across restarts
 * and reinstalls; it only changes when the user explicitly taps
 * 「随机生成一套」 in the UI, after which the new seed is saved and fixed
 * again. Noise must never drift per launch — drift is itself a signal.
 *
 * Field sentinels (only meaningful while [enabled]):
 * - [screenWidth]/[screenHeight] both 0 = do not override screen size;
 * - [devicePixelRatio] 0.0 = do not override DPR;
 * - [hardwareConcurrency] 0 = do not override;
 * - [deviceMemory] 0.0 = do not override (otherwise a Chrome bucket:
 *   0.25 / 0.5 / 1 / 2 / 4 / 8);
 * - [maxTouchPoints] -1 = do not override (0 is a real reported value);
 * - blank [webglVendor]/[webglRenderer] = report the real strings.
 *
 * Honest limits (also shown in the UI): this only changes what page JS
 * can read plus the native User-Agent header. TLS/JA3, exit IP and the
 * real WebView kernel version cannot be changed; the Accept-Language
 * request header is not rewritten in this phase, so it can disagree
 * with the JS-side language. No anti-risk-control effect is promised.
 */
data class FingerprintConfig(
    val enabled: Boolean = false,
    /** Preset this config came from, "" = fully custom. Informational. */
    val presetId: String = "",
    /** Stable per-account noise seed, lowercase hex. "" = derive on save. */
    val seed: String = "",
    /** Native `WebSettings.userAgentString` override for this account. */
    val userAgent: String = "",
    val language: String = "zh-CN",
    val languages: List<String> = listOf("zh-CN", "zh", "en"),
    /** IANA zone id, e.g. Asia/Shanghai. Blank = do not override. */
    val timezone: String = "Asia/Shanghai",
    /** Reported `screen.width` in CSS px; 0 = do not override. */
    val screenWidth: Int = 0,
    /** Reported `screen.height` in CSS px; 0 = do not override. */
    val screenHeight: Int = 0,
    /** Reported `window.devicePixelRatio`; 0.0 = do not override. */
    val devicePixelRatio: Double = 0.0,
    /** Reported `navigator.platform`, e.g. "Linux armv8l". */
    val platform: String = "Linux armv8l",
    /** Reported `navigator.hardwareConcurrency`; 0 = do not override. */
    val hardwareConcurrency: Int = 0,
    /** Reported `navigator.deviceMemory` (GB bucket); 0.0 = keep real. */
    val deviceMemory: Double = 0.0,
    /** Reported `navigator.maxTouchPoints`; -1 = do not override. */
    val maxTouchPoints: Int = -1,
    /** Seeded micro-noise on canvas readback. */
    val noiseCanvas: Boolean = true,
    /** WebGL vendor/renderer reporting + readback noise. */
    val noiseWebgl: Boolean = true,
    /** Seeded micro-noise on AudioContext sample readback. */
    val noiseAudio: Boolean = true,
    /** Reported UNMASKED_VENDOR_WEBGL; blank = keep real. */
    val webglVendor: String = "",
    /** Reported UNMASKED_RENDERER_WEBGL; blank = keep real. */
    val webglRenderer: String = "",
) {
    fun toJson(): Map<String, Any?> = linkedMapOf(
        "enabled" to enabled,
        "presetId" to presetId,
        "seed" to seed,
        "userAgent" to userAgent,
        "language" to language,
        "languages" to languages,
        "timezone" to timezone,
        "screenWidth" to screenWidth.toLong(),
        "screenHeight" to screenHeight.toLong(),
        "devicePixelRatio" to devicePixelRatio,
        "platform" to platform,
        "hardwareConcurrency" to hardwareConcurrency.toLong(),
        "deviceMemory" to deviceMemory,
        "maxTouchPoints" to maxTouchPoints.toLong(),
        "noiseCanvas" to noiseCanvas,
        "noiseWebgl" to noiseWebgl,
        "noiseAudio" to noiseAudio,
        "webglVendor" to webglVendor,
        "webglRenderer" to webglRenderer,
    )

    companion object {
        /**
         * Stored data is untrusted input (same stance as
         * [CfSettings.fromJson]): wrong types degrade to defaults,
         * CR/LF are stripped from the UA so a pasted value can never
         * smuggle extra headers, numbers are clamped to sane ranges,
         * and `enabled` is only true for a real JSON `true`.
         */
        fun fromJson(json: Map<String, Any?>): FingerprintConfig {
            fun str(key: String, fallback: String, maxLen: Int): String {
                val raw = json[key] as? String ?: return fallback
                return raw.take(maxLen)
            }
            fun bool(key: String, fallback: Boolean): Boolean =
                json[key] as? Boolean ?: fallback
            fun int(key: String, fallback: Int, range: IntRange): Int =
                (json[key] as? Number)?.toInt()?.coerceIn(range) ?: fallback
            fun dbl(key: String, fallback: Double, range: ClosedFloatingPointRange<Double>): Double {
                val raw = (json[key] as? Number)?.toDouble() ?: return fallback
                return if (raw.isFinite()) raw.coerceIn(range) else fallback
            }
            val defaults = FingerprintConfig()
            val languages = (json["languages"] as? List<*>)
                ?.filterIsInstance<String>()
                ?.map { it.trim().take(35) }
                ?.filter { it.isNotEmpty() }
                ?.take(8)
                ?.takeIf { it.isNotEmpty() }
                ?: defaults.languages
            return FingerprintConfig(
                enabled = bool("enabled", false),
                presetId = str("presetId", "", 64).trim(),
                // Malformed seed degrades to blank; the store then
                // re-derives the stable per-account seed on save.
                seed = str("seed", "", 64).trim().lowercase()
                    .takeIf { FingerprintSeed.isWellFormed(it) } ?: "",
                userAgent = str("userAgent", "", 512)
                    .replace(Regex("[\\r\\n]"), " ").trim(),
                language = str("language", defaults.language, 35).trim()
                    .ifEmpty { defaults.language },
                languages = languages,
                timezone = str("timezone", defaults.timezone, 64).trim(),
                screenWidth = int("screenWidth", 0, 0..8192),
                screenHeight = int("screenHeight", 0, 0..8192),
                devicePixelRatio = dbl("devicePixelRatio", 0.0, 0.0..8.0),
                platform = str("platform", defaults.platform, 64).trim()
                    .ifEmpty { defaults.platform },
                hardwareConcurrency = int("hardwareConcurrency", 0, 0..64),
                deviceMemory = dbl("deviceMemory", 0.0, 0.0..64.0),
                maxTouchPoints = int("maxTouchPoints", -1, -1..64),
                noiseCanvas = bool("noiseCanvas", true),
                noiseWebgl = bool("noiseWebgl", true),
                noiseAudio = bool("noiseAudio", true),
                webglVendor = str("webglVendor", "", 128).trim(),
                webglRenderer = str("webglRenderer", "", 256).trim(),
            )
        }
    }
}

/** Deterministic, locale-independent number text for JS/JSON-adjacent use. */
internal fun formatFingerprintNumber(value: Double): String {
    if (!value.isFinite()) return "0"
    val rounded = (value * 10000.0).roundToLong() / 10000.0
    return if (rounded == rounded.toLong().toDouble()) {
        rounded.toLong().toString()
    } else {
        // Double.toString is locale-independent and shortest-round-trip.
        rounded.toString()
    }
}

/** Stable per-account seed derivation + explicit re-roll. */
object FingerprintSeed {

    /**
     * Same account id -> same seed, across restarts and reinstalls
     * (account ids are stable in accounts.v1). 128 bits of SHA-256.
     */
    fun derive(accountId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("cf-multi/fingerprint/v1:$accountId".toByteArray(Charsets.UTF_8))
        return digest.take(16).joinToString("") { "%02x".format(it) }
    }

    /** Fresh random seed; only for the explicit 「随机生成一套」 action. */
    fun random(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun isWellFormed(seed: String): Boolean =
        seed.length in 16..64 && seed.all { it in '0'..'9' || it in 'a'..'f' }
}

/**
 * One real-device preset. Every field is self-consistent with the
 * others (UA model/Android version, platform, CSS screen size x DPR =
 * physical panel width, core count, deviceMemory bucket, touch), which
 * [FingerprintValidator] verifies in tests. Android devices only: an
 * iPhone/Safari UA inside an Android WebView contradicts the kernel.
 *
 * Screen values are the CSS-pixel sizes Chrome reports for the device
 * (physical panel / DPR, rounded), not raw panel pixels.
 */
data class FingerprintPreset(
    val id: String,
    val label: String,
    val userAgent: String,
    val platform: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val devicePixelRatio: Double,
    val hardwareConcurrency: Int,
    val deviceMemory: Double,
    val maxTouchPoints: Int,
    val webglVendor: String,
    val webglRenderer: String,
) {
    /** Materialize as an enabled config; language/timezone stay the
     *  caller's choice (defaults zh-CN / Asia/Shanghai). */
    fun toConfig(
        seed: String,
        language: String = "zh-CN",
        languages: List<String> = listOf("zh-CN", "zh", "en"),
        timezone: String = "Asia/Shanghai",
    ): FingerprintConfig = FingerprintConfig(
        enabled = true,
        presetId = id,
        seed = seed,
        userAgent = userAgent,
        language = language,
        languages = languages,
        timezone = timezone,
        screenWidth = screenWidth,
        screenHeight = screenHeight,
        devicePixelRatio = devicePixelRatio,
        platform = platform,
        hardwareConcurrency = hardwareConcurrency,
        deviceMemory = deviceMemory,
        maxTouchPoints = maxTouchPoints,
        noiseCanvas = true,
        noiseWebgl = true,
        noiseAudio = true,
        webglVendor = webglVendor,
        webglRenderer = webglRenderer,
    )
}

object FingerprintPresets {

    // One Chrome version across presets: the real WebView kernel version
    // cannot be changed anyway (honest-limits copy says so), and a single
    // version keeps presets mutually consistent. Editable per account.
    private const val CHROME = "Chrome/126.0.6478.122"
    private fun ua(android: String, model: String): String =
        "Mozilla/5.0 (Linux; Android $android; $model) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) $CHROME Mobile Safari/537.36"

    val ALL: List<FingerprintPreset> = listOf(
        FingerprintPreset(
            id = "pixel-8",
            label = "Pixel 8",
            userAgent = ua("14", "Pixel 8"),
            platform = "Linux armv8l",
            screenWidth = 412, screenHeight = 915, devicePixelRatio = 2.625,
            hardwareConcurrency = 9, deviceMemory = 8.0, maxTouchPoints = 5,
            webglVendor = "Google Inc. (ARM)",
            webglRenderer = "ANGLE (ARM, Mali-G715, OpenGL ES 3.2)",
        ),
        FingerprintPreset(
            id = "pixel-7",
            label = "Pixel 7",
            userAgent = ua("14", "Pixel 7"),
            platform = "Linux armv8l",
            screenWidth = 412, screenHeight = 915, devicePixelRatio = 2.625,
            hardwareConcurrency = 8, deviceMemory = 8.0, maxTouchPoints = 5,
            webglVendor = "Google Inc. (ARM)",
            webglRenderer = "ANGLE (ARM, Mali-G710, OpenGL ES 3.2)",
        ),
        FingerprintPreset(
            id = "pixel-6a",
            label = "Pixel 6a",
            userAgent = ua("14", "Pixel 6a"),
            platform = "Linux armv8l",
            screenWidth = 412, screenHeight = 915, devicePixelRatio = 2.625,
            hardwareConcurrency = 8, deviceMemory = 4.0, maxTouchPoints = 5,
            webglVendor = "Google Inc. (ARM)",
            webglRenderer = "ANGLE (ARM, Mali-G78, OpenGL ES 3.2)",
        ),
        FingerprintPreset(
            id = "galaxy-s23",
            label = "Galaxy S23",
            userAgent = ua("14", "SM-S911B"),
            platform = "Linux armv8l",
            screenWidth = 360, screenHeight = 780, devicePixelRatio = 3.0,
            hardwareConcurrency = 8, deviceMemory = 8.0, maxTouchPoints = 5,
            webglVendor = "Google Inc. (Qualcomm)",
            webglRenderer = "ANGLE (Qualcomm, Adreno (TM) 740, OpenGL ES 3.2)",
        ),
        FingerprintPreset(
            id = "galaxy-a54",
            label = "Galaxy A54",
            userAgent = ua("14", "SM-A546B"),
            platform = "Linux armv8l",
            screenWidth = 384, screenHeight = 832, devicePixelRatio = 2.8125,
            hardwareConcurrency = 8, deviceMemory = 4.0, maxTouchPoints = 5,
            webglVendor = "Google Inc. (ARM)",
            webglRenderer = "ANGLE (ARM, Mali-G68, OpenGL ES 3.2)",
        ),
        FingerprintPreset(
            id = "xiaomi-14",
            label = "Xiaomi 14",
            userAgent = ua("14", "23127PN0CG"),
            platform = "Linux armv8l",
            screenWidth = 400, screenHeight = 890, devicePixelRatio = 3.0,
            hardwareConcurrency = 8, deviceMemory = 8.0, maxTouchPoints = 5,
            webglVendor = "Google Inc. (Qualcomm)",
            webglRenderer = "ANGLE (Qualcomm, Adreno (TM) 750, OpenGL ES 3.2)",
        ),
        FingerprintPreset(
            id = "oneplus-12",
            label = "OnePlus 12",
            userAgent = ua("14", "CPH2581"),
            platform = "Linux armv8l",
            screenWidth = 411, screenHeight = 905, devicePixelRatio = 3.5,
            hardwareConcurrency = 8, deviceMemory = 8.0, maxTouchPoints = 5,
            webglVendor = "Google Inc. (Qualcomm)",
            webglRenderer = "ANGLE (Qualcomm, Adreno (TM) 750, OpenGL ES 3.2)",
        ),
    )

    fun byId(id: String): FingerprintPreset? = ALL.firstOrNull { it.id == id }

    /** Language/timezone pairs that agree with each other (warn-free). */
    private val LOCALES: List<Triple<String, List<String>, String>> = listOf(
        Triple("zh-CN", listOf("zh-CN", "zh", "en"), "Asia/Shanghai"),
        Triple("zh-TW", listOf("zh-TW", "zh", "en"), "Asia/Taipei"),
        Triple("en-US", listOf("en-US", "en"), "America/Los_Angeles"),
        Triple("en-GB", listOf("en-GB", "en"), "Europe/London"),
        Triple("ja-JP", listOf("ja-JP", "ja", "en"), "Asia/Tokyo"),
    )

    /**
     * 「随机生成一套」: draw one preset + one self-consistent locale.
     * The result is only a draft until saved; once saved it is fixed
     * (seed included) and never re-rolled implicitly.
     */
    fun randomConfig(seed: String, random: Random = Random.Default): FingerprintConfig {
        val preset = ALL[random.nextInt(ALL.size)]
        val (language, languages, timezone) = LOCALES[random.nextInt(LOCALES.size)]
        return preset.toConfig(
            seed = seed,
            language = language,
            languages = languages,
            timezone = timezone,
        )
    }
}

enum class FingerprintSeverity { ERROR, WARNING }

/** One consistency finding; [field] is the config field name. */
data class FingerprintIssue(
    val severity: FingerprintSeverity,
    val field: String,
    val message: String,
)

/**
 * Consistency rules (plan item 7). ERROR blocks saving an enabled
 * config; WARNING saves fine but is shown. Language/timezone pairing
 * is warning-only by design. A disabled config validates clean: it
 * injects nothing, so its dormant fields cannot contradict anything
 * (the UI validates a copy with enabled=true to preview findings).
 */
object FingerprintValidator {

    private val LANGUAGE_TAG = Regex("^[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*$")
    private val DEVICE_MEMORY_BUCKETS = listOf(0.25, 0.5, 1.0, 2.0, 4.0, 8.0)

    /** Common language -> plausible zones; mismatch warns, never blocks. */
    private val LANGUAGE_ZONES: Map<String, Set<String>> = mapOf(
        "zh-cn" to setOf("Asia/Shanghai", "Asia/Chongqing", "Asia/Urumqi"),
        "zh-tw" to setOf("Asia/Taipei"),
        "zh-hk" to setOf("Asia/Hong_Kong"),
        "ja" to setOf("Asia/Tokyo"),
        "ko" to setOf("Asia/Seoul"),
        "en-us" to setOf(
            "America/New_York", "America/Chicago", "America/Denver",
            "America/Los_Angeles", "America/Anchorage", "Pacific/Honolulu",
        ),
        "en-gb" to setOf("Europe/London"),
        "de" to setOf("Europe/Berlin"),
        "fr" to setOf("Europe/Paris"),
        "ru" to setOf("Europe/Moscow"),
    )

    fun validate(config: FingerprintConfig): List<FingerprintIssue> {
        if (!config.enabled) return emptyList()
        val issues = mutableListOf<FingerprintIssue>()
        fun error(field: String, message: String) {
            issues += FingerprintIssue(FingerprintSeverity.ERROR, field, message)
        }
        fun warn(field: String, message: String) {
            issues += FingerprintIssue(FingerprintSeverity.WARNING, field, message)
        }

        val ua = config.userAgent
        // ---- User-Agent / platform / touch triangle ----
        if (ua.isBlank()) {
            error("userAgent", "启用指纹时 User-Agent 不能为空：它是唯一真正改到请求头的字段，留空会让其余 JS 覆盖与真实 UA 互相矛盾。")
        }
        if (ua.contains('\r') || ua.contains('\n')) {
            error("userAgent", "User-Agent 不能包含换行符（会污染请求头）。")
        }
        val uaLower = ua.lowercase()
        val isIosUa = "iphone" in uaLower || "ipad" in uaLower || "ipod" in uaLower
        val isAndroidUa = "android" in uaLower
        val isDesktopUa = "windows nt" in uaLower || "macintosh" in uaLower ||
            "x11; linux x86_64" in uaLower || "cros" in uaLower
        val isMobileUa = "mobile" in uaLower
        if (isIosUa) {
            error("userAgent", "iOS 式 UA 与 Android WebView 内核矛盾（引擎不是 Safari），请改用 Android 真机 UA。")
        }
        if (isDesktopUa && !isAndroidUa) {
            warn("userAgent", "桌面式 UA 出现在 Android WebView 里，内核与触摸等真值仍是移动端，容易被识破；非必要建议用 Android 真机 UA。")
        }
        val platform = config.platform
        if (platform.isBlank()) {
            error("platform", "platform 不能为空。")
        } else if (isAndroidUa && !platform.startsWith("Linux")) {
            error("platform", "UA 是 Android，但 platform「$platform」不是 Linux 系，两者矛盾（Android Chrome 的 platform 形如 Linux armv8l）。")
        } else if (isDesktopUa && platform.startsWith("Linux arm")) {
            error("platform", "UA 是桌面系统，但 platform「$platform」是移动 ARM Linux，两者矛盾。")
        }
        when {
            config.maxTouchPoints < -1 || config.maxTouchPoints > 20 ->
                error("maxTouchPoints", "maxTouchPoints 只能是 -1（不覆盖）或 0–20。")
            isMobileUa && config.maxTouchPoints == 0 ->
                error("maxTouchPoints", "UA 含 Mobile（手机），但 maxTouchPoints 为 0（无触摸），两者矛盾。")
            isMobileUa && config.maxTouchPoints < 0 ->
                warn("maxTouchPoints", "UA 含 Mobile 但未覆盖 maxTouchPoints，真实触摸点数会直接暴露。")
            !isMobileUa && isAndroidUa && config.maxTouchPoints == 0 ->
                warn("maxTouchPoints", "Android UA 无 Mobile 通常是平板，应有触摸；maxTouchPoints 为 0 不合常理。")
            config.maxTouchPoints > 10 ->
                warn("maxTouchPoints", "maxTouchPoints 大于 10 很少见于真机。")
        }

        // ---- language / languages / timezone ----
        if (!LANGUAGE_TAG.matches(config.language)) {
            error("language", "language「${config.language}」不是合法的语言标签（形如 zh-CN、en-US）。")
        }
        if (config.languages.isEmpty()) {
            error("languages", "languages 不能为空。")
        } else {
            if (config.languages.first() != config.language) {
                error("languages", "languages 第一项必须与 language 相同（真实 Chrome 恒如此）。")
            }
            config.languages.firstOrNull { !LANGUAGE_TAG.matches(it) }?.let {
                error("languages", "languages 中的「$it」不是合法的语言标签。")
            }
        }
        if (config.timezone.isBlank()) {
            warn("timezone", "未覆盖时区，页面读到的是系统真实时区。")
        } else if (config.timezone !in TimeZone.getAvailableIDs()) {
            error("timezone", "时区「${config.timezone}」不是合法的 IANA 时区名（形如 Asia/Shanghai）。")
        } else {
            val expected = LANGUAGE_ZONES[config.language.lowercase()]
                ?: LANGUAGE_ZONES[config.language.substringBefore('-').lowercase()]
            if (expected != null && config.timezone !in expected) {
                warn(
                    "timezone",
                    "语言 ${config.language} 与时区 ${config.timezone} 搭配不常见" +
                        "（常见为 ${expected.first()} 等），仅提醒，可保存。",
                )
            }
        }

        // ---- screen / DPR ----
        val w = config.screenWidth
        val h = config.screenHeight
        if ((w == 0) != (h == 0)) {
            error("screenWidth", "屏幕宽高要么都填、要么都留 0（不覆盖），不能只填一个。")
        }
        if (w != 0 && (w !in 200..4000 || h !in 200..4000)) {
            error("screenWidth", "屏幕宽高应在 200–4000 CSS px 之间。")
        }
        if (w != 0 && h < w) {
            warn("screenHeight", "屏幕高小于宽（横屏尺寸），手机竖屏报告值通常高大于宽。")
        }
        val dpr = config.devicePixelRatio
        if (dpr != 0.0 && (dpr < 0.75 || dpr > 5.0)) {
            error("devicePixelRatio", "devicePixelRatio 应在 0.75–5 之间（0 表示不覆盖）。")
        }
        if (w != 0 && dpr != 0.0) {
            val physicalWidth = w * dpr
            if (physicalWidth < 720.0 || physicalWidth > 1600.0) {
                warn(
                    "devicePixelRatio",
                    "屏幕宽 ${w} × DPR ${formatFingerprintNumber(dpr)} ≈ " +
                        "${physicalWidth.toInt()} 物理像素，不在常见手机面板宽度" +
                        "（720–1600）内，比例不合真机。",
                )
            }
        }
        if (w != 0 && dpr == 0.0) {
            warn("devicePixelRatio", "覆盖了屏幕尺寸但没覆盖 DPR，真实 DPR 与报告尺寸相乘可能对不上真机面板。")
        }

        // ---- hardware ----
        if (config.hardwareConcurrency !in 0..32) {
            error("hardwareConcurrency", "hardwareConcurrency 只能是 0（不覆盖）或 1–32。")
        }
        if (config.deviceMemory != 0.0 &&
            DEVICE_MEMORY_BUCKETS.none { abs(it - config.deviceMemory) < 0.001 }
        ) {
            error(
                "deviceMemory",
                "deviceMemory 只能是 Chrome 的档位值 0.25 / 0.5 / 1 / 2 / 4 / 8" +
                    "（0 表示不覆盖），其它数值真机不会报告。",
            )
        }

        // ---- WebGL strings ----
        if (config.noiseWebgl &&
            (config.webglVendor.isBlank() != config.webglRenderer.isBlank())
        ) {
            warn("webglRenderer", "WebGL vendor 与 renderer 只填了一个，另一个会暴露真实 GPU 字符串，建议成对填写。")
        }
        if (isAndroidUa && ("apple" in config.webglRenderer.lowercase() ||
                "metal" in config.webglRenderer.lowercase())
        ) {
            warn("webglRenderer", "renderer 含 Apple/Metal 字样，与 Android UA 矛盾。")
        }

        // ---- seed ----
        if (config.seed.isNotEmpty() && !FingerprintSeed.isWellFormed(config.seed)) {
            warn("seed", "种子不是 16–64 位十六进制，保存时可能被重新派生，噪声会随之变化。")
        }
        return issues
    }

    fun hasErrors(config: FingerprintConfig): Boolean =
        validate(config).any { it.severity == FingerprintSeverity.ERROR }

    fun errors(config: FingerprintConfig): List<FingerprintIssue> =
        validate(config).filter { it.severity == FingerprintSeverity.ERROR }
}

/**
 * Encrypted-KV store for all accounts' fingerprint configs, key
 * `fingerprints.v1` (same [EncryptedFileKvStore] envelope as
 * accounts/settings; fail-closed, no plaintext fallback).
 *
 * Write order matches [SettingsStore]: persist first, then swap the
 * in-memory map and notify. [onChanged] fires with the account id
 * after a committed save/remove so the coordinator can mark that
 * account's resident WebView dirty for rebuild (plan item 1).
 */
class FingerprintStore(private val kv: KvStore) {

    constructor(context: Context) : this(EncryptedFileKvStore(context))

    @Volatile
    var configs: Map<String, FingerprintConfig> = emptyMap()
        private set

    /** Invoked after a committed save/remove, never on a no-op. */
    var onChanged: ((accountId: String) -> Unit)? = null

    @Synchronized
    fun load() {
        val raw = kv.read(FINGERPRINTS_KEY)
        if (raw == null) {
            configs = emptyMap()
            return
        }
        val decoded = try {
            MiniJson.parse(raw)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("stored fingerprints payload is malformed")
        }
        @Suppress("UNCHECKED_CAST")
        val root = decoded as? Map<String, Any?>
            ?: throw IllegalArgumentException("stored fingerprints payload is malformed")
        @Suppress("UNCHECKED_CAST")
        val accounts = root["accounts"] as? Map<String, Any?> ?: emptyMap()
        val loaded = LinkedHashMap<String, FingerprintConfig>()
        for ((accountId, value) in accounts) {
            if (accountId.isBlank()) continue
            @Suppress("UNCHECKED_CAST")
            val map = value as? Map<String, Any?> ?: continue
            loaded[accountId] = FingerprintConfig.fromJson(map)
        }
        configs = loaded
    }

    /**
     * Stored config for [accountId], or the default OFF config.
     * A blank seed is filled with the derived stable seed in the
     * returned copy (persisted on the next [save]).
     */
    fun configFor(accountId: String): FingerprintConfig {
        val stored = configs[accountId]
            ?: return FingerprintConfig(seed = FingerprintSeed.derive(accountId))
        return if (stored.seed.isBlank()) {
            stored.copy(seed = FingerprintSeed.derive(accountId))
        } else {
            stored
        }
    }

    /**
     * Validate + persist [config] for [accountId]. An enabled config
     * with ERROR findings is refused (nothing is written) with the
     * Chinese messages joined in the exception. A blank/malformed seed
     * is replaced by the derived stable seed before writing.
     *
     * @return the config as actually stored (seed filled).
     */
    @Synchronized
    fun save(accountId: String, config: FingerprintConfig): FingerprintConfig {
        require(accountId.isNotBlank()) { "accountId required" }
        val errors = FingerprintValidator.errors(config)
        require(errors.isEmpty()) {
            errors.joinToString("；") { it.message }
        }
        val stored = if (FingerprintSeed.isWellFormed(config.seed)) {
            config
        } else {
            config.copy(seed = FingerprintSeed.derive(accountId))
        }
        if (configs[accountId] == stored) return stored
        val next = LinkedHashMap(configs)
        next[accountId] = stored
        kv.write(FINGERPRINTS_KEY, serialize(next))
        configs = next
        onChanged?.invoke(accountId)
        return stored
    }

    /** Drop the account's config entirely (back to default OFF). */
    @Synchronized
    fun remove(accountId: String) {
        if (accountId !in configs) return
        val next = LinkedHashMap(configs)
        next.remove(accountId)
        kv.write(FINGERPRINTS_KEY, serialize(next))
        configs = next
        onChanged?.invoke(accountId)
    }

    private fun serialize(map: Map<String, FingerprintConfig>): String {
        val accounts = LinkedHashMap<String, Any?>()
        for (accountId in map.keys.sorted()) {
            accounts[accountId] = map.getValue(accountId).toJson()
        }
        return MiniJson.stringify(
            linkedMapOf<String, Any?>("version" to 1L, "accounts" to accounts),
        )
    }

    companion object {
        const val FINGERPRINTS_KEY = "fingerprints.v1"
    }
}
