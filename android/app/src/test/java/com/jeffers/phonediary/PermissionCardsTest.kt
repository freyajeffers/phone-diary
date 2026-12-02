package com.jeffers.phonediary

import org.junit.Assert.assertEquals
import org.junit.Test

class PermissionCardsTest {
    @Test
    fun `both missing permissions show both cards`() {
        assertEquals(
            listOf(HomePermissionCard.ACCESSIBILITY, HomePermissionCard.NOTIFICATIONS),
            visiblePermissionCards(
                HomePermissionState(
                    accessibilityGranted = false,
                    notificationsGranted = false,
                ),
            ),
        )
    }

    @Test
    fun `granted permission cards are hidden`() {
        assertEquals(
            listOf(HomePermissionCard.NOTIFICATIONS),
            visiblePermissionCards(
                HomePermissionState(
                    accessibilityGranted = true,
                    notificationsGranted = false,
                ),
            ),
        )
        assertEquals(
            listOf(HomePermissionCard.ACCESSIBILITY),
            visiblePermissionCards(
                HomePermissionState(
                    accessibilityGranted = false,
                    notificationsGranted = true,
                ),
            ),
        )
        assertEquals(
            emptyList<HomePermissionCard>(),
            visiblePermissionCards(
                HomePermissionState(
                    accessibilityGranted = true,
                    notificationsGranted = true,
                ),
            ),
        )
    }

    @Test
    fun `a permission that is later revoked makes its card visible again`() {
        val granted = HomePermissionState(accessibilityGranted = true, notificationsGranted = true)
        val accessibilityRevoked = granted.copy(accessibilityGranted = false)
        val notificationsRevoked = granted.copy(notificationsGranted = false)

        assertEquals(
            listOf(HomePermissionCard.ACCESSIBILITY),
            visiblePermissionCards(accessibilityRevoked),
        )
        assertEquals(
            listOf(HomePermissionCard.NOTIFICATIONS),
            visiblePermissionCards(notificationsRevoked),
        )
    }
}
