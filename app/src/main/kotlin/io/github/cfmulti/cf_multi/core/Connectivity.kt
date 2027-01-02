package io.github.cfmulti.cf_multi.core

/**
 * Pure offline-banner decisions (slice C). Android plumbing
 * (ConnectivityManager callbacks, initial probe) lives in
 * MainActivity; everything decidable without Android is here so it
 * is unit-tested on the JVM.
 *
 * "Online" means: at least one network reports the INTERNET
 * capability. NET_CAPABILITY_VALIDATED is deliberately NOT
 * required — a captive-portal / not-yet-validated network is still
 * treated as online-ish (fetches may succeed once the portal is
 * passed, and their own error handling covers the rest), so the
 * banner only appears when no network claims internet at all.
 */
object ConnectivityLogic {

    /** Any network with internet capability = online. Empty list
     *  (no networks at all) = offline. */
    fun isOnline(networks: List<Boolean>): Boolean = networks.any { it }

    /** Banner shows only while offline and not dismissed for the
     *  current offline episode. */
    fun bannerVisible(online: Boolean, dismissed: Boolean): Boolean =
        !online && !dismissed

    /**
     * Dismissed flag after a connectivity observation:
     *  - online: always reset, so the next offline episode shows
     *    the banner again (reconnect auto-hides + re-arms);
     *  - transition online -> offline: reset (new episode, a
     *    dismiss from a previous episode must not suppress it);
     *  - still offline: keep the user's dismiss for this episode.
     */
    fun nextDismissed(
        previousOnline: Boolean,
        online: Boolean,
        dismissed: Boolean,
    ): Boolean = when {
        online -> false
        previousOnline -> false
        else -> dismissed
    }
}
