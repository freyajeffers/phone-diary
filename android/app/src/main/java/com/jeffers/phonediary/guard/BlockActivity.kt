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
 *
 * What it says is a [BlockUiState]: the activity owns the facts, the state owns the
 * sentences. That split is why the composable takes three arguments instead of nine,
 * and why the words can be tested without a device.
 */
class BlockActivity : ComponentActivity() {
    // Activity-scoped so the request coroutine can update it from outside the
    // composable that renders it.
    private var askState by mutableStateOf<String?>(null)

    // The block is state, not locals, because this activity is reused: a second block
    // arrives through onNewIntent. Holding these in onCreate used to leave the screen
    // quoting the first block's figures forever — the guard logged "used=2641s" while the
    // child read "you have used 1 minute", which is the one kind of inaccuracy this screen
    // cannot afford.
    private var request by mutableStateOf(BlockRequest())

    private var lastCheckAt = 0L

    private fun readBlock(intent: Intent): BlockRequest =
        BlockRequest(
            packageName = intent.getStringExtra(EXTRA_PACKAGE) ?: request.packageName,
            budgetSeconds = intent.getIntExtra(EXTRA_BUDGET_SECONDS, request.budgetSeconds),
            usedSeconds = intent.getIntExtra(EXTRA_USED_SECONDS, request.usedSeconds),
            paused = intent.getBooleanExtra(EXTRA_PAUSED, request.paused),
            grantedSeconds = intent.getIntExtra(EXTRA_GRANTED_SECONDS, request.grantedSeconds),
            pausedUntilMillis = intent.getLongExtra(EXTRA_PAUSED_UNTIL, request.pausedUntilMillis),
        )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        request = readBlock(intent)

        // Re-check while she waits, not only when she comes back to the screen.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    delay(RECHECK_INTERVAL_MS)
                    checkAndMaybeFinish()
                }
            }
        }
        val enrolled = DeviceStore(this).load() != null

        // The child's side of the bargain: the screen says to ask a parent, so it
        // has to offer a way to ask. Deliberately not a free-time button — the
        // request is a question, and a person answers it.
        fun askForMore() {
            // Read at the tap, not at onCreate: this activity is reused for a second
            // block, and the request has to name the app on screen now — not the one
            // that happened to open the screen first.
            val packageName = request.packageName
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
                        state =
                            blockUiState(
                                request = request,
                                appLabel = labelFor(request.packageName),
                                // Asking for more time is the wrong question during a
                                // pause: a parent has already decided, so the screen
                                // offers no button that cannot help.
                                canAsk = enrolled && !request.paused,
                                askState = askState,
                            ),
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
        request = readBlock(intent)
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
        val pkg = request.packageName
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

        /** The parent's pause deadline, so the screen can name the hour it ends. */
        const val EXTRA_PAUSED_UNTIL = "paused_until"
    }
}

@Composable
private fun BlockScreen(
    state: BlockUiState,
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
            text = state.title,
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center,
        )

        Text(
            text = state.summary,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 16.dp),
        )

        Text(
            text = state.footnote,
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 24.dp),
        )

        if (state.canAsk) {
            Button(
                onClick = onAsk,
                enabled = state.askState == null,
                modifier = Modifier.padding(top = 32.dp),
            ) {
                Text("Ask for $REQUEST_MINUTES more minutes")
            }
            if (state.askState != null) {
                Text(
                    text = state.askState,
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
        }

        Button(
            onClick = onClose,
            modifier = Modifier.padding(top = if (state.canAsk) 16.dp else 32.dp),
        ) {
            Text("Close")
        }
    }
}
