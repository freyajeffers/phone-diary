package com.jeffers.phonediary.screens

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale

class PlainLanguageFormattersTest {
    @Test
    fun `booleans format as Yes and No`() {
        assertEquals("Yes", formatYesNo(true))
        assertEquals("No", formatYesNo(false))
    }

    @Test
    fun `epoch and ISO timestamps format into locale-aware dates without raw ISO separators`() {
        val epochMillis = Instant.parse("2026-12-21T16:30:00Z").toEpochMilli()
        val formatted = formatLocalDateTime(epochMillis, ZoneOffset.UTC, Locale.US)
        assertTrue(formatted, formatted.contains("2026"))
        assertFalse(formatted, formatted.contains("T"))

        val isoFormatted = formatIsoTimestamp("2026-12-21T16:30:00Z", ZoneOffset.UTC, Locale.US)
        assertEquals(formatted, isoFormatted)
        assertEquals("unknown time", formatIsoTimestamp("   "))
        assertEquals("not-a-date", formatIsoTimestamp("not-a-date"))
    }

    @Test
    fun `package names fall back cleanly when PackageManager is unavailable`() {
        assertEquals("Jelly", humanPackageName("org.lineageos.jelly"))
        assertEquals("Phone diary", humanPackageName("com.jeffers.phone_diary"))
        assertEquals("Unknown app", humanPackageName(""))
        assertEquals("Jelly", resolvePackageLabel(null, "org.lineageos.jelly"))
    }

    @Test
    fun `hardening profiles, proof categories, and pending actions map to plain language`() {
        assertEquals("Developer", formatHardeningProfile(ManagedDevicePolicy.HardeningProfile.DEV))
        assertEquals("Standard", formatHardeningProfile(ManagedDevicePolicy.HardeningProfile.STANDARD))
        assertEquals("Strict", formatHardeningProfile(ManagedDevicePolicy.HardeningProfile.STRICT))
        assertEquals("Not set", formatHardeningProfile(null))

        assertEquals("Diary", formatProofCategory("diary"))
        assertEquals("Screen text", formatProofCategory("screen_text"))
        assertEquals("Precise location", formatProofCategory("location_precise"))
        assertEquals("Custom category", formatProofCategory("custom_category"))

        assertEquals("deleting the family account", formatPendingCosignAction("delete_family"))
        assertEquals("resetting this phone", formatPendingCosignAction("reset_device"))
        assertEquals("stopping management on this phone", formatPendingCosignAction("unenroll_device_owner"))
        assertEquals("custom action", formatPendingCosignAction("custom_action"))
    }

    @Test
    fun `screens omit raw jargon and keep verification fields in technical disclosures`() {
        val deviceOwner = codeOnly(mainSource("java/com/jeffers/phonediary/screens/DeviceOwnerStatusScreen.kt"))
        assertFalse(deviceOwner.contains("ISO_LOCAL_DATE_TIME"))
        assertFalse(deviceOwner.contains("value.toString()"))

        val transfer = codeOnly(mainSource("java/com/jeffers/phonediary/screens/TransferBackupFlow.kt"))
        assertFalse(transfer.contains("debug and a release"))
        assertFalse(transfer.contains("divergent device"))

        val auditParts =
            functionBody(
                codeOnly(mainSource("java/com/jeffers/phonediary/screens/DiaryAuditParts.kt")),
                "internal fun AuditRow(",
            )
        assertFalse(auditParts.contains("\${row.table} \${row.rowId}"))

        val auditDetails = codeOnly(mainSource("java/com/jeffers/phonediary/screens/DiaryAuditDetails.kt"))
        assertTrue(auditDetails.contains("Technical verification details"))
        assertTrue(auditDetails.contains("SelectionContainer"))
        assertTrue(auditDetails.contains("Record: \${row.table} \${row.rowId}"))

        val proofCard = codeOnly(mainSource("java/com/jeffers/phonediary/screens/ProofAndPrivacyCard.kt"))
        assertTrue(proofCard.contains("Show technical details"))
        assertTrue(proofCard.contains("formatProofCategory(read.category)"))
        assertTrue(proofCard.contains("formatPendingCosignAction(waiting.action)"))
        assertTrue(proofCard.contains("formatIsoTimestamp(proof.deletionExecuteAfter)"))
    }
}
