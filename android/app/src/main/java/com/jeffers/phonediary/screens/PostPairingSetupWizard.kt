package com.jeffers.phonediary.screens

import android.Manifest
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.jeffers.phonediary.ConsentSettingsLauncher
import com.jeffers.phonediary.R
import com.jeffers.phonediary.admin.UserSpaceAdminOffer
import com.jeffers.phonediary.appDetailsIntent
import com.jeffers.phonediary.consent.ConsentPermissionPlan
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.needsNotificationRuntimePermission
import com.jeffers.phonediary.notificationSettingsIntent
import com.jeffers.phonediary.sync.SyncWorker
import com.jeffers.phonediary.ui.PdActionFlow
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.PdCalloutBox
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PdPrimaryButton
import com.jeffers.phonediary.ui.PdSecondaryButton
import com.jeffers.phonediary.ui.PdStatusBanner
import com.jeffers.phonediary.ui.PhoneDiarySpacing
import com.jeffers.phonediary.ui.TextAction

/**
 * Linear post-pairing setup wizard shown immediately after enrollment completes.
 *
 * Walks through Notifications, Accessibility, Usage Access, Notification Listener, Device Admin
 * (automatically skipped on Device Owner phones), and OEM battery exemption. Every step verifies
 * live Android system state on `ON_RESUME` and never treats a button press as proof of a grant.
 */
@Composable
internal fun PostPairingSetupWizard(
    enrollment: Enrollment,
    setupStore: SetupWizardStore,
    onFinishLater: () -> Unit,
    onCompleted: () -> Unit,
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val lifecycleOwner = LocalLifecycleOwner.current
    var snapshot by remember(context) { mutableStateOf(readSetupWizardSnapshot(context)) }
    var activeStep by
        remember(enrollment.deviceId) {
            mutableStateOf(
                SetupWizardPlan.resolveActiveStep(
                    current = setupStore.activeStep(enrollment.deviceId),
                    snapshot = snapshot,
                ),
            )
        }
    var actionError by remember { mutableStateOf<String?>(null) }
    var syncingPolicy by remember(enrollment.deviceId) { mutableStateOf(true) }

    fun refreshLiveState() {
        val fresh = readSetupWizardSnapshot(context)
        snapshot = fresh
        val resolved = SetupWizardPlan.resolveActiveStep(activeStep, fresh)
        activeStep = resolved
        if (resolved != null) {
            setupStore.setActiveStep(enrollment.deviceId, resolved)
        }
    }

    val notificationPermissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            refreshLiveState()
        }

    LaunchedEffect(enrollment.deviceId) {
        syncingPolicy = true
        runCatching { SyncWorker.runNow(appContext) }
        syncingPolicy = false
        refreshLiveState()
    }

    DisposableEffect(lifecycleOwner, context, enrollment.deviceId) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    actionError = null
                    refreshLiveState()
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val applicableSteps = SetupWizardPlan.applicableSteps(snapshot)
    val completedCount = applicableSteps.count { SetupWizardPlan.isStepComplete(it, snapshot) }
    val currentStep = activeStep
    val openSettingsFailedMessage = stringResource(R.string.setup_open_settings_failed)

    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(PhoneDiarySpacing.Xl),
        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Lg),
    ) {
        WizardHeader(
            familyName = enrollment.familyName,
            completedCount = completedCount,
            totalCount = applicableSteps.size,
            syncingPolicy = syncingPolicy,
        )

        actionError?.let { message ->
            PdCalloutBox(sentence = message, tone = PdBadgeTone.Bad, announce = true)
        }

        if (currentStep == null) {
            WizardCompleteCard(onCompleted = onCompleted)
        } else {
            val stepPosition = applicableSteps.indexOf(currentStep).coerceAtLeast(0) + 1
            WizardStepContent(
                step = currentStep,
                stepNumber = stepPosition,
                totalSteps = applicableSteps.size,
                snapshot = snapshot,
                onRequestNotifications = {
                    if (needsNotificationRuntimePermission(context)) {
                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        openNotificationSettings(context)
                    }
                },
                onOpenNotificationSettings = { openNotificationSettings(context) },
                onOpenCategorySettings = { category ->
                    actionError = openConsentCategorySettings(context, category, openSettingsFailedMessage)
                },
                onOpenDeviceAdmin = {
                    runCatching { context.startActivity(UserSpaceAdminOffer.activationIntent(context)) }
                        .onFailure {
                            actionError = openSettingsFailedMessage
                        }
                },
                onSkipStep = {
                    actionError = null
                    val next = SetupWizardPlan.nextStepAfterSkip(currentStep, snapshot)
                    if (next != null) {
                        activeStep = next
                        setupStore.setActiveStep(enrollment.deviceId, next)
                    } else {
                        onFinishLater()
                    }
                },
                onFinishLater = onFinishLater,
            )
        }
    }
}

@Composable
private fun WizardHeader(
    familyName: String,
    completedCount: Int,
    totalCount: Int,
    syncingPolicy: Boolean,
) {
    val progress = if (totalCount > 0) completedCount.toFloat() / totalCount.toFloat() else 1f
    Column(verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm)) {
        Text(
            text = stringResource(R.string.setup_wizard_title),
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = stringResource(R.string.setup_wizard_subtitle, familyName),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            text = stringResource(R.string.setup_wizard_progress, completedCount, totalCount),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (syncingPolicy) {
            Text(
                text = stringResource(R.string.setup_wizard_syncing_policy),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun WizardCompleteCard(onCompleted: () -> Unit) {
    PdStatusBanner(
        tone = PdBadgeTone.Ok,
        title = stringResource(R.string.setup_wizard_complete_title),
        sentence = stringResource(R.string.setup_wizard_complete_sentence),
        action = {
            PdPrimaryButton(
                label = stringResource(R.string.setup_wizard_complete_action),
                onClick = onCompleted,
            )
        },
    )
}

@Composable
private fun WizardStepContent(
    step: SetupWizardStep,
    stepNumber: Int,
    totalSteps: Int,
    snapshot: SetupWizardSnapshot,
    onRequestNotifications: () -> Unit,
    onOpenNotificationSettings: () -> Unit,
    onOpenCategorySettings: (String) -> Unit,
    onOpenDeviceAdmin: () -> Unit,
    onSkipStep: () -> Unit,
    onFinishLater: () -> Unit,
) {
    if (SetupWizardPlan.shouldShowRestrictedSettingsGuide(step, snapshot)) {
        RestrictedSettingsGuideCard()
    }

    if (step == SetupWizardStep.BATTERY_OPTIMIZATION) {
        PdCard(
            title =
                stringResource(
                    R.string.setup_wizard_step_heading,
                    stepNumber,
                    totalSteps,
                    stringResource(setupStepTitleRes(step)),
                ),
        ) {
            BatteryGuidance()
            WizardStepFooter(onSkipStep = onSkipStep, onFinishLater = onFinishLater)
        }
        return
    }

    val context = LocalContext.current
    val runtimeNotificationPrompt =
        step == SetupWizardStep.NOTIFICATIONS && needsNotificationRuntimePermission(context)

    PdCard(
        title =
            stringResource(
                R.string.setup_wizard_step_heading,
                stepNumber,
                totalSteps,
                stringResource(setupStepTitleRes(step)),
            ),
    ) {
        Text(
            text = stringResource(stepDescriptionRes(step)),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = stringResource(stepDisclosureNoteRes(step)),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        PdActionFlow {
            PdPrimaryButton(
                label =
                    stringResource(
                        stepPrimaryActionRes(step, runtimeNotificationPrompt),
                    ),
                onClick = {
                    when (step) {
                        SetupWizardStep.NOTIFICATIONS -> onRequestNotifications()
                        SetupWizardStep.ACCESSIBILITY -> onOpenCategorySettings("screen")
                        SetupWizardStep.USAGE_ACCESS -> onOpenCategorySettings("usage")
                        SetupWizardStep.NOTIFICATION_LISTENER -> onOpenCategorySettings("notifications")
                        SetupWizardStep.DEVICE_ADMIN -> onOpenDeviceAdmin()
                        SetupWizardStep.BATTERY_OPTIMIZATION -> Unit
                    }
                },
            )
            if (runtimeNotificationPrompt) {
                PdSecondaryButton(
                    label = stringResource(R.string.guard_notifications_settings_action),
                    onClick = onOpenNotificationSettings,
                )
            }
        }
        WizardStepFooter(onSkipStep = onSkipStep, onFinishLater = onFinishLater)
    }
}

@Composable
private fun WizardStepFooter(
    onSkipStep: () -> Unit,
    onFinishLater: () -> Unit,
) {
    PdActionFlow {
        PdSecondaryButton(
            label = stringResource(R.string.setup_wizard_skip_step),
            onClick = onSkipStep,
        )
        TextAction(
            label = stringResource(R.string.setup_wizard_finish_later),
            onClick = onFinishLater,
        )
    }
}

private fun stepDescriptionRes(step: SetupWizardStep): Int =
    when (step) {
        SetupWizardStep.NOTIFICATIONS -> R.string.guard_notifications_sentence
        SetupWizardStep.ACCESSIBILITY -> R.string.guard_off_sentence
        SetupWizardStep.USAGE_ACCESS -> R.string.setup_step_usage_sentence
        SetupWizardStep.NOTIFICATION_LISTENER -> R.string.setup_step_notification_listener_sentence
        SetupWizardStep.DEVICE_ADMIN -> R.string.user_admin_sentence
        SetupWizardStep.BATTERY_OPTIMIZATION -> R.string.battery_guidance_sentence
    }

private fun stepDisclosureNoteRes(step: SetupWizardStep): Int =
    when (step) {
        SetupWizardStep.NOTIFICATIONS -> R.string.setup_step_notifications_note
        SetupWizardStep.ACCESSIBILITY -> R.string.setup_step_accessibility_note
        SetupWizardStep.USAGE_ACCESS -> R.string.setup_step_usage_note
        SetupWizardStep.NOTIFICATION_LISTENER -> R.string.setup_step_notification_listener_note
        SetupWizardStep.DEVICE_ADMIN -> R.string.user_admin_active_note
        SetupWizardStep.BATTERY_OPTIMIZATION -> R.string.battery_guidance_sentence
    }

private fun stepPrimaryActionRes(
    step: SetupWizardStep,
    runtimeNotificationPrompt: Boolean,
): Int =
    when (step) {
        SetupWizardStep.NOTIFICATIONS ->
            if (runtimeNotificationPrompt) {
                R.string.guard_notifications_action
            } else {
                R.string.guard_notifications_settings_action
            }
        SetupWizardStep.ACCESSIBILITY -> R.string.guard_off_action
        SetupWizardStep.USAGE_ACCESS -> R.string.setup_step_usage_action
        SetupWizardStep.NOTIFICATION_LISTENER -> R.string.setup_step_notification_listener_action
        SetupWizardStep.DEVICE_ADMIN -> R.string.user_admin_action
        SetupWizardStep.BATTERY_OPTIMIZATION -> R.string.battery_guidance_action
    }

private fun openConsentCategorySettings(
    context: Context,
    category: String,
    failureMessage: String,
): String? {
    val action =
        runCatching { ConsentPermissionPlan.forCategory(category).settingsAction }
            .getOrNull()
            ?: return failureMessage
    val opened = ConsentSettingsLauncher.open(context, category, action)
    return ConsentSettingsLauncher.failureMessage(opened)
}

private fun openNotificationSettings(context: Context) {
    runCatching {
        context.startActivity(notificationSettingsIntent(context))
    }.onFailure {
        runCatching { context.startActivity(appDetailsIntent(context)) }
            .onFailure {
                runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS)) }
            }
    }
}
