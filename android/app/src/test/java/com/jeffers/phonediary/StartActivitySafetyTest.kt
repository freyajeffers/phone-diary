package com.jeffers.phonediary

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression contract ensuring `startActivity`, `startActivityForResult`, SAF document-picker
 * launches, and browser URI opens cannot crash with an uncaught `ActivityNotFoundException`.
 */
class StartActivitySafetyTest {
    @Test
    fun `permission cards guard every settings startActivity call with fallbacks`() {
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/PermissionCards.kt"))

        assertTrue(
            "accessibility settings launch must be guarded",
            source.contains(
                "runCatching {\n" +
                    "                                        context.startActivity(" +
                    "Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))",
            ),
        )
        assertTrue(
            "notification settings launch must be guarded",
            source.contains(
                "runCatching {\n" +
                    "                                            context.startActivity(" +
                    "notificationSettingsIntent(context))",
            ),
        )
        assertTrue(
            "app details launch must be guarded",
            source.contains("runCatching { context.startActivity(appDetailsIntent(context)) }"),
        )
        assertTrue(
            "settings launches must fall back to general Settings when specific pages fail",
            source.contains("Settings.ACTION_SETTINGS"),
        )
    }

    @Test
    fun `wipe cancel activity fails closed when credential prompt cannot be started`() {
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/admin/WipeCancelActivity.kt"))

        assertTrue(
            "startActivityForResult must be guarded with runCatching",
            source.contains("runCatching {\n                startActivityForResult(intent, confirmRequestCode)"),
        )
        assertTrue(
            "unavailable credential activity must record denial and fail closed",
            source.contains("record(\"DO_WIPE_CANCEL_DENIED\", \"credential_activity_unavailable\")"),
        )
    }

    @Test
    fun `block activity and app guard service guard their startActivity calls`() {
        val block = codeOnly(mainSource("java/com/jeffers/phonediary/guard/BlockActivity.kt"))
        val guard = codeOnly(mainSource("java/com/jeffers/phonediary/guard/AppGuardService.kt"))

        assertTrue(
            "BlockActivity.goHome must guard startActivity(home)",
            block.contains("runCatching { startActivity(home) }"),
        )
        assertTrue(
            "AppGuardService must guard startActivity(intent) when launching BlockActivity",
            guard.contains("runCatching { startActivity(intent) }"),
        )
    }

    @Test
    fun `saf document pickers and external browser opens are guarded against missing handlers`() {
        val graduation =
            codeOnly(mainSource("java/com/jeffers/phonediary/admin/GraduationExportActivity.kt"))
        val auditExport =
            codeOnly(mainSource("java/com/jeffers/phonediary/screens/DiaryAuditExportSection.kt"))
        val diaryCopy =
            codeOnly(mainSource("java/com/jeffers/phonediary/screens/DiaryCopyCard.kt"))
        val proofCard =
            codeOnly(mainSource("java/com/jeffers/phonediary/screens/ProofAndPrivacyCard.kt"))
        val sneakernet =
            codeOnly(mainSource("java/com/jeffers/phonediary/screens/SneakernetSection.kt"))
        val transfer =
            codeOnly(mainSource("java/com/jeffers/phonediary/screens/TransferBackupFlow.kt"))

        assertTrue(
            "GraduationExportActivity must abort cleanly when DocumentsUI is unavailable",
            graduation.contains("runCatching { createDocument.launch(target) }") &&
                graduation.contains("abort(\"export_picker_unavailable\")"),
        )
        assertTrue(
            "DiaryAuditExportSection must guard save.launch",
            auditExport.contains("runCatching {\n                save.launch("),
        )
        assertTrue(
            "DiaryCopyCard must guard saveCopy.launch",
            diaryCopy.contains("runCatching {\n                                saveCopy.launch("),
        )
        assertTrue(
            "ProofAndPrivacyCard must guard saveProof.launch and uriHandler.openUri",
            proofCard.contains("runCatching {\n                                    saveProof.launch(") &&
                proofCard.contains("runCatching { uriHandler.openUri("),
        )
        assertTrue(
            "SneakernetSection must guard both createDocument and openDocument launches",
            sneakernet.contains("runCatching { createDocument.launch(EXPORT_FILE_NAME) }") &&
                sneakernet.contains("runCatching { openDocument.launch(arrayOf(\"*/*\")) }"),
        )
        assertTrue(
            "TransferBackupFlow must guard both openDocument and createDocument launches",
            transfer.contains("runCatching { openDocument.launch(arrayOf(\"*/*\")) }") &&
                transfer.contains("runCatching { createDocument.launch(\"phone-diary-backup.pdb\") }"),
        )
    }
}
