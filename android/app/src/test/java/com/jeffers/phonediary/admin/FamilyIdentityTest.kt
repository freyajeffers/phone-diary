package com.jeffers.phonediary.admin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The words Android shows about a family phone.
 *
 * The lock screen is the one place this app talks to somebody who is not the family — a
 * finder — so the tests are about what those sentences must never do: leave a blank strip,
 * carry a pasted essay, or keep saying "lost" after the phone is back.
 */
class FamilyIdentityTest {
    @Test
    fun `the ordinary lock screen names the family and, when there is one, who to call`() {
        val withContact = FamilyIdentity.lockScreen("Mum, 555-0100")
        assertTrue(withContact.contains("Phone Diary"))
        assertTrue(withContact.contains("call Mum, 555-0100"))

        val without = FamilyIdentity.lockScreen(null)
        assertTrue(without.contains("Phone Diary"))
        assertFalse(without.contains("call "))

        assertEquals(without, FamilyIdentity.lockScreen("   "))
    }

    @Test
    fun `lost mode says what a finder should do, and differs from the everyday line`() {
        val lost = FamilyIdentity.lostScreen("Mum, 555-0100")
        assertTrue(lost.contains("lost"))
        assertTrue(lost.contains("call Mum, 555-0100"))
        assertFalse(lost == FamilyIdentity.lockScreen("Mum, 555-0100"))

        val noContact = FamilyIdentity.lostScreen(null)
        assertTrue(noContact.contains("lost"))
        assertTrue(noContact.contains("police"))
    }

    @Test
    fun `a pasted contact is collapsed and capped before it reaches the platform`() {
        val messy = "  Mum,\n\n  555-0100   and   555-0101  "
        assertEquals("Mum, 555-0100 and 555-0101", FamilyIdentity.boundedContact(messy))

        val essay = "x".repeat(500)
        assertEquals(80, FamilyIdentity.boundedContact(essay)?.length)
        assertEquals(null, FamilyIdentity.boundedContact(" \n "))
    }

    @Test
    fun `the support message fits the platform's short-message limit`() {
        assertTrue(FamilyIdentity.supportMessage().length <= FamilyIdentity.SUPPORT_MESSAGE_LIMIT)
        assertTrue(FamilyIdentity.supportMessage().contains("Phone Diary"))
    }
}
