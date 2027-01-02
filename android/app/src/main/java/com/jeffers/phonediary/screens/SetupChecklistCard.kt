package com.jeffers.phonediary.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import com.jeffers.phonediary.R
import com.jeffers.phonediary.ui.BulletLine
import com.jeffers.phonediary.ui.PdActionFlow
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PdPrimaryButton
import com.jeffers.phonediary.ui.PhoneDiarySpacing

/**
 * Compact, auto-hiding setup checklist shown near the top of the Home tab while any required
 * Android grant or reliability setting is still missing.
 */
@Composable
internal fun SetupChecklistCard(
    onResumeSetup: (SetupWizardStep?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val snapshot = rememberLiveSetupSnapshot()
    if (!SetupWizardPlan.shouldShowChecklist(snapshot)) return
    val remaining = SetupWizardPlan.remainingSteps(snapshot)

    PdCard(
        modifier = modifier,
        title = stringResource(R.string.setup_checklist_title),
    ) {
        Text(
            stringResource(R.string.setup_checklist_summary, remaining.size),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column(verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xs)) {
            remaining.forEach { step ->
                BulletLine(stringResource(setupStepTitleRes(step)))
            }
        }
        PdActionFlow {
            PdPrimaryButton(
                label = stringResource(R.string.setup_checklist_resume_action),
                onClick = { onResumeSetup(remaining.firstOrNull()) },
            )
        }
    }
}

/**
 * Resume-setup entry point on the Settings tab; hides automatically once every required grant
 * is active.
 */
@Composable
internal fun SettingsResumeSetupCard(
    onResumeSetup: (SetupWizardStep?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val snapshot = rememberLiveSetupSnapshot()
    if (!SetupWizardPlan.shouldShowChecklist(snapshot)) return
    val remaining = SetupWizardPlan.remainingSteps(snapshot)

    PdCard(
        modifier = modifier,
        title = stringResource(R.string.setup_settings_resume_title),
    ) {
        Text(
            stringResource(R.string.setup_settings_resume_sentence, remaining.size),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        PdActionFlow {
            PdPrimaryButton(
                label = stringResource(R.string.setup_checklist_resume_action),
                onClick = { onResumeSetup(remaining.firstOrNull()) },
            )
        }
    }
}

@Composable
internal fun rememberLiveSetupSnapshot(): SetupWizardSnapshot {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var snapshot by remember(context) { mutableStateOf(readSetupWizardSnapshot(context)) }

    DisposableEffect(lifecycleOwner, context) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    snapshot = readSetupWizardSnapshot(context)
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    return snapshot
}

internal fun setupStepTitleRes(step: SetupWizardStep): Int =
    when (step) {
        SetupWizardStep.NOTIFICATIONS -> R.string.setup_step_notifications_title
        SetupWizardStep.ACCESSIBILITY -> R.string.setup_step_accessibility_title
        SetupWizardStep.USAGE_ACCESS -> R.string.setup_step_usage_title
        SetupWizardStep.NOTIFICATION_LISTENER -> R.string.setup_step_notification_listener_title
        SetupWizardStep.DEVICE_ADMIN -> R.string.setup_step_device_admin_title
        SetupWizardStep.BATTERY_OPTIMIZATION -> R.string.setup_step_battery_title
    }
