package com.jeffers.phonediary.consent

import org.junit.Assert.assertEquals
import org.junit.Test

class ConsentCoordinatorTest {
    @Test
    fun `a category is recordable only after opt in capability grant and no current consent`() {
        val ready =
            ConsentCoordinator.categoriesReadyForRecording(
                requiredCategories = setOf("usage", "notification_text", "location_precise"),
                optedInCategories = setOf("usage", "notification_text", "location_precise"),
                grantedCapabilities = setOf("usage_access", "notification_access"),
                currentConsents = mapOf("usage" to false, "notification_text" to true),
            )

        assertEquals(listOf("usage"), ready)
    }

    @Test
    fun `privacy sensitive categories remain absent unless explicitly opted in`() {
        val ready =
            ConsentCoordinator.categoriesReadyForRecording(
                requiredCategories = setOf("notification_text", "location_precise"),
                optedInCategories = emptySet(),
                grantedCapabilities = setOf("notification_access", "location_precise"),
                currentConsents = emptyMap(),
            )

        assertEquals(emptyList<String>(), ready)
    }
}
