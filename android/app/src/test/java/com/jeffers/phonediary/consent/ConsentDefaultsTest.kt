package com.jeffers.phonediary.consent

import org.junit.Assert.assertFalse
import org.junit.Test

class ConsentDefaultsTest {
    @Test
    fun `collection categories stay disabled until explicit enablement`() {
        val categories =
            listOf(
                "usage",
                "screen",
                "notifications",
                "notification_text",
                "location",
                "location_precise",
                "screen_text",
                // File metadata is a picture of what she keeps on her phone: off until
                // she says otherwise, and read by CollectionGate before anything else.
                "file_system",
            )

        categories.forEach { category ->
            assertFalse("$category must require explicit opt-in", ConsentDefaults.CATEGORY_OPTED_IN_BY_DEFAULT)
        }
    }

    @Test
    fun `unknown categories are never implicitly enabled`() {
        assertFalse(ConsentDefaults.CATEGORY_OPTED_IN_BY_DEFAULT)
    }
}
