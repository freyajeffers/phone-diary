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
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.PdPrimaryButton
import com.jeffers.phonediary.ui.PdStatusBanner
import com.jeffers.phonediary.ui.PhoneDiarySpacing
import kotlinx.coroutines.delay

internal enum class HomePermissionCard {
    ACCESSIBILITY,
    NOTIFICATIONS,
}

internal data class HomePermissionState(
    val accessibilityGranted: Boolean,
    val notificationsGranted: Boolean,
)

internal fun visiblePermissionCards(state: HomePermissionState): List<HomePermissionCard> =
    buildList {
        if (!state.accessibilityGranted) add(HomePermissionCard.ACCESSIBILITY)
        if (!state.notificationsGranted) add(HomePermissionCard.NOTIFICATIONS)
    }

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
    if (cards.isEmpty()) return

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Md)) {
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
    }
}

internal fun readHomePermissionState(context: Context): HomePermissionState =
    HomePermissionState(
        accessibilityGranted = readAccessibilityGranted(context),
        notificationsGranted = readNotificationsGranted(context),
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
