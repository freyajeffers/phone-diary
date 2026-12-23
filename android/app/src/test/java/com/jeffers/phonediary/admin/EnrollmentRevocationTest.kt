package com.jeffers.phonediary.admin

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The identity half of an unenroll: what must be gone, in what order, and why twice is fine.
 *
 * The teardown itself needs a Device Owner phone, but the rules that decide whether a family
 * can be told "this phone is no longer enrolled" are readable properties of the code: the
 * push endpoint is cleared while the old identity still exists to authenticate it, the
 * wrapping key is destroyed only after the enrollment that holds ciphertext under it, and a
 * second run reports the same success as the first.
 */
class EnrollmentRevocationTest {
    private val source = codeOnly(mainSource("java/com/jeffers/phonediary/admin/EnrollmentRevocation.kt"))

    @Test
    fun `the identity is erased before the key that opens it is destroyed`() {
        val erase = source.indexOf("DeviceStore(context).clear()")
        val key = source.indexOf("DeviceKeyVault.destroy()")
        assertTrue("both halves must be present", erase > 0 && key > 0)
        assertTrue("a destroyed key first would strand every surviving ciphertext", erase < key)
    }

    @Test
    fun `the push endpoint is marked for cleanup while the old identity can still authenticate it`() {
        val push = source.indexOf("PushEndpointHandoff.prepareIdentityClear(context, enrollment)")
        val erase = source.indexOf("DeviceStore(context).clear()")
        assertTrue(push > 0)
        assertTrue("cleanup bound after the identity is gone can never run", push < erase)
    }

    @Test
    fun `every refreshable secret is revoked, not just the device owner`() {
        val secrets =
            listOf(
                "BreakGlassStore(context).destroy()",
                "SplitCustodyStore(context).clearCustody()",
                "DnsPauseStore(context).clear()",
            )
        for (secret in secrets) {
            assertTrue("$secret is part of the identity", source.contains(secret))
        }
    }

    @Test
    fun `each step is attempted even when an earlier one fails, and failures are reported`() {
        // runCatching around each step: one unavailable store must not leave the others
        // behind while the caller is told the phone is clean.
        assertTrue(source.contains("runCatching { BreakGlassStore(context).destroy() }"))
        assertTrue(source.contains("onFailure { errors += \"breakglass_seed\" }"))
        assertTrue(source.contains(".onFailure { errors += \"custody_keys\" }"))
        // The push handoff answers false when it could not persist the cleanup; that is a
        // failure the caller has to hear, not one to pass over.
        assertTrue(source.contains("if (!bound) errors += \"push_cleanup\""))
        // The wrapping key opens the diary database and the pending cleanup as well, so it
        // is destroyed only when none of them still needs it.
        assertTrue(source.contains("keepsWrappingKey(context, pushCleanupPending = \"push_cleanup\" in errors)"))
        assertTrue(source.contains("DatabaseKeyVault.exists(context)"))
        assertTrue(source.contains("if (!wrappingKeyStillNeeded &&"))
        assertTrue(source.contains("\"device_wrapping_key\""))
        assertTrue("the enrollment erase has its own failure branch", source.contains("enrollment:"))
    }

    @Test
    fun `the receipt is content-free`() {
        val receipt = EnrollmentRevocation.receipt(ownerCleared = true, enrollmentCleared = true)
        assertTrue(receipt.contains("released"))
        assertTrue(receipt.contains("erased"))
        assertFalse("no id, token or fingerprint belongs in a receipt", receipt.contains("device") || receipt.contains("key"))
        assertEquals("unenroll: owner=retained, enrollment=retained", EnrollmentRevocation.receipt(false, false))
    }

    @Test
    fun `a remote unenroll runs the teardown and then the revocation`() {
        val body = functionBody(codeOnly(mainSource("java/com/jeffers/phonediary/admin/DeviceOwnerUnenroller.kt")), "fun revokeEnrollment(")
        assertTrue(body.contains("EnrollmentRevocation.revoke(context)"))
        assertTrue(
            "the report keeps the owner's errors and adds the identity's",
            body.contains("(report.errors + revocation).distinct()"),
        )
        assertTrue(body.contains("enrollmentCleared = revocation.isEmpty()"))
        // The identity is erased only after ownership is really released: it is what lets a
        // still-managed phone be reached again.
        assertTrue(
            "a retained owner keeps the identity",
            body.contains("if (!report.ownerCleared)"),
        )
        assertTrue(body.contains("enrollment_retained_until_owner_released"))
    }
}
