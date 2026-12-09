package com.jeffers.phonediary.admin

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Who is offered the user-space device admin, and who must never be.
 *
 * Standard (non-owner) device admin buys one thing: Android asks before the app is removed
 * or switched off. It grants no policy power — the receiver's XML requests none — so it is
 * deterrence, not enforcement, and the offer is made only where it means something:
 *
 * 1. never on a Device Owner phone, because the owner role already blocks removal and a
 *    second admin prompt there would be a question with no effect;
 * 2. never while the admin is already active, or the card asks a question the child has
 *    answered;
 * 3. never before a family has published rules, because there is nothing yet to protect and
 *    the card would be the first thing a newly paired phone says.
 */
class UserSpaceAdminOfferTest {
    @Test
    fun `a paired phone with rules and no admin is offered the choice`() {
        assertTrue(UserSpaceAdminOffer.shouldOffer(isDeviceOwner = false, adminActive = false, hasPolicy = true))
    }

    @Test
    fun `a device owner is never offered a second admin`() {
        assertFalse(UserSpaceAdminOffer.shouldOffer(isDeviceOwner = true, adminActive = true, hasPolicy = true))
        // Even in the impossible state where the owner role is reported without an active
        // admin, the owner path is the one that blocks removal.
        assertFalse(UserSpaceAdminOffer.shouldOffer(isDeviceOwner = true, adminActive = false, hasPolicy = true))
    }

    @Test
    fun `an accepted offer stops being an offer`() {
        assertFalse(UserSpaceAdminOffer.shouldOffer(isDeviceOwner = false, adminActive = true, hasPolicy = true))
    }

    @Test
    fun `a phone with no policy yet is not asked`() {
        assertFalse(UserSpaceAdminOffer.shouldOffer(isDeviceOwner = false, adminActive = false, hasPolicy = false))
    }

    @Test
    fun `the explanation says what the admin does and does not do`() {
        // The system dialog is the only place a child or parent sees the request in
        // Android's own words; the sentence the app supplies must not oversell it.
        assertTrue(UserSpaceAdminOffer.EXPLANATION.contains("before"))
        assertTrue(UserSpaceAdminOffer.EXPLANATION.contains("does not change"))
    }

    @Test
    fun `the admin requests no policies`() {
        // The offer is deterrence. If this XML ever named a policy — wipe, lock, disable the
        // camera, write a secure setting — an ordinary install would be asking a family for
        // powers the feature never described, and the system dialog would list them.
        val xml = File("src/main/res/xml/device_admin_user_space.xml").readText()
        // The file's own comment names the powers it refuses, so the check reads the
        // document without its comments — otherwise the prose that explains the rule
        // would fail it.
        val declaration = xml.replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
        assertTrue("the receiver must declare an (empty) uses-policies element", declaration.contains("<uses-policies"))
        val policies =
            listOf(
                "wipe-data",
                "reset-password",
                "force-lock",
                "limit-password",
                "watch-login",
                "expire-password",
                "encrypted-storage",
                "disable-camera",
                "set-global-proxy",
            )
        policies.forEach { policy ->
            assertFalse("the user-space admin must not request $policy", declaration.contains(policy))
        }
    }

    @Test
    fun `the deactivation notice is not a threat`() {
        val notice = UserSpaceAdmin.DEACTIVATION_NOTICE
        assertTrue("the notice must say what happens rather than what will be done to them", notice.contains("family"))
        listOf("!", "will be punished", "warning").forEach { word ->
            assertFalse("the notice should not shout: $word", notice.contains(word))
        }
    }
}
