package com.jeffers.phonediary.guard

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.R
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
 * time was allowed, and offers a way to ask a parent — plus a way to leave. A child
 * who understands why an app closed is being told the truth; a child who sees a
 * silent crash is being lied to, and will learn to work around it.
 *
 * The limits shown come from the verified policy on this device, so what the
 * screen claims is what the device actually enforced.
 *
 * What it says is a [BlockUiState]: the activity owns the facts, the state owns the
 * sentences. That split is why the composable takes two arguments instead of nine,
 * and why the words can be tested without a device.
 */
class BlockActivity : ComponentActivity() {
    // One value, not five fields: the guard's facts for this block, the chip the child
    // chose and the ask's own progress all describe the same block, so a new block
    // replaces them together. See BlockSession.nextBlock — the earlier split left the
    // reused activity quoting the first block's figures and its "already asked" line.
    private var session by mutableStateOf(BlockSession())

    private var lastCheckAt = 0L

    /**
     * The block an intent describes, and nothing else.
     *
     * Every extra defaults to "nothing was carried" rather than to the previous block's
     * value. The guard always writes all of them, so a missing one means a caller this
     * screen does not know — and inheriting the last app's usage would put a true-looking
     * number about a different app in front of the child.
     */
    private fun readBlock(intent: Intent): BlockRequest =
        BlockRequest(
            packageName = intent.getStringExtra(EXTRA_PACKAGE).orEmpty(),
            budgetSeconds = intent.getIntExtra(EXTRA_BUDGET_SECONDS, 0),
            usedSeconds = intent.getIntExtra(EXTRA_USED_SECONDS, 0),
            paused = intent.getBooleanExtra(EXTRA_PAUSED, false),
            grantedSeconds = intent.getIntExtra(EXTRA_GRANTED_SECONDS, 0),
            pausedUntilMillis = intent.getLongExtra(EXTRA_PAUSED_UNTIL, 0L),
        )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        session = session.nextBlock(readBlock(intent))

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
            val askedFor = session.request.packageName
            if (askedFor.isBlank()) return
            // The chip the child tapped is the note the parent reads. Resolved at the tap
            // so the words are the ones on screen, in the phone's own language.
            val note = session.reason?.let { BlockRequestReasons.noteFor(getString(it)) }
            session = session.asking(getString(R.string.block_ask_asking))
            lifecycleScope.launch {
                val result =
                    withContext(Dispatchers.IO) {
                        runCatching {
                            val store = DeviceStore(applicationContext)
                            val enrollment = store.load() ?: error("not paired")
                            val api = PhoneDiaryApi(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY)
                            api.restoreSession(enrollment.toSession())
                            api.requestTime(askedFor, REQUEST_MINUTES, note)
                        }
                    }
                // A second block may have arrived while this one was in flight. Its screen
                // owns the answer; the block the child has left must not write on it.
                if (session.request.packageName != askedFor) return@launch
                session =
                    result.fold(
                        onSuccess = { session.asked(getString(R.string.block_ask_sent)) },
                        onFailure = { error -> session.failed(error) },
                    )
            }
        }

        fun onScreenEvent(event: BlockUiEvent) {
            when (event) {
                is BlockUiEvent.ChooseReason -> session = session.withReason(event.reason)
                // The status decides, not the tap: while a request is in flight or waiting
                // the family would refuse a second one, and the button is drawn disabled.
                BlockUiEvent.Ask -> if (session.status.canAsk) askForMore()
                BlockUiEvent.Close -> goHome()
            }
        }

        setContent {
            PhoneDiaryTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    BlockScreen(
                        state =
                            blockUiState(
                                session = session,
                                appLabel = labelFor(packageManager, session.request.packageName),
                                enrolled = enrolled,
                            ),
                        onEvent = ::onScreenEvent,
                    )
                }
            }
        }
    }

    /**
     * The activity is singleInstance with CLEAR_TOP, so a second block reuses
     * this instance instead of creating one. Without resetting, the chip and the
     * sentence under the button would follow the child to the next app, and the
     * ask button would stay disabled after a first ask.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // One assignment, so no part of the previous block can survive the reset: the
        // counters, the chip and the answer all belong to the block that is gone.
        session = session.nextBlock(readBlock(intent))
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
        val pkg = session.request.packageName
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

/**
 * The screen itself: one value in, one event out.
 *
 * Two parameters, because everything it draws was already decided by [BlockUiState] — the
 * v7 plan's ceiling is four, and a screen that takes nine arguments is a screen whose call
 * site can silently pass the wrong one.
 *
 * The column scrolls. Five chips wrap to three rows at 200% font scale, and a Close button
 * pushed off the bottom of a blocking screen is a child trapped in an app that will not
 * close.
 */
@Composable
private fun BlockScreen(
    state: BlockUiState,
    onEvent: (BlockUiEvent) -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 32.dp),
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
            Text(
                text = stringResource(R.string.block_reason_label),
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 24.dp),
            )

            // FlowRow, not a Row: at 200% font scale the five labels cannot share one line
            // on any phone, and a clipped chip is a reason the child cannot give.
            FlowRow(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (reason in state.reasons) {
                    val selected = state.selectedReason == reason
                    FilterChip(
                        selected = selected,
                        onClick = { onEvent(BlockUiEvent.ChooseReason(if (selected) null else reason)) },
                        label = { Text(stringResource(reason)) },
                        // Once the request is in flight or already waiting, the reason is in
                        // the family's hands; letting a chip move would promise a change
                        // nothing will deliver.
                        enabled = state.askEnabled,
                        // A chip's Material height is 32dp; a child's thumb needs the
                        // 48dp floor the plan asks for, applied to the control itself.
                        modifier = Modifier.heightIn(min = 48.dp),
                    )
                }
            }

            Button(
                onClick = { onEvent(BlockUiEvent.Ask) },
                enabled = state.askEnabled,
                modifier =
                    Modifier
                        .padding(top = 16.dp)
                        .heightIn(min = 48.dp),
            ) {
                Text(stringResource(R.string.block_ask_button, REQUEST_MINUTES))
            }

            // The status's own sentence: "Asking…", "Asked…", or the classified failure
            // that says the limit still applies and names the one action that helps. It is
            // a polite live region because the child pressed a button and is waiting for an
            // answer: a sentence that appears silently might as well not appear.
            state.askSentence?.let { sentence ->
                Text(
                    text = sentence,
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                    modifier =
                        Modifier
                            .padding(top = 12.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }

        Button(
            onClick = { onEvent(BlockUiEvent.Close) },
            modifier =
                Modifier
                    .padding(top = if (state.canAsk) 16.dp else 32.dp)
                    .heightIn(min = 48.dp),
        ) {
            Text("Close")
        }
    }
}

/**
 * The app's own name, as the launcher shows it. A package id is not a word a child uses.
 *
 * File-level rather than a method because the activity sits at its detekt function ceiling,
 * and this needs nothing from it beyond the package manager it is handed.
 */
private fun labelFor(
    packageManager: PackageManager,
    packageName: String,
): String =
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
