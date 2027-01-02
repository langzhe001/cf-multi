package io.github.cfmulti.cf_multi.core

/**
 * Pure-JVM vault hardening primitives (no Android APIs, host-testable):
 * memory wiping, unlock-failure throttling, signing-certificate pin
 * decisions, and the sensitive-clipboard policy.
 *
 * Threat model (docs/vault-hardening.md): an external app trying to read
 * vault keys (overlay tapjacking, accessibility scraping, clipboard
 * harvesting, exported-component probing) and internal code paths that
 * might carry vault plaintext somewhere it must never go (logs, Intents,
 * templates, MCP, network). These primitives are the testable core; the
 * Android enforcement lives in VaultBoundEnvelope / SignatureGuard /
 * ui/SensitiveViews.
 */

/** Best-effort memory zeroing for secret-bearing arrays. */
object Wipe {
    fun bytes(value: ByteArray?) {
        value?.fill(0)
    }

    fun chars(value: CharArray?) {
        value?.fill('\u0000')
    }

    /**
     * Run [block] with a mutable copy of [secret] and wipe the copy
     * afterwards even on failure. The source [String] itself cannot be
     * wiped (immutable, may be interned/copied by the runtime) — callers
     * should prefer CharArray end-to-end where the platform allows it;
     * that residual is stated in docs/vault-hardening.md.
     */
    inline fun <T> withWipedChars(secret: String, block: (CharArray) -> T): T {
        val copy = secret.toCharArray()
        try {
            return block(copy)
        } finally {
            chars(copy)
        }
    }

    inline fun <T> withWipedBytes(secret: ByteArray, block: (ByteArray) -> T): T {
        try {
            return block(secret)
        } finally {
            bytes(secret)
        }
    }
}

/** Sensitive clipboard copies auto-clear after this long (was 30s). */
object ClipboardPolicy {
    const val AUTO_CLEAR_MILLIS = 15_000L
}

/**
 * Persisted unlock-failure throttle state.
 *
 * [failures] consecutive failures; [blockedUntilWallMillis] wall-clock
 * deadline; [lastSeenWallMillis] high-water mark so rolling the device
 * clock backwards cannot shorten a block (effective now is
 * max(wall, lastSeen)). A monotonic anchor is kept in memory by the
 * store for the current process; across process death the wall
 * high-water mark is the floor. Honest limit: an attacker who can edit
 * the encrypted guard record can reset this — but that record sits
 * under the Keystore master key, so editing it requires already
 * running code as this app.
 */
data class UnlockThrottleState(
    val failures: Int = 0,
    val blockedUntilWallMillis: Long = 0L,
    val lastSeenWallMillis: Long = 0L,
) {
    fun encode(): String =
        "$failures|$blockedUntilWallMillis|$lastSeenWallMillis"

    companion object {
        /** Corrupt/absent state fails safe: treated as fresh, never throws. */
        fun decode(text: String?): UnlockThrottleState {
            if (text.isNullOrBlank()) return UnlockThrottleState()
            val parts = text.split('|')
            if (parts.size != 3) return UnlockThrottleState()
            val failures = parts[0].toIntOrNull() ?: return UnlockThrottleState()
            val blocked = parts[1].toLongOrNull() ?: return UnlockThrottleState()
            val seen = parts[2].toLongOrNull() ?: return UnlockThrottleState()
            if (failures < 0 || failures > 10_000 || blocked < 0 || seen < 0) {
                return UnlockThrottleState()
            }
            return UnlockThrottleState(failures, blocked, seen)
        }
    }
}

object UnlockThrottle {
    /**
     * Delay after the n-th consecutive failure (1-based): two free
     * typos, then exponential 5s→30min cap. The platform biometric
     * prompt has its own lockout; this governs the app-passphrase path
     * and gate failures recorded by the UI.
     */
    fun delayAfterFailure(failures: Int): Long = when {
        failures <= 2 -> 0L
        failures == 3 -> 5_000L
        failures == 4 -> 15_000L
        failures == 5 -> 30_000L
        failures == 6 -> 60_000L
        failures == 7 -> 120_000L
        failures == 8 -> 300_000L
        failures == 9 -> 600_000L
        else -> 1_800_000L
    }

    fun onFailure(
        state: UnlockThrottleState,
        nowWallMillis: Long,
    ): UnlockThrottleState {
        val effectiveNow = maxOf(nowWallMillis, state.lastSeenWallMillis)
        val failures = state.failures + 1
        return UnlockThrottleState(
            failures = failures,
            blockedUntilWallMillis = effectiveNow + delayAfterFailure(failures),
            lastSeenWallMillis = effectiveNow,
        )
    }

    fun onSuccess(nowWallMillis: Long): UnlockThrottleState =
        UnlockThrottleState(0, 0L, nowWallMillis)

    /** Milliseconds until another attempt is allowed; 0 = allowed now. */
    fun remainingMillis(
        state: UnlockThrottleState,
        nowWallMillis: Long,
    ): Long {
        val effectiveNow = maxOf(nowWallMillis, state.lastSeenWallMillis)
        return (state.blockedUntilWallMillis - effectiveNow).coerceAtLeast(0L)
    }
}

/** Thrown when an unlock attempt arrives inside a throttle window. */
class VaultThrottledException(val remainingMillis: Long) :
    IllegalStateException("vault unlock throttled")

/** Thrown when the signing-certificate self-check refuses unlock. */
class VaultIntegrityException(message: String) : IllegalStateException(message)

/** Thrown when vault crypto needs a fresh user authentication. */
class VaultAuthRequiredException(message: String) : IllegalStateException(message)

enum class IntegrityDecision {
    /** No pin stored yet: pin the current certificate (TOFU). */
    PIN_FIRST_RUN,

    /** Current certificate matches the pin / baked-in expectation. */
    OK,

    /** Certificate changed: refuse to unlock. */
    MISMATCH,

    /** Certificate could not be read: refuse (fail closed). */
    UNREADABLE,
}

object IntegrityPin {
    /**
     * Decide from the stored pin (null/blank = none), the current
     * certificate SHA-256 hex (null = unreadable), and an optional
     * build-time expected digest baked in by the release builder
     * (blank = not baked). A baked expectation always wins over TOFU:
     * with it set, even a first run must match exactly.
     */
    fun decide(
        storedPinHex: String?,
        currentHex: String?,
        bakedExpectedHex: String,
    ): IntegrityDecision {
        val current = normalize(currentHex) ?: return IntegrityDecision.UNREADABLE
        val baked = normalize(bakedExpectedHex)
        if (baked != null) {
            return if (constantTimeEquals(baked, current)) {
                IntegrityDecision.OK
            } else {
                IntegrityDecision.MISMATCH
            }
        }
        val stored = normalize(storedPinHex)
            ?: return IntegrityDecision.PIN_FIRST_RUN
        return if (constantTimeEquals(stored, current)) {
            IntegrityDecision.OK
        } else {
            IntegrityDecision.MISMATCH
        }
    }

    fun normalize(hex: String?): String? {
        val cleaned = hex?.trim()?.lowercase()?.replace(":", "") ?: return null
        if (cleaned.length != 64) return null
        if (!cleaned.all { it in '0'..'9' || it in 'a'..'f' }) return null
        return cleaned
    }

    fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].code xor b[i].code)
        return diff == 0
    }
}

/**
 * Migration seam between [VaultStore] and the Android bound-key
 * envelope. Pure interface so the store stays host-testable.
 */
interface VaultKeyMigration {
    /** True once the vault document is encrypted under the bound key. */
    val isMigrated: Boolean

    /** True when this device can hold an auth-bound key (secure lock). */
    val canBind: Boolean

    /**
     * Run [block] (which re-saves the vault document) forcing
     * bound-key encryption, then verify by re-reading via [verify].
     * Implementations must only flip [isMigrated] after [verify]
     * succeeds, so an interrupted migration leaves the old ciphertext
     * readable (no data loss).
     */
    fun migrate(reencrypt: () -> Unit, verify: () -> Boolean): Boolean
}
