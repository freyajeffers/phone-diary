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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.jeffers.phonediary.data.AccessibilityState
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

@Composable
internal fun MissingPermissionCards() {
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

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        cards.forEach { card ->
            when (card) {
                HomePermissionCard.ACCESSIBILITY ->
                    PermissionCard(
                        title = "Accessibility access is off",
                        description =
                            "Time limits cannot block apps until Phone Diary is enabled under Accessibility. " +
                                "This app never enables it silently.",
                        actionLabel = "Open Accessibility Settings",
                        onAction = {
                            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        },
                    )
                HomePermissionCard.NOTIFICATIONS ->
                    PermissionCard(
                        title = "Notifications are off",
                        description =
                            "Phone Diary needs notifications to show limit and safety notices. " +
                                "You can change this permission at any time.",
                        actionLabel =
                            if (needsNotificationRuntimePermission(context)) {
                                "Allow notifications"
                            } else {
                                "Open notification settings"
                            },
                        onAction = {
                            if (needsNotificationRuntimePermission(context)) {
                                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                context.startActivity(notificationSettingsIntent(context))
                            }
                        },
                    )
            }
        }
    }
}

@Composable
private fun PermissionCard(
    title: String,
    description: String,
    actionLabel: String,
    onAction: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(description, style = MaterialTheme.typography.bodyMedium)
            Button(onClick = onAction) { Text(actionLabel) }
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
