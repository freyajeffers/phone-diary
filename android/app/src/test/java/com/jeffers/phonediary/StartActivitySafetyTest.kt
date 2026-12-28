package com.jeffers.phonediary

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression contract ensuring remaining `startActivity` / `startActivityForResult` call sites
 * across app, admin, and guard modules cannot crash with an uncaught `ActivityNotFoundException`.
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
        val source =
            codeOnly(
                mainSource(
                    "../feature-admin/src/main/java/com/jeffers/phonediary/admin/WipeCancelActivity.kt",
                ),
            )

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
}
