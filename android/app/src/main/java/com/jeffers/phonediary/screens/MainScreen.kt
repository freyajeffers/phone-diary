package com.jeffers.phonediary.screens

// The composition root: what the app draws, and the one piece of state the screens edit.
//
// It is the only thing that knows which screen is showing, and that knowledge is one
// `if` rather than a stack, because the app has two screens and no navigation between them
// other than the pairing link the activity already reads. Everything else is a screen plus
// a callback: `OnboardingScreen` reports a pairing, `PairedScreen` reports a check-in and a
// request to pair again, and both go back into this one `enrollment` value.
//
// Keeping the enrollment here and not in either screen is the unidirectional part: the
// header, the limits, the receipt and the copy all read the same object, so a check-in that
// writes a new enrollment lands on all four at once instead of in whichever screen happened
// to be holding the old one.
//
// The pair-again clear is the one side effect a screen cannot do by itself — it has to bind
// the cleanup to the old enrollment before clearing it, so it runs in a scope here rather
// than inline in the callback.

import android.util.Log
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.jeffers.phonediary.admin.DeviceOwnerGuard
import com.jeffers.phonediary.admin.DeviceOwnerPairing
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.EnrollmentLoad
import com.jeffers.phonediary.data.PairLinkRequest
import com.jeffers.phonediary.push.PushEndpointCleanup
import com.jeffers.phonediary.sync.SyncScheduler
import com.jeffers.phonediary.update.SelfUpdatePrompt
import com.jeffers.phonediary.update.SelfUpdateScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun MainScreen(
    pairLink: PairLinkRequest? = null,
    tabRequest: PairedTabRequest? = null,
) {
    val appContext = LocalContext.current.applicationContext
    val setupStore = remember(appContext) { SetupWizardStore(appContext) }
    var loaded by remember { mutableStateOf(DeviceStore(appContext).loadWithOutcome()) }
    var enrollment by remember { mutableStateOf(loaded.enrollment) }
    var showSetupWizard by
        remember {
            mutableStateOf(
                loaded.enrollment?.let { setupStore.shouldShowWizard(it.deviceId) } == true,
            )
        }
    var rePairing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        val updaterScheduling =
            withContext(Dispatchers.IO) {
                runCatching { SelfUpdateScheduler.ensurePeriodic(appContext) }
            }
        updaterScheduling.exceptionOrNull()?.let { error ->
            Log.e("PD_UPDATE", "periodic updater scheduling failed; continuing to UI", error)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        SelfUpdatePrompt(appContext)

        // A sync runs in the background, so the screen has to notice when it fails: otherwise
        // a phone the server no longer knows keeps showing "This phone is set up" until the
        // parent happens to reopen it.
        LaunchedEffect(enrollment?.deviceId, rePairing) {
            if (!shouldPollEnrollment(rePairing)) return@LaunchedEffect
            while (true) {
                delay(5_000)
                val fresh = withContext(Dispatchers.IO) { DeviceStore(appContext).loadWithOutcome() }
                loaded = fresh
                val record = fresh.enrollment ?: break
                if (record != enrollment) enrollment = record
            }
        }

        val paired = enrollment
        if (paired == null) {
            OnboardingScreen(
                pairLink = pairLink,
                // The setup screen is the same screen for three different situations, and
                // it used to say the same thing for all of them. A record that exists but
                // cannot be read is not a fresh install: it is this phone's own setup data
                // that failed, and the person holding it needs to hear that before typing
                // anything.
                unreadableEnrollment = loaded.outcome == EnrollmentLoad.UNREADABLE,
                onPaired = {
                    rePairing = false
                    setupStore.startForNewPairing(it.deviceId)
                    showSetupWizard = true
                    enrollment = it
                },
            )
        } else if (showSetupWizard) {
            PostPairingSetupWizard(
                enrollment = paired,
                setupStore = setupStore,
                onFinishLater = {
                    setupStore.markDeferred(paired.deviceId)
                    showSetupWizard = false
                },
                onCompleted = {
                    setupStore.markCompleted(paired.deviceId)
                    showSetupWizard = false
                },
            )
        } else {
            // Sync on open rather than only on create: coming back to the app is exactly when
            // a parent expects the diary to be current, and on an image whose job scheduler
            // accepts work and never dispatches it, this is the only path that runs at all.
            // Throttled by the scheduler, so flipping between apps does not hammer the server.
            //
            // Opening the app is the one moment a parent is watching the portal, so it is the
            // one moment a pending policy should land. Without this, "publish then check the
            // phone" waits for the background window (up to 15 minutes), and a limit that
            // takes that long reads as a limit that did not work — a test harness timed out
            // at seven minutes while the phone sat on the previous revision. Unique work with
            // REPLACE, so repeated opens coalesce.
            LaunchedEffect(paired.deviceId) {
                withContext(Dispatchers.IO) { SyncScheduler.syncNow(appContext) }
            }
            PairedScreen(
                enrollment = paired,
                // A page a notice asked for (the diary). Passed through rather than handled
                // here: the screen owns which page it shows, and this is only the value.
                tabRequest = tabRequest,
                onResumeSetup = { step ->
                    setupStore.resume(paired.deviceId, step)
                    showSetupWizard = true
                },
                // A managed phone may not re-pair from its own screen: the wipe this performs
                // leaves Device Owner in place, so the handset would keep a policy it could no
                // longer fetch and a family it could no longer reach (R9-AN-01). The gate is
                // here as well as in the screen, because a null callback is what the screen
                // draws from and this is the only place that clears anything.
                onPairAgain =
                    if (DeviceOwnerPairing.rePairAllowed(DeviceOwnerGuard.isOwner(appContext))) {
                        {
                            val previousEnrollment = paired
                            // Bind cleanup to the old enrollment before clearing it. A delayed
                            // worker must never read a future pairing. Everything keyed to this
                            // device belongs to a family that may no longer exist; pairing
                            // already clears the same state, and leaving it would make a new
                            // family inherit a stranger's policy and ledger.
                            scope.launch(Dispatchers.IO) {
                                if (!PushEndpointCleanup.prepareForIdentityClear(appContext, previousEnrollment)) {
                                    return@launch
                                }
                                // Keep device.json and InstallId. EnrollmentService requires the
                                // server to return the same device_id during recovery.
                                withContext(Dispatchers.Main) {
                                    setupStore.clear()
                                    showSetupWizard = false
                                    rePairing = true
                                    enrollment = null
                                }
                            }
                        }
                    } else {
                        null
                    },
                // The header, the limits section and the receipt all read this same state, so
                // a check-in has to land here to be visible at once.
                onCheckedIn = { enrollment = it },
            )
        }
    }
}

/**
 * Polling reloads `device.json` to surface background sync changes, but must stay paused while
 * the user intentionally opened onboarding via "pair again" with `device.json` still on disk.
 */
internal fun shouldPollEnrollment(rePairing: Boolean): Boolean = !rePairing
