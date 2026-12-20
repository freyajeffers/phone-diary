package com.jeffers.phonediary.consent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConsentEscalationTest {
    @Test
    fun `only locally opted in Class D categories are announced`() {
        val active =
            ConsentEscalation.active(
                requiredCategories = setOf("screen_text", "sms_text", "usage"),
                optedIn = setOf("screen_text", "usage"),
            )

        assertEquals(setOf("screen_text"), active)
        assertTrue(ConsentEscalation.sentence(active).contains("what is on your screen"))
    }

    @Test
    fun `the escalation notice is empty when local consent is revoked`() {
        assertEquals("", ConsentEscalation.sentence(emptySet()))
    }
}
