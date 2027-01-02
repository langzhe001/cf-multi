package io.github.cfmulti.cf_multi.core

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest

/**
 * Signing-certificate self-check before vault unlock.
 *
 * Honest scope: this detects the app being re-signed with a different
 * certificate than the one first seen (TOFU pin, stored under the
 * Keystore master key in encrypted KV) or than a digest baked in at
 * release time ([EXPECTED_SIGNING_SHA256], filled by the main-side
 * builder — empty in this source tree, so TOFU applies). It does NOT
 * stop an attacker who controls the build/signing key, and a debug
 * build pins the debug certificate on first run: switching
 * debug→release (or rotating the release key) will refuse unlock
 * until the pin is cleared by clearing app data / restoring from the
 * passphrase-encrypted backup. That refusal is deliberate and stated
 * in the UI message; it never deletes vault data.
 */
class SignatureGuard(
    private val context: Context,
    private val pinKv: KvStore,
) {
    /** Current signing certificate SHA-256 hex, or null if unreadable. */
    fun currentCertSha256(): String? = try {
        val pm = context.packageManager
        val certBytes: ByteArray? = if (Build.VERSION.SDK_INT >= 28) {
            val info = pm.getPackageInfo(
                context.packageName,
                PackageManager.GET_SIGNING_CERTIFICATES,
            )
            val signers = info.signingInfo?.apkContentsSigners
            // Exactly one signer expected; multiple signers fail closed.
            if (signers == null || signers.size != 1) null
            else signers[0].toByteArray()
        } else {
            @Suppress("DEPRECATION")
            val info = pm.getPackageInfo(
                context.packageName, PackageManager.GET_SIGNATURES,
            )
            @Suppress("DEPRECATION")
            val signatures = info.signatures
            if (signatures == null || signatures.size != 1) null
            else signatures[0].toByteArray()
        }
        certBytes?.let {
            MessageDigest.getInstance("SHA-256").digest(it)
                .joinToString("") { byte -> "%02x".format(byte) }
        }
    } catch (e: Exception) {
        null
    }

    /**
     * Verify (and on first run, pin) the signing certificate.
     * Throws [VaultIntegrityException] on mismatch/unreadable so the
     * caller refuses unlock; returns the decision otherwise.
     */
    fun verifyOrPin(): IntegrityDecision {
        val stored = try {
            pinKv.read(PIN_KEY)
        } catch (e: Exception) {
            null
        }
        val current = currentCertSha256()
        val decision = IntegrityPin.decide(stored, current, EXPECTED_SIGNING_SHA256)
        when (decision) {
            IntegrityDecision.PIN_FIRST_RUN -> {
                val normalized = IntegrityPin.normalize(current)
                    ?: throw VaultIntegrityException(REFUSAL_MESSAGE)
                pinKv.write(PIN_KEY, normalized)
            }
            IntegrityDecision.OK -> Unit
            IntegrityDecision.MISMATCH, IntegrityDecision.UNREADABLE ->
                throw VaultIntegrityException(REFUSAL_MESSAGE)
        }
        return decision
    }

    companion object {
        const val PIN_KEY = "integrity-pin.v1"

        /**
         * Release builder: bake the release signing certificate
         * SHA-256 hex here (lowercase, no colons) to upgrade TOFU to
         * strict pinning. Empty = TOFU first-run pin.
         */
        const val EXPECTED_SIGNING_SHA256 = ""

        const val REFUSAL_MESSAGE =
            "应用签名与首次记录不一致，已拒绝解锁密码库（数据未删除）。" +
                "若为正常换签/调试包切换，请用口令加密备份恢复。"
    }
}
