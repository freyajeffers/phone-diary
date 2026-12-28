package com.jeffers.phonediary.consent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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

    @Test
    fun `call_log and sms_metadata use plain-language escalation labels`() {
        assertEquals("your call history", ConsentEscalation.label("call_log"))
        assertEquals("when you send or receive messages", ConsentEscalation.label("sms_metadata"))
        val active =
            ConsentEscalation.active(
                requiredCategories = setOf("call_log", "sms_metadata"),
                optedIn = setOf("call_log", "sms_metadata"),
            )
        assertEquals(setOf("call_log", "sms_metadata"), active)
        val notice = ConsentEscalation.sentence(active)
        assertTrue(notice.contains("your call history"))
        assertTrue(notice.contains("when you send or receive messages"))
    }

    @Test
    fun `every announced category has an explicit escalation label`() {
        ConsentEscalation.ANNOUNCED.forEach { category ->
            assertNotEquals(
                "announced category $category must not fall back to raw slug",
                category.replace('_', ' '),
                ConsentEscalation.label(category),
            )
        }
    }
}
