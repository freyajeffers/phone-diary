package com.jeffers.phonediary.update

import android.content.Context
import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.jeffers.phonediary.admin.DeviceOwnerGuard
import com.jeffers.phonediary.device.InstallSource
import com.jeffers.phonediary.ui.PdActionFlow
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.PdCalloutBox
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PdPrimaryButton
import com.jeffers.phonediary.ui.PdSecondaryButton
import com.jeffers.phonediary.ui.PhoneDiarySpacing
import com.jeffers.phonediary.ui.minimumTouchTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private const val TAG = "PD_UPDATE"

/**
 * A download in the units a person compares downloads in.
 *
 * Decimal units, because that is what the F-Droid page prints beside the file: a card that
 * said "35.9 MiB" beside a repository that says "37.7 MB" would invite a comparison between
 * two numbers that are the same size. Pure, so the format is measured rather than eyeballed.
 */
internal fun updateSizeText(bytes: Long): String =
    when {
        bytes < 1_000L -> "$bytes bytes"
        bytes < 1_000_000L -> String.format(Locale.US, "%.1f kB", bytes / 1_000.0)
        else -> String.format(Locale.US, "%.1f MB", bytes / 1_000_000.0)
    }

/**
 * The facts a person can check against the F-Droid page before installing anything.
 *
 * A card that says only "an update is available" asks for trust. These are the values the
 * installer itself re-checks — the version, the artifact's name, its size and its SHA-256,
 * and the certificate digest the APK is signed by — printed so the offer can be compared
 * with the repository the phone is configured against rather than believed.
 */
internal fun releaseFacts(release: FdroidRelease): List<String> {
    val facts =
        mutableListOf(
            "Version ${release.versionName} (build ${release.versionCode})",
            "File ${release.fileName}",
            "Size ${updateSizeText(release.size)}",
            "SHA-256 ${release.sha256}",
        )
    release.signerDigests
        .sorted()
        .firstOrNull()
        ?.let { digest -> facts.add("Signed by $digest") }
    return facts
}

/**
 * What Android will do when the update is accepted, in this phone's own terms.
 *
 * A managed phone installs silently; an unmanaged one shows the platform's confirmation
 * screen. Saying which one is about to happen is the difference between an update someone
 * chose and one that appears to arrive on its own.
 */
internal fun installSentence(managed: Boolean): String =
    if (managed) {
        "This managed phone can install it without another confirmation."
    } else {
        "Android will show its normal confirmation screen before installing it."
    }

internal sealed interface SelfUpdateUiState {
    data object Idle : SelfUpdateUiState

    data object Checking : SelfUpdateUiState

    data class Available(
        val release: FdroidRelease,
    ) : SelfUpdateUiState

    data class Installing(
        val release: FdroidRelease,
    ) : SelfUpdateUiState

    data class Failed(
        val message: String,
    ) : SelfUpdateUiState

    /** Not a failure: the update exists and is waiting for a parent's pin. */
    data class Notice(
        val message: String,
    ) : SelfUpdateUiState
}

/**
 * Checks once whenever the app enters the foreground and offers an inline, dismissible update
 * card.
 *
 * The offer used to be a modal dialog, which is a strange shape for a question nobody has to
 * answer now: it covered the diary, it could not be read later, and on a phone whose updater
 * checked on every resume it was the first thing a child saw. It is a card above the screen
 * instead — the same kit card the screens are made of, saying the version, what can be
 * verified about it, and what Android will do when it is accepted. *Not now* leaves the
 * phone exactly as it was; the periodic checker keeps running either way, so declining is
 * never the last chance to update.
 */
@Composable
internal fun SelfUpdatePrompt(context: Context) {
    // The card is an F-Droid card: it reads F-Droid's signed index and offers a build from
    // that repository. A Play install, an `adb install` or a file-manager install has no such
    // channel, so this composable draws nothing at all rather than a card that promises an
    // update path this install does not have.
    if (!InstallSource.isFdroidInstallNow(context)) return
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<SelfUpdateUiState>(SelfUpdateUiState.Idle) }

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (!SelfUpdateScheduler.APP_OPEN_CHECK_ENABLED) return@repeatOnLifecycle
            val isOwner =
                com.jeffers.phonediary.admin.DeviceOwnerGuard
                    .isOwner(context.applicationContext)
            val isChecking =
                state is SelfUpdateUiState.Checking || state is SelfUpdateUiState.Installing
            if (!SelfUpdateScheduler.shouldPromptOnAppOpen(isOwner, isChecking)) return@repeatOnLifecycle

            state = SelfUpdateUiState.Checking
            val result =
                withContext(Dispatchers.IO) {
                    runCatching { SelfUpdateInstaller.checkForUpdate(context.applicationContext) }
                }
            state =
                result.fold(
                    onSuccess = { release ->
                        release?.let(SelfUpdateUiState::Available) ?: SelfUpdateUiState.Idle
                    },
                    onFailure = { error ->
                        Log.w(TAG, "app-open update check failed", error)
                        SelfUpdateUiState.Idle
                    },
                )
        }
    }

    when (val current = state) {
        is SelfUpdateUiState.Available ->
            UpdateAvailableCard(
                context = context,
                release = current.release,
                onDismiss = { state = SelfUpdateUiState.Idle },
                onInstall = {
                    state = SelfUpdateUiState.Installing(current.release)
                    scope.launch {
                        val result =
                            withContext(Dispatchers.IO) {
                                runCatching {
                                    SelfUpdateInstaller.install(
                                        context.applicationContext,
                                        current.release,
                                    )
                                }
                            }
                        state =
                            result.fold(
                                onSuccess = { attempt ->
                                    when (attempt) {
                                        UpdateAttempt.SUBMITTED,
                                        UpdateAttempt.USER_ACTION_REQUIRED,
                                        -> SelfUpdateUiState.Idle
                                        UpdateAttempt.NO_UPDATE ->
                                            SelfUpdateUiState.Failed(
                                                "This update is no longer newer than the installed app.",
                                            )
                                        UpdateAttempt.AWAITING_PARENT ->
                                            SelfUpdateUiState.Notice(
                                                "A parent has to approve this version before it can install.",
                                            )
                                        UpdateAttempt.SKIPPED ->
                                            SelfUpdateUiState.Failed(
                                                "The update could not be started on this phone.",
                                            )
                                    }
                                },
                                onFailure = { error ->
                                    Log.w(TAG, "update installation was not started", error)
                                    SelfUpdateUiState.Failed(
                                        "The update could not be started. The scheduled update will try again.",
                                    )
                                },
                            )
                    }
                },
            )
        is SelfUpdateUiState.Installing -> StartingUpdateCard(current.release)
        is SelfUpdateUiState.Failed ->
            UpdateFailedCard(
                message = current.message,
                onDismiss = { state = SelfUpdateUiState.Idle },
            )
        is SelfUpdateUiState.Notice ->
            UpdateNoticeCard(
                message = current.message,
                onDismiss = { state = SelfUpdateUiState.Idle },
            )
        SelfUpdateUiState.Checking,
        SelfUpdateUiState.Idle,
        -> Unit
    }
}

/**
 * The offer, as a compact scrollable card rather than a dialog or fixed header.
 *
 * It names the version and actions first, and keeps the full verification digests and install
 * explanation behind an expandable *Verification details* toggle so the banner never crowds the
 * screen while keeping every SHA-256 and signer digest accessible on demand.
 */
@Composable
private fun UpdateAvailableCard(
    context: Context,
    release: FdroidRelease,
    onDismiss: () -> Unit,
    onInstall: () -> Unit,
) {
    val managed = DeviceOwnerGuard.isOwner(context)
    var showVerificationDetails by rememberSaveable(release.versionCode) { mutableStateOf(false) }
    PdCard(title = "Update available") {
        Text(
            "Version ${release.versionName} is ready to install.",
            style = MaterialTheme.typography.bodyMedium,
        )
        PdActionFlow {
            PdPrimaryButton(label = "Update now", onClick = onInstall)
            PdSecondaryButton(label = "Not now", onClick = onDismiss)
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .minimumTouchTarget()
                    .toggleable(
                        value = showVerificationDetails,
                        role = Role.Button,
                        onValueChange = { showVerificationDetails = it },
                    ).semantics(mergeDescendants = true) {
                        stateDescription = if (showVerificationDetails) "Expanded" else "Collapsed"
                        if (showVerificationDetails) {
                            collapse {
                                showVerificationDetails = false
                                true
                            }
                        } else {
                            expand {
                                showVerificationDetails = true
                                true
                            }
                        }
                    }.padding(vertical = PhoneDiarySpacing.Xs),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Verification details",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                if (showVerificationDetails) "Hide" else "Show",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        if (showVerificationDetails) {
            releaseFacts(release).forEach { fact -> Text(fact, style = MaterialTheme.typography.bodySmall) }
            Text(installSentence(managed), style = MaterialTheme.typography.bodySmall)
            Text(
                "These are the values the installer checks against the signed repository before " +
                    "Android receives the file.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/**
 * The card between the press and Android's own installer.
 *
 * Nothing can be pressed here, and nothing needs to be: the button that was pressed carries
 * its own spinner, and the sentence says which version is being checked so a slow download
 * is distinguishable from one that never started.
 */
@Composable
private fun StartingUpdateCard(release: FdroidRelease) {
    PdCard(title = "Starting update") {
        Text(
            "Verifying version ${release.versionName} against the signed repository…",
            style = MaterialTheme.typography.bodySmall,
        )
        PdPrimaryButton(label = "Starting update", enabled = false, loading = true, onClick = {})
    }
}

/**
 * What went wrong, said where the offer was.
 *
 * The card is still dismissible and the periodic updater is still scheduled, so a failed
 * app-open attempt is a sentence rather than a dead end — and it is announced
 * (`announce = true`), because it appears while the eye is still on the button that produced it.
 */
@Composable
private fun UpdateFailedCard(
    message: String,
    onDismiss: () -> Unit,
) {
    PdCard(title = "Update not started") {
        PdCalloutBox(sentence = message, tone = PdBadgeTone.Warn, announce = true)
        PdActionFlow {
            PdSecondaryButton(label = "Dismiss", onClick = onDismiss)
        }
    }
}

/**
 * The third answer an install attempt can give: neither done nor broken.
 *
 * A Device Owner installs for the family, so a build the parents have not pinned is *waiting*
 * rather than refused — the same bytes become installable the moment the policy names them. It
 * gets its own card because "the update could not be started" would teach a child to ignore the
 * one message that means somebody is about to change their phone.
 */
@Composable
private fun UpdateNoticeCard(
    message: String,
    onDismiss: () -> Unit,
) {
    PdCard(title = "Update waiting for approval") {
        PdCalloutBox(sentence = message, tone = PdBadgeTone.Neutral, announce = true)
        PdActionFlow {
            PdSecondaryButton(label = "Dismiss", onClick = onDismiss)
        }
    }
}
