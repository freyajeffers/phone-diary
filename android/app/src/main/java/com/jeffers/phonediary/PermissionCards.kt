package com.jeffers.phonediary

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.jeffers.phonediary.data.AccessibilityState
import com.jeffers.phonediary.device.BatteryOptimization
import com.jeffers.phonediary.device.BatteryStanding
import com.jeffers.phonediary.device.InstallSource
import com.jeffers.phonediary.screens.BatteryGuidance
import com.jeffers.phonediary.screens.RestrictedSettingsGuideCard
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.PdPrimaryButton
import com.jeffers.phonediary.ui.PdStatusBanner
import com.jeffers.phonediary.ui.PhoneDiarySpacing
import kotlinx.coroutines.delay

internal enum class HomePermissionCard {
    ACCESSIBILITY,
    NOTIFICATIONS,
}

/**
 * The phone's guard-relevant state, read as one value.
 *
 * The two permissions are the ones this screen has always shown. The two additions are the
 * v7 W08-01 reasons a phone can look set up and still record nothing: Android 13's
 * restricted settings (the Accessibility switch is greyed out and no sentence explains it)
 * and an OEM battery manager that stops the app overnight. Both default to the quiet
 * answer so a caller that only knows about permissions cannot accidentally raise an alarm.
 */
internal data class HomePermissionState(
    val accessibilityGranted: Boolean,
    val notificationsGranted: Boolean,
    val batteryUnrestricted: Boolean = true,
    val restrictedSettingsMayApply: Boolean = false,
)

internal fun visiblePermissionCards(state: HomePermissionState): List<HomePermissionCard> =
    buildList {
        if (!state.accessibilityGranted) add(HomePermissionCard.ACCESSIBILITY)
        if (!state.notificationsGranted) add(HomePermissionCard.NOTIFICATIONS)
    }

/** Battery guidance is shown until the exemption is proven, never on a failed read. */
internal fun shouldShowBatteryGuidance(state: HomePermissionState): Boolean = !state.batteryUnrestricted

/**
 * The restricted-settings guide is for a greyed-out switch, so it needs a missing grant as
 * well as an installer Android would restrict. It follows either grant because Android gates
 * the accessibility and notification switches with the same permission.
 */
internal fun shouldShowRestrictedSettingsGuide(state: HomePermissionState): Boolean =
    state.restrictedSettingsMayApply && !(state.accessibilityGranted && state.notificationsGranted)

private const val PERMISSION_STATE_POLL_MS = 2_000L

/**
 * The guard's own state, as the third of the child home's six cards.
 *
 * Enforcement runs in the accessibility service, which the parent has to switch on in
 * Android's settings — a toggle the app never used to mention. A published budget therefore
 * did nothing, silently, while the screen above said the phone was set up. This section is
 * the answer to "why is nothing being blocked?", and it disappears by itself once the
 * service is on, because it re-reads both halves of the setting on resume and twice a second
 * while the screen is open.
 *
 * It is the kit's banner rather than a card drawn here for three reasons. The state is not a
 * notice about the phone, it is the phone's condition, so it belongs in the same tone and
 * silhouette vocabulary as the header. The sentence and the control that fixes it are one
 * thing, so the action is drawn inside the banner instead of hanging below it. And a phone
 * that has discovered it cannot enforce anything is news — [PdStatusBanner.announce] makes
 * the first appearance interrupt a screen reader, with the failure tone deciding that it
 * interrupts rather than waiting its turn.
 *
 * The notification permission is the same banner in the warning tone and without the
 * announcement: blocking still works without it, what is lost is the notice that a limit was
 * reached — worth saying, not worth cutting into whatever the child is listening to.
 *
 * Two more conditions joined this section in v7 (W08-01) because they are the same question
 * — "why is nothing happening?" — with a different cause. Android 13 hides the Accessibility
 * switch itself from a non-Play install, so `RestrictedSettingsGuide` is drawn above the banner
 * and explains the greyed-out toggle before it is tapped. An OEM battery manager may stop the
 * app between syncs, so `BatteryGuidance` names this manufacturer's own path to an exemption.
 * Both draw nothing once their cause is gone, and neither claims anything about what is
 * recorded.
 */
@Composable
internal fun GuardSection(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var state by remember { mutableStateOf(readHomePermissionState(context)) }

    fun refresh() {
        state = readHomePermissionState(context)
    }

    val notificationPermissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            refresh()
        }

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                refresh()
                delay(PERMISSION_STATE_POLL_MS)
            }
        }
    }

    val cards = visiblePermissionCards(state)
    val restrictedSettings = shouldShowRestrictedSettingsGuide(state)
    val battery = shouldShowBatteryGuidance(state)
    if (cards.isEmpty() && !restrictedSettings && !battery) return

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Md)) {
        // First, because it explains the switch the banner below offers: a child who taps
        // "turn on" and lands on a greyed-out toggle has already spent the one attempt this
        // card exists to save.
        if (restrictedSettings) {
            RestrictedSettingsGuideCard()
        }
        cards.forEach { card ->
            when (card) {
                HomePermissionCard.ACCESSIBILITY ->
                    PdStatusBanner(
                        tone = PdBadgeTone.Bad,
                        title = stringResource(R.string.guard_off_title),
                        sentence = stringResource(R.string.guard_off_sentence),
                        announce = true,
                        action = {
                            PdPrimaryButton(
                                label = stringResource(R.string.guard_off_action),
                                onClick = {
                                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                },
                            )
                        },
                    )
                HomePermissionCard.NOTIFICATIONS ->
                    PdStatusBanner(
                        tone = PdBadgeTone.Warn,
                        title = stringResource(R.string.guard_notifications_title),
                        sentence = stringResource(R.string.guard_notifications_sentence),
                        action = {
                            // The label and the press are decided together: a button that says
                            // "Allow notifications" and opens a settings page is a button that
                            // did not do what it said.
                            val runtimePermission = needsNotificationRuntimePermission(context)
                            PdPrimaryButton(
                                label =
                                    stringResource(
                                        if (runtimePermission) {
                                            R.string.guard_notifications_action
                                        } else {
                                            R.string.guard_notifications_settings_action
                                        },
                                    ),
                                onClick = {
                                    if (runtimePermission) {
                                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    } else {
                                        context.startActivity(notificationSettingsIntent(context))
                                    }
                                },
                            )
                        },
                    )
            }
        }
        // The battery card carries its own banner, so it sits under the permission banners
        // rather than above them.
        if (battery) {
            BatteryGuidance()
        }
    }
}

internal fun readHomePermissionState(context: Context): HomePermissionState =
    HomePermissionState(
        accessibilityGranted = readAccessibilityGranted(context),
        notificationsGranted = readNotificationsGranted(context),
        batteryUnrestricted = BatteryOptimization.read(context) == BatteryStanding.UNRESTRICTED,
        restrictedSettingsMayApply = InstallSource.restrictedSettingsMayApplyNow(context),
    )

private fun readAccessibilityGranted(context: Context): Boolean =
    runCatching {
        val resolver = context.contentResolver
        AccessibilityState.isOn(
            Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
            Settings.Secure.getInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0),
        )
    }.getOrDefault(false)

private fun readNotificationsGranted(context: Context): Boolean =
    runCatching {
        val runtimeGranted =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        runtimeGranted && NotificationManagerCompat.from(context).areNotificationsEnabled()
    }.getOrDefault(false)

private fun needsNotificationRuntimePermission(context: Context): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
        PackageManager.PERMISSION_GRANTED

internal fun notificationSettingsIntent(context: Context): Intent =
    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(
        Settings.EXTRA_APP_PACKAGE,
        context.packageName,
    )
