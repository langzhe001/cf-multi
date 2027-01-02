package io.github.cfmulti.cf_multi

import io.github.cfmulti.cf_multi.core.ConnectivityLogic
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure offline-banner logic (slice C): no Android, no network. */
class ConnectivityTest {

    @Test
    fun isOnlineAnyNetworkWithInternet() {
        assertFalse(ConnectivityLogic.isOnline(emptyList()))
        assertFalse(ConnectivityLogic.isOnline(listOf(false)))
        assertFalse(ConnectivityLogic.isOnline(listOf(false, false)))
        assertTrue(ConnectivityLogic.isOnline(listOf(true)))
        assertTrue(ConnectivityLogic.isOnline(listOf(false, true, false)))
    }

    @Test
    fun bannerVisibleOnlyOfflineAndNotDismissed() {
        assertTrue(ConnectivityLogic.bannerVisible(online = false, dismissed = false))
        assertFalse(ConnectivityLogic.bannerVisible(online = false, dismissed = true))
        assertFalse(ConnectivityLogic.bannerVisible(online = true, dismissed = false))
        assertFalse(ConnectivityLogic.bannerVisible(online = true, dismissed = true))
    }

    @Test
    fun dismissedResetsOnReconnectAndOnNewOfflineEpisode() {
        // Reconnect: reset regardless of prior dismiss.
        assertFalse(
            ConnectivityLogic.nextDismissed(
                previousOnline = false, online = true, dismissed = true,
            ),
        )
        assertFalse(
            ConnectivityLogic.nextDismissed(
                previousOnline = true, online = true, dismissed = true,
            ),
        )
        // New offline episode: a previous dismiss must not suppress.
        assertFalse(
            ConnectivityLogic.nextDismissed(
                previousOnline = true, online = false, dismissed = true,
            ),
        )
        // Still offline: keep this episode's dismiss (or lack of it).
        assertTrue(
            ConnectivityLogic.nextDismissed(
                previousOnline = false, online = false, dismissed = true,
            ),
        )
        assertFalse(
            ConnectivityLogic.nextDismissed(
                previousOnline = false, online = false, dismissed = false,
            ),
        )
    }
}
