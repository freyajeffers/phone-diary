// The activity: the lifecycle host, and nothing that draws.
//
// It was a screen file too. A single composable file holding the activity, the setup screen,
// the paired home and three cards inside it is not one thing that is too long — it is four
// things that cannot change independently: the lifecycle (link handling, permission request,
// foreground throttle) and the composition (what a paired phone sees). Splitting them is what
// let the setup screen and the child home each keep their own file, and it is what makes the
// next screen to split off a new file rather than another block on this one.
//
// What is left here can only be here: the pairing link on a cold start, the notification
// permission the watchdog needs, and the foreground sync throttle, because all three belong
// to the activity's lifecycle and to nothing the composables can reach.

package com.jeffers.phonediary

import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import com.jeffers.phonediary.admin.DeviceOwnerScheduleCoordinator
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.device.FoldPostureReporter
import com.jeffers.phonediary.push.UnifiedPushRegistrar
import com.jeffers.phonediary.screens.MainScreen
import com.jeffers.phonediary.screens.PairedTabRequest
import com.jeffers.phonediary.security.SecureWindow
import com.jeffers.phonediary.ui.AppSurface
import com.jeffers.phonediary.ui.PhoneDiaryTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Long enough to swallow an app switch, short enough to feel immediate. */
private const val FOREGROUND_SYNC_INTERVAL_MS = 20_000L

/**
 * The activity: the lifecycle host, and nothing that draws.
 *
 * The composition is `screens/MainScreen.kt` so this file stays a lifecycle rather than a
 * screen. What still lives here is what only an activity can own: the pairing link read once
 * on a cold start (after a rotation the composable restores its own field, and re-reading the
 * same intent would overwrite whatever had been typed over the prefilled code), the
 * notification-permission request the watchdog needs on Android 13+, and the throttle that
 * keeps resuming the app from turning into a sync per app switch.
 */
class MainActivity : ComponentActivity() {
    /** Wall clock of the last foreground sync, so resuming twice does not sync twice. */
    private var lastForegroundSyncAt = 0L

    /**
     * The link this app was started by, or one that arrived while it was already running:
     * a code to fill in, or the sentence explaining why the link could not be used.
     *
     * Held by the activity rather than by the screen because the same link arrives twice
     * in the two ways a link can: as the intent that started the app, and later through
     * [onNewIntent]. It only ever fills the field — pairing still needs the consent tick
     * and the button — so a link can point at the right screen but can never enrol a
     * phone by itself, and a link that does not parse shows its diagnosis instead of
     * leaving the field empty and saying nothing.
     */
    private val pairLink = PairLinkState()

    /**
     * A page a launch intent asked for, and a number that makes each arrival a new request.
     *
     * Held here for the same reason [incomingCode] is: the intent arrives twice in the two
     * ways an intent can (a cold start and [onNewIntent]), and the screen has to hear about
     * the second one even though it is already composed. The number is what tells the screen
     * "this is a new request" rather than "this is the same default again" across a rotation.
     */
    private var incomingTab by mutableStateOf<PairedTabRequest?>(null)

    private var tabRequestSerial = 0L

    override fun onResume() {
        super.onResume()
        reconcileFocusMode("focus lifecycle reconciliation failed")
        val appContext = applicationContext
        val now = System.currentTimeMillis()
        // Keep the main thread free on warm resume from Recent Apps: watchdog refresh,
        // encrypted store reads, push registration, and foreground sync all run on IO.
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                com.jeffers.phonediary.limits.LimitsWatchdog
                    .refresh(appContext)
            }.onFailure { error ->
                Log.e("PD_LIMITS", "watchdog refresh failed; continuing to UI", error)
            }
            val enrollment = runCatching { DeviceStore(appContext).load() }.getOrNull() ?: return@launch
            runCatching { UnifiedPushRegistrar.registerIfAvailable(appContext) }
            if (now - lastForegroundSyncAt < FOREGROUND_SYNC_INTERVAL_MS) return@launch
            lastForegroundSyncAt = now
            android.util.Log.i("PD_SYNC", "foreground sync on resume")
            runCatching {
                com.jeffers.phonediary.sync.SyncWorker
                    .runNow(appContext)
            }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // The second half of the deep link: the app was already running when the parent
        // tapped it. Filling the field is the whole of it — the consent tick and the
        // button are still the only things that can pair this phone. A link that does not
        // parse is recorded as a refusal, so the words that say why it was refused are
        // on the screen instead of the link disappearing.
        pairLink.onLink(intent.data?.toString())
        // A notice tapped while the app is open: the screen is already composed, so the
        // request has to arrive as state with a new serial rather than as a new composition.
        readTabRequest(intent)
        reconcileFocusMode("focus command reconciliation failed")
    }

    private fun reconcileFocusMode(failureMessage: String) {
        val appContext = applicationContext
        val inLockTask = DeviceOwnerScheduleCoordinator.isInLockTaskMode(this)
        lifecycleScope.launch {
            runCatching {
                val action =
                    withContext(Dispatchers.IO) {
                        DeviceOwnerScheduleCoordinator.computeFocusAction(appContext, inLockTask)
                    }
                if (!isFinishing && !isDestroyed) {
                    DeviceOwnerScheduleCoordinator.applyFocusAction(this@MainActivity, action)
                }
            }.onFailure { error -> Log.w("PD_DEVICE_OWNER", failureMessage, error) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Before super.onCreate, because the window has to be told it is edge-to-edge
        // before the decor is laid out; done after, the first frame is still drawn inside
        // the old bars and the app appears to jump once the screen settles.
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        // This activity hosts pairing, consent and transfer controls. Keep its full window out
        // of screenshots and recents as well as refusing overlays/tapjacking; the dialog
        // helper repeats the same defenses on each separate Compose dialog window.
        SecureWindow.apply(this, secure = true)

        // Folds are a gesture, not an event: the window adapter reports every angle on the
        // way open, so the reporter settles for half a second and keeps the last posture.
        // Started here because a window belongs to an activity — the sync worker that
        // uploads the fact has no window to look at.
        FoldPostureReporter.watch(this, lifecycleScope)

        // The intent that started the app may be a pairing link. Read once, on a fresh
        // start: after a rotation the field restores its own value, and re-reading the
        // same intent would overwrite whatever had been typed over the prefilled code.
        // A link that does not parse records its refusal, so the first frame already
        // says why it was refused instead of arriving empty.
        if (savedInstanceState == null) {
            pairLink.onLink(intent?.data?.toString())
            readTabRequest(intent)
        }

        // Android 13+ will not post the watchdog notice without this. Asked once, and only
        // on a paired phone — a phone in setup has nothing to say yet.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            val appContext = applicationContext
            lifecycleScope.launch {
                val enrolled =
                    withContext(Dispatchers.IO) {
                        runCatching { DeviceStore(appContext).load() != null }.getOrDefault(false)
                    }
                if (enrolled &&
                    checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 4101)
                }
            }
        }

        // The screen itself is `screens/MainScreen.kt`. This is the one place that has to
        // know about the activity, and the place a cold start's pairing link becomes the code
        // the setup screen fills in.
        setContent {
            PhoneDiaryTheme {
                AppSurface {
                    MainScreen(
                        pairLink = pairLink.request,
                        tabRequest = incomingTab,
                    )
                }
            }
        }
    }

    /**
     * Turns a launch intent's tab extra into a new request, or leaves the last one alone.
     *
     * A serial rather than the tab alone: `PairedScreen` saves the page it is showing, so
     * after a rotation the effect that applies a request would run again for the same tab and
     * pull the reader back to the diary after they had moved on. Only an intent that actually
     * names a tab increments it.
     */
    private fun readTabRequest(intent: android.content.Intent?) {
        val requested = PairedTabRequest.from(intent, serial = tabRequestSerial + 1) ?: return
        tabRequestSerial = requested.serial
        incomingTab = requested
    }
}

/**
 * What this phone calls itself before anyone renames it. `Build.MODEL` is the name the
 * parent already uses ("Pixel 7a"); the old hardcoded "Android phone" meant a family
 * with two children could not tell the two phones apart in the portal.
 */
internal fun defaultDeviceName(model: String? = Build.MODEL): String {
    val trimmed = model?.trim().orEmpty()
    return if (trimmed.isEmpty() || trimmed.equals("unknown", ignoreCase = true)) {
        "Android phone"
    } else {
        trimmed
    }
}
