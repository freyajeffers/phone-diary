package com.jeffers.phonediary.screens

import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PostPairingSetupWizardTest {
    private fun allMissing(
        isDeviceOwner: Boolean = false,
        restrictedSettingsMayApply: Boolean = false,
        requiredCategories: Set<String> = emptySet(),
    ): SetupWizardSnapshot =
        SetupWizardSnapshot(
            notificationsGranted = false,
            accessibilityGranted = false,
            usageAccessGranted = false,
            notificationListenerGranted = false,
            deviceAdminActive = false,
            isDeviceOwner = isDeviceOwner,
            batteryUnrestricted = false,
            restrictedSettingsMayApply = restrictedSettingsMayApply,
            requiredCategories = requiredCategories,
        )

    private fun allGranted(isDeviceOwner: Boolean = false): SetupWizardSnapshot =
        SetupWizardSnapshot(
            notificationsGranted = true,
            accessibilityGranted = true,
            usageAccessGranted = true,
            notificationListenerGranted = true,
            deviceAdminActive = !isDeviceOwner,
            isDeviceOwner = isDeviceOwner,
            batteryUnrestricted = true,
        )

    @Test
    fun `wizard steps follow the required linear sequence and include usage and notification listener before policy sync`() {
        val snapshot = allMissing(requiredCategories = emptySet())

        assertEquals(
            listOf(
                SetupWizardStep.NOTIFICATIONS,
                SetupWizardStep.ACCESSIBILITY,
                SetupWizardStep.USAGE_ACCESS,
                SetupWizardStep.NOTIFICATION_LISTENER,
                SetupWizardStep.DEVICE_ADMIN,
                SetupWizardStep.BATTERY_OPTIMIZATION,
            ),
            SetupWizardPlan.applicableSteps(snapshot),
        )
        assertTrue(SetupWizardPlan.remainingSteps(snapshot).contains(SetupWizardStep.USAGE_ACCESS))
        assertTrue(SetupWizardPlan.remainingSteps(snapshot).contains(SetupWizardStep.NOTIFICATION_LISTENER))
    }

    @Test
    fun `device owner phones automatically skip the user-space device admin step`() {
        val ownerSnapshot = allMissing(isDeviceOwner = true)

        assertFalse(
            "Device Owner phones must not be asked for user-space Device Admin",
            SetupWizardPlan.applicableSteps(ownerSnapshot).contains(SetupWizardStep.DEVICE_ADMIN),
        )
        assertTrue(SetupWizardPlan.isStepComplete(SetupWizardStep.DEVICE_ADMIN, ownerSnapshot))
        assertEquals(
            SetupWizardStep.BATTERY_OPTIMIZATION,
            SetupWizardPlan.resolveActiveStep(
                current = SetupWizardStep.DEVICE_ADMIN,
                snapshot =
                    ownerSnapshot.copy(
                        notificationsGranted = true,
                        accessibilityGranted = true,
                        usageAccessGranted = true,
                        notificationListenerGranted = true,
                    ),
            ),
        )
    }

    @Test
    fun `returning with a granted permission advances automatically while an ungranted return stays on the same step`() {
        val beforeReturn = allMissing()
        assertEquals(
            "returning without granting must not advance the step",
            SetupWizardStep.NOTIFICATIONS,
            SetupWizardPlan.resolveActiveStep(SetupWizardStep.NOTIFICATIONS, beforeReturn),
        )

        val notificationsGranted = beforeReturn.copy(notificationsGranted = true)
        assertEquals(
            SetupWizardStep.ACCESSIBILITY,
            SetupWizardPlan.resolveActiveStep(SetupWizardStep.NOTIFICATIONS, notificationsGranted),
        )

        val accessibilityGranted = notificationsGranted.copy(accessibilityGranted = true)
        assertEquals(
            SetupWizardStep.USAGE_ACCESS,
            SetupWizardPlan.resolveActiveStep(SetupWizardStep.ACCESSIBILITY, accessibilityGranted),
        )

        val usageGranted = accessibilityGranted.copy(usageAccessGranted = true)
        assertEquals(
            SetupWizardStep.NOTIFICATION_LISTENER,
            SetupWizardPlan.resolveActiveStep(SetupWizardStep.USAGE_ACCESS, usageGranted),
        )

        val listenerGranted = usageGranted.copy(notificationListenerGranted = true)
        assertEquals(
            SetupWizardStep.DEVICE_ADMIN,
            SetupWizardPlan.resolveActiveStep(SetupWizardStep.NOTIFICATION_LISTENER, listenerGranted),
        )

        val adminGranted = listenerGranted.copy(deviceAdminActive = true)
        assertEquals(
            SetupWizardStep.BATTERY_OPTIMIZATION,
            SetupWizardPlan.resolveActiveStep(SetupWizardStep.DEVICE_ADMIN, adminGranted),
        )

        val complete = adminGranted.copy(batteryUnrestricted = true)
        assertNull(SetupWizardPlan.resolveActiveStep(SetupWizardStep.BATTERY_OPTIMIZATION, complete))
        assertTrue(SetupWizardPlan.allComplete(complete))
    }

    @Test
    fun `skipping a step advances to the next remaining step and wraps if earlier steps are still missing`() {
        val snapshot = allMissing()
        assertEquals(
            SetupWizardStep.ACCESSIBILITY,
            SetupWizardPlan.nextStepAfterSkip(SetupWizardStep.NOTIFICATIONS, snapshot),
        )
        assertEquals(
            SetupWizardStep.NOTIFICATIONS,
            SetupWizardPlan.nextStepAfterSkip(SetupWizardStep.BATTERY_OPTIMIZATION, snapshot),
        )
        val onlyBatteryLeft = allGranted().copy(batteryUnrestricted = false)
        assertNull(SetupWizardPlan.nextStepAfterSkip(SetupWizardStep.BATTERY_OPTIMIZATION, onlyBatteryLeft))
    }

    @Test
    fun `restricted settings guide appears on sideloaded Android 13+ before Accessibility and Notification Listener`() {
        val sideloaded = allMissing(restrictedSettingsMayApply = true)
        assertTrue(SetupWizardPlan.shouldShowRestrictedSettingsGuide(SetupWizardStep.ACCESSIBILITY, sideloaded))
        assertTrue(
            SetupWizardPlan.shouldShowRestrictedSettingsGuide(SetupWizardStep.NOTIFICATION_LISTENER, sideloaded),
        )
        assertFalse(SetupWizardPlan.shouldShowRestrictedSettingsGuide(SetupWizardStep.NOTIFICATIONS, sideloaded))
        assertFalse(SetupWizardPlan.shouldShowRestrictedSettingsGuide(SetupWizardStep.USAGE_ACCESS, sideloaded))
        assertFalse(SetupWizardPlan.shouldShowRestrictedSettingsGuide(SetupWizardStep.DEVICE_ADMIN, sideloaded))
        assertFalse(SetupWizardPlan.shouldShowRestrictedSettingsGuide(SetupWizardStep.BATTERY_OPTIMIZATION, sideloaded))

        val playInstalled = allMissing(restrictedSettingsMayApply = false)
        assertFalse(SetupWizardPlan.shouldShowRestrictedSettingsGuide(SetupWizardStep.ACCESSIBILITY, playInstalled))
        assertFalse(
            SetupWizardPlan.shouldShowRestrictedSettingsGuide(SetupWizardStep.NOTIFICATION_LISTENER, playInstalled),
        )

        val grantedSideloaded = sideloaded.copy(accessibilityGranted = true, notificationListenerGranted = true)
        assertFalse(
            SetupWizardPlan.shouldShowRestrictedSettingsGuide(SetupWizardStep.ACCESSIBILITY, grantedSideloaded),
        )
        assertFalse(
            SetupWizardPlan.shouldShowRestrictedSettingsGuide(SetupWizardStep.NOTIFICATION_LISTENER, grantedSideloaded),
        )
    }

    @Test
    fun `home checklist hides when all required grants are active and reappears if any grant is revoked`() {
        val complete = allGranted()
        assertFalse(SetupWizardPlan.shouldShowChecklist(complete))
        assertEquals(emptyList<SetupWizardStep>(), SetupWizardPlan.remainingSteps(complete))

        val accessibilityRevoked = complete.copy(accessibilityGranted = false)
        assertTrue(SetupWizardPlan.shouldShowChecklist(accessibilityRevoked))
        assertEquals(listOf(SetupWizardStep.ACCESSIBILITY), SetupWizardPlan.remainingSteps(accessibilityRevoked))

        val usageRevoked = complete.copy(usageAccessGranted = false)
        assertTrue(SetupWizardPlan.shouldShowChecklist(usageRevoked))
        assertEquals(listOf(SetupWizardStep.USAGE_ACCESS), SetupWizardPlan.remainingSteps(usageRevoked))

        val batteryRevoked = complete.copy(batteryUnrestricted = false)
        assertTrue(SetupWizardPlan.shouldShowChecklist(batteryRevoked))
        assertEquals(listOf(SetupWizardStep.BATTERY_OPTIMIZATION), SetupWizardPlan.remainingSteps(batteryRevoked))
    }

    @Test
    fun `setup wizard store persists active step, defer, resume, and completion across restarts`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = SetupWizardStore(context)
        store.clear()

        assertFalse("existing paired device with no stored state does not auto-open wizard", store.shouldShowWizard("dev-1"))

        store.startForNewPairing("dev-1")
        assertTrue(store.shouldShowWizard("dev-1"))
        assertEquals(SetupWizardStep.NOTIFICATIONS, store.activeStep("dev-1"))

        store.setActiveStep("dev-1", SetupWizardStep.USAGE_ACCESS)
        val reloaded = SetupWizardStore(context)
        assertTrue(reloaded.shouldShowWizard("dev-1"))
        assertEquals(SetupWizardStep.USAGE_ACCESS, reloaded.activeStep("dev-1"))

        reloaded.markDeferred("dev-1")
        assertFalse(reloaded.shouldShowWizard("dev-1"))
        assertFalse(reloaded.isCompleted("dev-1"))

        reloaded.resume("dev-1", SetupWizardStep.NOTIFICATION_LISTENER)
        assertTrue(reloaded.shouldShowWizard("dev-1"))
        assertEquals(SetupWizardStep.NOTIFICATION_LISTENER, reloaded.activeStep("dev-1"))

        reloaded.markCompleted("dev-1")
        assertFalse(reloaded.shouldShowWizard("dev-1"))
        assertTrue(reloaded.isCompleted("dev-1"))
        assertNull(reloaded.activeStep("dev-1"))

        reloaded.clear()
        assertFalse(reloaded.isCompleted("dev-1"))
    }

    @Test
    fun `main screen routes newly paired devices to the setup wizard and wires resume from paired tabs`() {
        val main = codeOnly(mainSource("java/com/jeffers/phonediary/screens/MainScreen.kt"))
        assertTrue(main.contains("setupStore.startForNewPairing(it.deviceId)"))
        assertTrue(main.contains("PostPairingSetupWizard("))
        assertTrue(main.contains("onResumeSetup ="))
    }

    @Test
    fun `wizard runs immediate foreground sync, requests POST_NOTIFICATIONS, and reuses existing guides`() {
        val wizard = codeOnly(mainSource("java/com/jeffers/phonediary/screens/PostPairingSetupWizard.kt"))
        assertTrue(wizard.contains("SyncWorker.runNow(appContext)"))
        assertTrue(wizard.contains("ActivityResultContracts.RequestPermission()"))
        assertTrue(wizard.contains("Manifest.permission.POST_NOTIFICATIONS"))
        assertTrue(wizard.contains("ConsentPermissionPlan.forCategory("))
        assertTrue(wizard.contains("ConsentSettingsLauncher.open("))
        assertTrue(wizard.contains("RestrictedSettingsGuideCard()"))
        assertTrue(wizard.contains("BatteryGuidance()"))
        assertTrue(wizard.contains("Lifecycle.Event.ON_RESUME"))
        assertFalse(
            "wizard must never silently opt into optional collection categories",
            wizard.contains("setCategoryOptedIn("),
        )
    }

    @Test
    fun `home tab renders checklist near the top and settings tab puts management and consent above backup tools`() {
        val home = codeOnly(functionBody(mainSource("java/com/jeffers/phonediary/screens/PairedHomeTab.kt"), "fun PairedHomeTab("))
        val checklistPos = home.indexOf("SetupChecklistCard(")
        val syncPos = home.indexOf("SyncNowSection(")
        assertTrue("Home tab must render SetupChecklistCard", checklistPos >= 0)
        assertTrue("SetupChecklistCard must appear near the top above SyncNowSection", checklistPos < syncPos)

        val settings =
            codeOnly(
                functionBody(
                    mainSource("java/com/jeffers/phonediary/screens/PairedSettingsTab.kt"),
                    "fun PairedSettingsTab(",
                ),
            )
        val resumePos = settings.indexOf("SettingsResumeSetupCard(")
        val adminPos = settings.indexOf("UserSpaceAdminSection()")
        val consentPos = settings.indexOf("ConsentAccessSection(")
        val backupPos = settings.indexOf("BackupSection()")
        val sneakernetPos = settings.indexOf("SneakernetSection()")
        assertTrue("Settings tab must offer Resume setup", resumePos >= 0)
        assertTrue("UserSpaceAdminSection must appear above BackupSection", adminPos in 0 until backupPos)
        assertTrue("ConsentAccessSection must appear above BackupSection", consentPos in 0 until backupPos)
        assertTrue("ConsentAccessSection must appear above SneakernetSection", consentPos in 0 until sneakernetPos)
    }
}
