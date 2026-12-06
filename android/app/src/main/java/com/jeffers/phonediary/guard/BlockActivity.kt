package com.jeffers.phonediary.guard

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.admin.DeviceOwnerPackageController
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.sync.SyncWorker
import com.jeffers.phonediary.ui.PhoneDiaryTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Small enough that a parent says yes without thinking twice. */
private const val REQUEST_MINUTES = 15

/** A parent's answer is worth a check, not a poll: the screen is reopened constantly. */
private const val CHECK_INTERVAL_MS = 60_000L

/** How often the screen asks whether the answer has arrived, without touching the network. */
private const val RECHECK_INTERVAL_MS = 20_000L

/**
 * The block screen.
 *
 * Deliberately not punitive and not mysterious: it names the app, says how much
 * time was allowed, and offers exactly one action. A child who understands why
 * an app closed is being told the truth; a child who sees a silent crash is
 * being lied to, and will learn to work around it.
 *
 * The limits shown come from the verified policy on this device, so what the
 * screen claims is what the device actually enforced.
 */

class BlockActivity : ComponentActivity() {
    // Activity-scoped so the request coroutine can update it from outside the
    // composable that renders it.
    private var askState by mutableStateOf<String?>(null)

    // The numbers are state, not locals, because this activity is reused: a second block
    // arrives through onNewIntent. Holding them in onCreate used to leave the screen
    // quoting the first block's figures forever — the guard logged "used=2641s" while the
    // child read "you have used 1 minute", which is the one kind of inaccuracy this screen
    // cannot afford.
    private var blockedPackage by mutableStateOf("")
    private var budgetSeconds by mutableIntStateOf(0)
    private var usedSeconds by mutableIntStateOf(0)
    private var pausedNow by mutableStateOf(false)
    private var grantedSeconds by mutableIntStateOf(0)
    private var lastCheckAt = 0L

    private fun readBlock(intent: Intent) {
        intent.getStringExtra(EXTRA_PACKAGE)?.let { blockedPackage = it }
        budgetSeconds = intent.getIntExtra(EXTRA_BUDGET_SECONDS, budgetSeconds)
        usedSeconds = intent.getIntExtra(EXTRA_USED_SECONDS, usedSeconds)
        pausedNow = intent.getBooleanExtra(EXTRA_PAUSED, pausedNow)
        grantedSeconds = intent.getIntExtra(EXTRA_GRANTED_SECONDS, grantedSeconds)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        readBlock(intent)

        // Re-check while she waits, not only when she comes back to the screen.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    delay(RECHECK_INTERVAL_MS)
                    checkAndMaybeFinish()
                }
            }
        }
        val packageName = blockedPackage
        val enrolled = DeviceStore(this).load() != null

        // The child's side of the bargain: the screen says to ask a parent, so it
        // has to offer a way to ask. Deliberately not a free-time button — the
        // request is a question, and a person answers it.
        fun askForMore() {
            lifecycleScope.launch {
                val result =
                    withContext(Dispatchers.IO) {
                        runCatching {
                            val store = DeviceStore(applicationContext)
                            val enrollment = store.load() ?: error("not paired")
                            val api = PhoneDiaryApi(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY)
                            api.restoreSession(enrollment.toSession())
                            api.requestTime(packageName, REQUEST_MINUTES, note = null)
                        }
                    }
                askState =
                    result.fold(
                        onSuccess = { "Asked. A parent will see it on the family page." },
                        onFailure = { error ->
                            val message = error.message ?: "Could not send the request."
                            if (message.contains("CONFLICT_STATE") || message.contains("already")) {
                                "Already asked. A parent will see it."
                            } else {
                                "Could not ask: $message"
                            }
                        },
                    )
            }
        }

        setContent {
            PhoneDiaryTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    BlockScreen(
                        appLabel = labelFor(blockedPackage),
                        budgetMinutes = budgetSeconds / 60,
                        usedMinutes = wholeMinutes(usedSeconds),
                        grantedSeconds = grantedSeconds,
                        paused = pausedNow,
                        // Asking for more time is the wrong question during a
                        // pause: a parent has already decided, so the screen
                        // offers no button that cannot help.
                        canAsk = enrolled && !pausedNow,
                        askState = askState,
                        onAsk = {
                            if (askState == null) {
                                askState = "Asking…"
                                askForMore()
                            }
                        },
                        onClose = ::goHome,
                    )
                }
            }
        }
    }

    /**
     * The activity is singleInstance with CLEAR_TOP, so a second block reuses
     * this instance instead of creating one. Without resetting the ask state the
     * button would stay disabled forever after the first ask, and the child
     * could never ask again even if the parent had said no.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        readBlock(intent)
        askState = null
    }

    override fun onResume() {
        super.onResume()
        // The service uses this to tell "our screen is up" from "the app is up".
        BlockState.showing = true

        // Ask the family whether this is still true, and keep asking while she waits.
        lifecycleScope.launch { checkAndMaybeFinish() }
    }

    /** False once the granted time has caught up with the usage the guard counted. */
    private fun stillBlocked(pkg: String): Boolean =
        runCatching {
            // `rules()` is already seconds: PolicyApplier reads `daily_budget_seconds`.
            // Multiplying by sixty here made a one-minute limit an hour.
            val limitSeconds = PolicyStore(applicationContext).rules()[pkg] ?: return@runCatching true
            val bonuses = BonusStore(applicationContext)
            BlockReleasePolicy.shouldRemainBlockedForLimit(
                paused = PauseStore(applicationContext).isPaused(),
                usedSeconds = UsageLedger(applicationContext).secondsToday(pkg),
                limitSeconds = limitSeconds,
                bonusMinutes = bonuses.bonusToday(pkg),
                floorSeconds = bonuses.floorToday(pkg),
            )
        }.getOrDefault(true)

    /**
     * A parent's "give 15 minutes" has to reach a child who is sitting on this screen.
     *
     * The block screen is a different activity, so the app's own foreground sync never ran
     * while it was up: the grant sat queued and the child was told to ask for help that
     * could not arrive until she happened to reopen the app. The sync is throttled; the
     * local check is free, so the screen can look as often as it likes.
     */
    private suspend fun checkAndMaybeFinish() {
        val pkg = blockedPackage
        if (pkg.isBlank()) return
        val now = System.currentTimeMillis()
        if (now - lastCheckAt >= CHECK_INTERVAL_MS) {
            lastCheckAt = now
            withContext(Dispatchers.IO) { runCatching { SyncWorker.runNow(applicationContext) } }
        }
        // Deciding reads the policy file and the usage ledger, and releasing the app is a
        // binder call into the platform. All of it is I/O: none of it may hold the frame a
        // child is staring at, which is what happened when the unsuspend ran on Main.
        val released =
            withContext(Dispatchers.IO) {
                val blocked = stillBlocked(pkg)
                if (!blocked) DeviceOwnerPackageController.unsuspend(applicationContext, setOf(pkg))
                !blocked
            }
        if (released) finish()
    }

    override fun onPause() {
        super.onPause()
        BlockState.showing = false
    }

    override fun onDestroy() {
        super.onDestroy()
        BlockState.showing = false
    }

    private fun labelFor(packageName: String): String =
        runCatching {
            // ApplicationInfoFlags is API 33 and this app ships to 31: the old int-based
            // call is deprecated but is the only one an Android 12 device understands.
            val info =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    packageManager.getApplicationInfo(
                        packageName,
                        PackageManager.ApplicationInfoFlags.of(0),
                    )
                } else {
                    @Suppress("DEPRECATION")
                    packageManager.getApplicationInfo(packageName, 0)
                }
            packageManager.getApplicationLabel(info).toString()
        }.getOrDefault(packageName)

    private fun goHome() {
        val home =
            Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(home)
        finishAndRemoveTask()
    }

    companion object {
        const val EXTRA_PACKAGE = "package"
        const val EXTRA_BUDGET_SECONDS = "budget_seconds"
        const val EXTRA_USED_SECONDS = "used_seconds"
        const val EXTRA_GRANTED_SECONDS = "granted_seconds"
        const val EXTRA_PAUSED = "paused"
    }
}

@Composable
private fun BlockScreen(
    appLabel: String,
    budgetMinutes: Int,
    usedMinutes: Int,
    grantedSeconds: Int = 0,
    paused: Boolean,
    canAsk: Boolean,
    askState: String?,
    onAsk: () -> Unit,
    onClose: () -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "Time's up for $appLabel",
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center,
        )

        Text(
            text =
                when {
                    paused -> "A parent has paused this app for now."
                    budgetMinutes > 0 && grantedSeconds > 0 ->
                        // A grant raises the effective budget, so a parent who set one
                        // minute can see "59 minutes" here. Say where the rest came from
                        // instead of letting the number contradict the portal.
                        "The limit for today was ${minutesText(budgetMinutes)}, " +
                            "including ${minutesText(wholeMinutes(grantedSeconds))} a parent " +
                            "added, and you have used ${minutesText(usedMinutes)}."
                    budgetMinutes > 0 ->
                        "The limit for today was ${minutesText(budgetMinutes)}, " +
                            "and you have used ${minutesText(usedMinutes)}."
                    else -> "This app is not available today."
                },
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 16.dp),
        )

        Text(
            text =
                if (paused) {
                    "It will come back when they unpause it. Emergency calls always work."
                } else {
                    "A parent can change this in the family portal. Emergency calls always work."
                },
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 24.dp),
        )

        if (canAsk) {
            Button(
                onClick = onAsk,
                enabled = askState == null,
                modifier = Modifier.padding(top = 32.dp),
            ) {
                Text("Ask for $REQUEST_MINUTES more minutes")
            }
            if (askState != null) {
                Text(
                    text = askState,
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
        }

        Button(
            onClick = onClose,
            modifier = Modifier.padding(top = if (canAsk) 16.dp else 32.dp),
        ) {
            Text("Close")
        }
    }
}

/**
 * "1 minute" reads as English; "$n minutes" for one reads as a bug — and this screen is
 * the one the child quotes back to the parent ("it said the limit was 1 minutes").
 */
internal fun minutesText(minutes: Int): String = if (minutes == 1) "1 minute" else "$minutes minutes"

/**
 * Whole minutes from the seconds the guard reports. A partial minute is shown as one
 * rather than zero: "you have used 0 minutes" while the app is blocked is a
 * contradiction the child can see.
 */
internal fun wholeMinutes(seconds: Int): Int = if (seconds <= 0) 0 else maxOf(1, seconds / 60)
