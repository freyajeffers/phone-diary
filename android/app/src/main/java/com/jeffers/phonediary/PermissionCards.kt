package com.jeffers.phonediary

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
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
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.jeffers.phonediary.consent.ConsentPreferences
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
    CALL_LOG,
    FILE_SYSTEM,
}

/**
 * The phone's guard-relevant state, read as one value.
 *
 * The two permissions are the ones this screen has always shown. The two additions are the
 * v7 W08-01 reasons a phone can look set up and still record nothing: Android 13's
 * restricted settings (the Accessibility switch is greyed out and no sentence explains it)
 * and an OEM battery manager that stops the app overnight. Both default to the quiet
 * answer so a caller that only knows about permissions cannot accidentally raise an alarm.
 *
 * [fileSystemConsentOn] and [fileSystemGranted] are the filesystem-metadata pair, and they
 * are deliberately two facts rather than one: Android's grant without the child's opt-in
 * records nothing, and the opt-in without the grant can only ask. The card is drawn for the
 * second case only, which is why consent is what decides whether it appears at all. Call-log
 * access follows the same separation, with [callLogAvailable] preventing an impossible prompt
 * on a device without telephony hardware.
 */
internal data class HomePermissionState(
    val accessibilityGranted: Boolean,
    val notificationsGranted: Boolean,
    val batteryUnrestricted: Boolean = true,
    val restrictedSettingsMayApply: Boolean = false,
    val callLogConsentOn: Boolean = false,
    val callLogGranted: Boolean = false,
    val callLogAvailable: Boolean = true,
    val fileSystemConsentOn: Boolean = false,
    val fileSystemGranted: Boolean = false,
)

internal fun visiblePermissionCards(state: HomePermissionState): List<HomePermissionCard> =
    buildList {
        if (!state.accessibilityGranted) add(HomePermissionCard.ACCESSIBILITY)
        if (!state.notificationsGranted) add(HomePermissionCard.NOTIFICATIONS)
        // Only after the child turns the category on: a card asking for call history access
        // before she has agreed to call-log collection would be a prompt for something the
        // phone is not collecting. Devices without telephony have no request they can fulfill.
        if (state.callLogConsentOn && state.callLogAvailable && !state.callLogGranted) {
            add(HomePermissionCard.CALL_LOG)
        }
        // Only after the child turns the category on: a card asking for media access
        // before she has agreed to file metadata collection would be a prompt for
        // something the phone is not collecting.
        if (state.fileSystemConsentOn && !state.fileSystemGranted) add(HomePermissionCard.FILE_SYSTEM)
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
 *
 * The file-system card is the one that only exists after a decision: it is drawn while the
 * child has the `file_system` category on and Android has not granted the storage access
 * that category needs. Before she turns it on, the card would be a request for something
 * the phone is not collecting.
 */
@Composable
internal fun GuardSection(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var state by remember { mutableStateOf(readHomePermissionState(context)) }
    var callLogRequestFailed by remember { mutableStateOf(false) }

    fun refresh() {
        state = readHomePermissionState(context)
    }

    val notificationPermissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            refresh()
        }
    val callLogPermissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            callLogRequestFailed = false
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
                                    runCatching {
                                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                    }.onFailure {
                                        runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS)) }
                                    }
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
                                        runCatching {
                                            context.startActivity(notificationSettingsIntent(context))
                                        }.onFailure {
                                            runCatching { context.startActivity(appDetailsIntent(context)) }
                                                .onFailure {
                                                    runCatching {
                                                        context.startActivity(Intent(Settings.ACTION_SETTINGS))
                                                    }
                                                }
                                        }
                                    }
                                },
                            )
                        },
                    )
                HomePermissionCard.CALL_LOG ->
                    PdStatusBanner(
                        tone = PdBadgeTone.Warn,
                        title = stringResource(R.string.guard_call_log_title),
                        sentence =
                            stringResource(
                                if (callLogRequestFailed) {
                                    R.string.guard_call_log_request_failed
                                } else {
                                    R.string.guard_call_log_sentence
                                },
                            ),
                        action = {
                            PdPrimaryButton(
                                label = stringResource(R.string.guard_call_log_action),
                                onClick = {
                                    runCatching {
                                        callLogPermissionLauncher.launch(Manifest.permission.READ_CALL_LOG)
                                    }.onFailure {
                                        callLogRequestFailed = true
                                    }
                                },
                            )
                        },
                    )
                HomePermissionCard.FILE_SYSTEM ->
                    FileSystemPermissionCard(onReturn = ::refresh)
            }
        }
        // The battery card carries its own banner, so it sits under the permission banners
        // rather than above them.
        if (battery) {
            BatteryGuidance()
        }
    }
}

/**
 * The file-access prompt for the `file_system` category, with Android's own two answers.
 *
 * On API 30+ the category needs the all-files grant, which is not a runtime permission:
 * Android has no dialog for it, and the only switch is on this app's own page in Settings
 * ("All files access"). So the button opens that page and the card re-reads the grant on
 * resume, exactly as the usage-access and accessibility rows do for their special access.
 * Below API 30 there is no all-files grant, and the card falls back to the SDK's read
 * permission prompt.
 *
 * After a refusal the platform can answer in two ways that look identical from here: a
 * permission that may be asked again (the dialog reappears) and one the user dismissed with
 * "don't ask again" (the request returns immediately, denied, forever). Android exposes the
 * difference through `shouldShowRequestPermissionRationale`, which is also false *before*
 * the first ask — so the app remembers that it asked once, and only then reads a false
 * rationale as permanent. That is the same distinction the notification card draws by
 * checking whether the runtime grant exists at all; here the platform cannot be asked
 * without the memory. For the Settings path there is no rationale to read: the switch is
 * either on or off, and the page is always the right place to change it.
 *
 * The label and the press stay one decision, as on the other cards: "Open app settings" is
 * only ever drawn when the press opens app settings.
 */
@Composable
private fun FileSystemPermissionCard(onReturn: () -> Unit) {
    val context = LocalContext.current
    val askedPreferences =
        remember(context) {
            context.getSharedPreferences(STORAGE_PROMPT_PREFS, Context.MODE_PRIVATE)
        }
    var askedBefore by
        remember {
            mutableStateOf(askedPreferences.getBoolean(KEY_STORAGE_PERMISSION_ASKED, false))
        }
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            onReturn()
        }

    val runtimeMissing =
        StoragePermissions.current().filter { permission ->
            ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED
        }
    val activity = context as? Activity
    val showsRationale =
        activity != null &&
            runtimeMissing.any { permission ->
                ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)
            }
    val openSettings = StoragePermissions.next(askedBefore = askedBefore, showsRationale = showsRationale)
    // The all-files grant decides the card where the platform has it: the media grants can
    // be held while Downloads and Documents stay unreadable.
    val needsAllFiles = StoragePermissions.allFilesSupported() && !StoragePermissions.hasAllFilesAccess()

    PdStatusBanner(
        tone = PdBadgeTone.Warn,
        title = stringResource(R.string.guard_file_system_title),
        sentence = stringResource(R.string.guard_file_system_sentence),
        action = {
            PdPrimaryButton(
                label =
                    stringResource(
                        when {
                            needsAllFiles -> R.string.guard_file_system_all_files_action
                            openSettings == StoragePermissions.Next.OPEN_SETTINGS ->
                                R.string.guard_file_system_settings_action
                            else -> R.string.guard_file_system_action
                        },
                    ),
                onClick = {
                    when {
                        needsAllFiles -> {
                            val intent =
                                StoragePermissions.allFilesSettingsIntent(context.packageName)
                            runCatching { context.startActivity(intent) }
                                .onFailure {
                                    runCatching {
                                        context.startActivity(StoragePermissions.allFilesSettingsFallbackIntent())
                                    }
                                }
                        }
                        openSettings == StoragePermissions.Next.OPEN_SETTINGS -> {
                            runCatching { context.startActivity(appDetailsIntent(context)) }
                                .onFailure {
                                    runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS)) }
                                }
                        }
                        else -> {
                            askedPreferences.edit().putBoolean(KEY_STORAGE_PERMISSION_ASKED, true).apply()
                            askedBefore = true
                            launcher.launch(runtimeMissing.toTypedArray())
                        }
                    }
                },
            )
        },
    )
}

/** This app's own page in Android's settings, where a permanently denied permission is reopened. */
internal fun appDetailsIntent(context: Context): Intent =
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
        .setData(Uri.parse("package:${context.packageName}"))

/** One preference, so the card can tell "never asked" from "asked and refused for good". */
private const val STORAGE_PROMPT_PREFS = "storage_prompt"
private const val KEY_STORAGE_PERMISSION_ASKED = "storage_permission_asked"

internal fun readHomePermissionState(context: Context): HomePermissionState {
    val callLogAvailable =
        runCatching {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
        }.getOrDefault(false)
    val callLogGranted =
        runCatching {
            callLogAvailable &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) ==
                PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    return HomePermissionState(
        accessibilityGranted = readAccessibilityGranted(context),
        notificationsGranted = readNotificationsGranted(context),
        batteryUnrestricted = BatteryOptimization.read(context) == BatteryStanding.UNRESTRICTED,
        restrictedSettingsMayApply = InstallSource.restrictedSettingsMayApplyNow(context),
        callLogConsentOn =
            ConsentPreferences(context).categoryOptedIn(ConsentPreferences.CATEGORY_CALL_LOG),
        callLogGranted = callLogGranted,
        callLogAvailable = callLogAvailable,
        fileSystemConsentOn =
            ConsentPreferences(context).categoryOptedIn(ConsentPreferences.CATEGORY_FILE_SYSTEM),
        fileSystemGranted = StoragePermissions.isGranted(context),
    )
}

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

internal fun needsNotificationRuntimePermission(context: Context): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
        PackageManager.PERMISSION_GRANTED

internal fun notificationSettingsIntent(context: Context): Intent =
    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(
        Settings.EXTRA_APP_PACKAGE,
        context.packageName,
    )
