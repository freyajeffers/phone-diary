package com.jeffers.phonediary.guard

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.annotation.VisibleForTesting
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.DiaryEnvironment
import com.jeffers.phonediary.data.OverrideStore
import com.jeffers.phonediary.data.PauseScope
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.data.latestTimeRequestState
import com.jeffers.phonediary.security.SecureWindow
import com.jeffers.phonediary.ui.AppSurface
import com.jeffers.phonediary.ui.PhoneDiaryTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZonedDateTime

/** A parent's answer is worth a check, not a poll: the screen is reopened constantly. */
private const val CHECK_INTERVAL_MS = 60_000L

/** Minimum gap between manual approval refreshes so repeated taps cannot flood the network. */
private const val MANUAL_CHECK_COOLDOWN_MS = 5_000L

/** How often the screen asks whether the answer has arrived, without touching the network. */
private const val RECHECK_INTERVAL_MS = 20_000L

/** One calm beat after a parent says yes, so the child sees why the screen closed. */
private const val APPROVED_DISMISS_DELAY_MS = 1_200L

/**
 * The block screen.
 *
 * Deliberately not punitive and not mysterious: it names the app, says why it closed, and
 * offers a way to ask a parent — plus a way to leave. A child who understands why an app
 * closed is being told the truth; a child who sees a silent crash is being lied to, and
 * will learn to work around it.
 *
 * The facts shown come from the verified policy on this device and from the guard's own
 * classification of the block ([BlockCause]), so what the screen claims is what the device
 * actually enforced. What it says is a [BlockScreenState]: the activity owns the facts, the
 * state owns the sentences. That split is why the composable takes four arguments instead
 * of nine, and why the words can be tested without a device.
 */
class BlockActivity : ComponentActivity() {
    // One value, not five fields: the guard's facts, the cause, the app's name, the chip the
    // child chose and the ask's own progress all describe the same block, so a new block
    // replaces them together. See BlockScreenState.forBlock — the earlier split left the
    // reused activity quoting the first block's figures and its "already asked" line.
    private var state by mutableStateOf(BlockScreenState())

    /**
     * The offline parent code, if a parent has one. A property rather than a local in
     * `onCreate` so a second block on this reused instance keeps whatever was typed and,
     * more importantly, keeps the same lockout counters the store has.
     */
    private val breakGlass by lazy {
        BreakGlassEntry(this, lifecycleScope) { finish() }
    }

    private var lastCheckAt = 0L

    private var lastManualCheckAt = 0L

    /** Bumped on every block and every ask, so a stale answer cannot write over a new screen. */
    private var requestGeneration = 0L

    private var askJob: Job? = null

    /**
     * The pairing read behind the screen's "may I ask" answer.
     *
     * Production reads the paired record from [DeviceStore]. A test sets this to drive the
     * screen's ask UI without a paired device; it is null in production and stays null there.
     */
    @VisibleForTesting
    var pairedOverride: Boolean? = null

    /**
     * The network edge of one ask: name the app, ask for N minutes, carry the child's note.
     *
     * Production calls the family's API after restoring the session. A test replaces it so
     * the Activity's own status transitions run without a network — the states, the stale
     * answer guard and the reset in `onNewIntent` are the real code, only this I/O is faked.
     */
    @VisibleForTesting
    var askRequest: (suspend (String, Int, String?) -> Result<Unit>)? = null

    /**
     * The screen's current state, for a test that drives the Activity without a Compose
     * rule. Production never reads it.
     */
    @VisibleForTesting
    val currentState: BlockScreenState get() = state

    /** The primary button's action, for a test that has no Compose rule to tap it. */
    @VisibleForTesting
    fun submitAskForTest() = requestMoreTime()

    /** Wall-clock source, replaceable in tests to exercise cooldowns without sleeping. */
    @VisibleForTesting
    var clock: () -> Long = System::currentTimeMillis

    /** Sync hook, replaceable in tests to verify manual approval refresh without a network. */
    @VisibleForTesting
    var syncRunner: (suspend () -> Unit)? = null

    /** Verdict hook, replaceable in tests to return pending/denied/expired without a network. */
    @VisibleForTesting
    var verdictFetcher: (suspend (String) -> String?)? = null

    /** Duration chip selection, for a test that drives the Activity without a Compose rule. */
    @VisibleForTesting
    fun selectMinutesForTest(minutes: Int) {
        if (state.request.canSubmit) state = state.withMinutes(minutes)
    }

    /** Manual refresh button action, for a test that drives the Activity without a Compose rule. */
    @VisibleForTesting
    fun checkApprovalForTest() {
        lifecycleScope.launch { checkAndMaybeFinish(force = true) }
    }

    /**
     * The block an intent describes, and nothing else.
     *
     * Every extra defaults to "nothing was carried" rather than to the previous block's
     * value. The guard writes all of them, so a missing one means a caller this screen does
     * not know — and inheriting the last app's usage would put a true-looking number about a
     * different app in front of the child.
     *
     * The window end falls back once: an intent from before this card carries only the
     * pause's own deadline, and an old caller that carries neither still gets the pause's
     * real end from the store rather than "for now".
     */
    private fun readBlock(intent: Intent): BlockRequest {
        val budgetSeconds = intent.getIntExtra(EXTRA_BUDGET_SECONDS, 0)
        val paused = intent.getBooleanExtra(EXTRA_PAUSED, false)
        val cause = BlockCause.resolve(intent.getStringExtra(EXTRA_BLOCK_CAUSE), paused, budgetSeconds)
        val carried = intent.getLongExtra(EXTRA_WINDOW_END_MILLIS, 0L)
        val legacyPauseEnd = if (paused) intent.getLongExtra(EXTRA_PAUSED_UNTIL, 0L) else 0L
        val windowEnd =
            when {
                carried > 0L -> carried
                legacyPauseEnd > 0L -> legacyPauseEnd
                cause == BlockCause.PARENT_PAUSE -> PauseStore(applicationContext).activeDeadline()?.untilWall ?: 0L
                else -> 0L
            }
        return BlockRequest(
            packageName = intent.getStringExtra(EXTRA_PACKAGE).orEmpty(),
            budgetSeconds = budgetSeconds,
            usedSeconds = intent.getIntExtra(EXTRA_USED_SECONDS, 0),
            grantedSeconds = intent.getIntExtra(EXTRA_GRANTED_SECONDS, 0),
            cause = cause,
            windowEndMillis = windowEnd,
        )
    }

    /**
     * Whether this phone is paired, read for the block being drawn.
     *
     * A singleInstance activity is reused for the next app, and a rebuilt activity starts
     * with no memory of the last one: the answer must come from the record, not from a
     * field the previous block left behind.
     */
    private fun isPaired(): Boolean = pairedOverride ?: (DeviceStore(this).load() != null)

    /** Draw one block, replacing every part of the last one in a single assignment. */
    private fun showBlock(request: BlockRequest) {
        state = state.forBlock(request, appLabelFor(packageManager, request.packageName), isPaired())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // This screen can show a break-glass code being typed, so it is FLAG_SECURE as well
        // as touch-filtered: a code in the recents thumbnail is a code someone else can read.
        SecureWindow.apply(this, secure = true)

        showBlock(readBlock(intent))

        // Back is the same dismissal as Close: leave the blocked app for the launcher. A
        // silent finish would drop back to the app that is blocked, which re-blocks and
        // leaves the child where she started without the Close path's home.
        onBackPressedDispatcher.addCallback(
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = goHome()
            },
        )

        // Re-check while she waits, not only when she comes back to the screen.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    delay(RECHECK_INTERVAL_MS)
                    checkAndMaybeFinish()
                }
            }
        }

        setContent {
            PhoneDiaryTheme {
                // The same window as the app's own screen: edge to edge, clear of the status
                // bar and the gesture area, and a 600dp column in the middle of a tablet
                // rather than one sentence stretched across it. Blocking is still the whole
                // screen — the paper fills the window, only the words are capped.
                AppSurface {
                    // The block screen keeps its own column and scrolling; the footer is a
                    // sibling so the four-parameter ceiling on BlockScreen does not move.
                    Column(modifier = Modifier.fillMaxSize()) {
                        Box(modifier = Modifier.weight(1f)) {
                            BlockScreen(
                                state = state,
                                actions =
                                    BlockScreenActions(
                                        onSelectReason = { reason ->
                                            if (state.request.canSubmit) state = state.withReason(reason)
                                        },
                                        onSelectMinutes = { minutes ->
                                            if (state.request.canSubmit) state = state.withMinutes(minutes)
                                        },
                                        onAsk = { requestMoreTime() },
                                        onCheckApproval = {
                                            lifecycleScope.launch { checkAndMaybeFinish(force = true) }
                                        },
                                        onClose = { goHome() },
                                    ),
                            )
                        }
                        BreakGlassFooter(entry = breakGlass) { breakGlass.redeem(state.packageName) }
                    }
                }
            }
        }
    }

    /**
     * The ask the primary button starts.
     *
     * Read at the tap, not at onCreate: this activity is reused for a second block, and the
     * request has to name the app on screen now — not the one that happened to open the
     * screen first. The chip the child tapped is the note the parent reads, resolved at the
     * tap so the words are the ones on screen, in the phone's own language.
     */
    private fun requestMoreTime() {
        val askedFor = state.packageName
        if (!state.request.canSubmit || askedFor.isBlank()) return
        val minutes = state.request.selectedMinutes
        val note = state.request.selectedReason?.let { BlockRequestReasons.noteFor(getString(it)) }
        val generation = ++requestGeneration
        state = state.withStatus(AskStatus.Sending.forMinutes(minutes))
        askJob?.cancel()
        askJob =
            lifecycleScope.launch {
                // The transport is the only edge a test replaces; the staleness rule and the
                // status mapping are the ones production runs.
                val send: suspend (String, Int, String?) -> Result<Unit> = askRequest ?: ::sendTimeRequest
                val result = runAsk(send, askedFor, minutes, note)
                state = applyAskResult(state, generation, requestGeneration, askedFor, result)
            }
    }

    /**
     * Runs one ask and turns any transport failure into a failed ask.
     *
     * The transport is the family's API in production and a test double otherwise, and either
     * can fail in ways a caller cannot enumerate. The one thing that must not become a failed
     * ask is a cancellation, so it is rethrown before the broad catch; every other failure is
     * a child-visible failure, not a crash. Suppressing the generic-catch rule is deliberate
     * and scoped to this function.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun runAsk(
        send: suspend (String, Int, String?) -> Result<Unit>,
        packageName: String,
        minutes: Int,
        note: String?,
    ): Result<Unit> =
        try {
            withContext(Dispatchers.IO) { send(packageName, minutes, note) }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            Result.failure(failure)
        }

    /**
     * The one place an ask's answer becomes the screen's state.
     *
     * A second block may have arrived while the request was in flight, and the same app may
     * have been asked again after a failure. An answer that belongs to a block that is no
     * longer on screen must not rewrite the current interstitial — the child would see the
     * previous app's "Sent" on this app's screen. Returning [state] unchanged is the whole
     * guard, so it has one shape and one test.
     */
    private fun applyAskResult(
        state: BlockScreenState,
        generation: Long,
        currentGeneration: Long,
        askedFor: String,
        result: Result<Unit>,
    ): BlockScreenState {
        if (generation != currentGeneration || state.packageName != askedFor) return state
        return state.withStatus(AskStatus.fromResult(result))
    }

    /**
     * The activity is singleInstance with CLEAR_TOP, so a second block reuses this instance
     * instead of creating one. Without resetting, the chip and the sentence under the button
     * would follow the child to the next app, and the ask button would stay disabled after a
     * first ask; without cancelling the job, the first app's answer could land on the second
     * app's screen.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        askJob?.cancel()
        askJob = null
        lastManualCheckAt = 0L
        requestGeneration++
        // The recheck throttle belongs to the block that just ended; a new intent must be
        // checked immediately instead of inheriting its timer window.
        lastCheckAt = 0L
        showBlock(readBlock(intent))
    }

    override fun onResume() {
        super.onResume()
        // The service uses this to tell "our screen is up for this app" from "the app is up".
        // The package is part of the answer: a split screen can hold two managed apps, and a
        // block screen standing in for one of them must not suspend enforcement of the other.
        BlockState.opened(state.packageName)

        // Ask the family whether this is still true, and keep asking while she waits.
        lifecycleScope.launch { checkAndMaybeFinish() }
    }

    /**
     * Whether the cause that opened this screen is still in force.
     *
     * The question is cause-shaped, not limit-shaped: a pause ends, a bedtime window
     * closes, a rule can be lifted, and an always-blocked app never stops being blocked.
     * Reading it through the budget alone left a paused phone sitting on this screen after
     * a parent had resumed it, and released an app whose rule was set to zero seconds.
     */
    private fun stillBlocked(
        pkg: String,
        cause: BlockCause,
    ): Boolean =
        runCatching {
            val store = PolicyStore(applicationContext)
            val rules = store.rules()
            when (cause) {
                BlockCause.PARENT_PAUSE -> {
                    // The same two sets the guard used to decide to block, resolved the same
                    // way. They used to be `emptySet()` here, which meant the guard exempted a
                    // phone call and this screen did not: a pause that covered every app left
                    // the block screen standing over the in-call UI, because the screen is
                    // what the child can see (R12-A1-07).
                    val exemptions = GuardExemptions.resolve(applicationContext)
                    PauseStore(applicationContext).activeDeadline() != null &&
                        PauseScope.shouldBlock(
                            pkg,
                            store.pauseScope(),
                            rules.keys,
                            exemptions.packages,
                            exemptions.dialers,
                        )
                }
                BlockCause.BEDTIME_DOWNTIME ->
                    BlockCause.bedtimeEndMillis(ZonedDateTime.now(), store.bedtimeWindow()) != null
                BlockCause.ALWAYS_BLOCKED, BlockCause.DAILY_LIMIT -> {
                    // A parent's temporary override lifts the block while the window is open,
                    // including on an always-blocked app.
                    if (OverrideStore(applicationContext).active(pkg)) return@runCatching false
                    // A policy that cannot be read is not a policy that lifted the limit:
                    // staying blocked is the answer that cannot be wrong about the child's
                    // safety, and the screen still offers a parent and Close.
                    if (store.load() == null) return@runCatching true
                    // A removed rule is a lifted limit — the parent took the app off the
                    // list, and leaving the screen up would be the limit outliving its rule.
                    val limitSeconds = rules[pkg] ?: return@runCatching false
                    val bonuses = BonusStore(applicationContext)
                    BlockReleasePolicy.shouldRemainBlockedForLimit(
                        paused = false,
                        usedSeconds = UsageLedger(applicationContext).secondsToday(pkg),
                        limitSeconds = limitSeconds,
                        bonusMinutes = bonuses.bonusToday(pkg),
                        floorSeconds = bonuses.floorToday(pkg),
                    )
                }
            }
        }.getOrDefault(true)

    /**
     * A parent's "give 15 minutes" has to reach a child who is sitting on this screen.
     *
     * The block screen is a different activity, so the app's own foreground sync never ran
     * while it was up: the grant sat queued and the child was told to ask for help that
     * could not arrive until she happened to reopen the app. The background sync is throttled
     * to [CHECK_INTERVAL_MS]; a manual tap passes `force = true` to bypass that gate with a
     * shorter [MANUAL_CHECK_COOLDOWN_MS] cooldown and an overlapping-tap guard.
     *
     * The same beat carries the ask's answer. A denial produces no command at all, so the
     * only way a child learns that a parent said no — instead of watching "Sent" forever —
     * is to read the request row the device is allowed to see.
     */
    private suspend fun checkAndMaybeFinish(force: Boolean = false) {
        val pkg = state.packageName
        if (pkg.isBlank()) return
        val generation = requestGeneration
        val now = clock()
        if (force) {
            if (state.request.isCheckingApproval || now - lastManualCheckAt < MANUAL_CHECK_COOLDOWN_MS) return
            lastManualCheckAt = now
            state = state.withCheckingApproval(true)
        }
        try {
            if (force || now - lastCheckAt >= CHECK_INTERVAL_MS) {
                lastCheckAt = now
                syncAndCheckVerdict(pkg, generation)
            }
            // Deciding reads the policy file and the usage ledger, and releasing the app is a
            // binder call into the platform. All of it is I/O: none of it may hold the frame a
            // child is staring at, which is what happened when the unsuspend ran on Main.
            val cause = state.cause
            val released =
                withContext(Dispatchers.IO) {
                    val blocked = stillBlocked(pkg, cause)
                    if (!blocked) DeviceOwner.unsuspend(applicationContext, setOf(pkg))
                    !blocked
                }
            if (!isCurrentRequest(generation, pkg) || !released) return
            if (state.request.status is AskStatus.Sent) {
                state =
                    state.withStatus(
                        AskStatus.Approved("A parent added more time. Returning to ${state.appLabel}…"),
                    )
                delay(APPROVED_DISMISS_DELAY_MS)
            }
            if (isCurrentRequest(generation, pkg)) finish()
        } finally {
            if (force && isCurrentRequest(generation, pkg)) {
                state = state.withCheckingApproval(false)
            }
        }
    }

    private fun isCurrentRequest(
        generation: Long,
        pkg: String,
    ): Boolean = requestGeneration == generation && state.packageName == pkg

    private suspend fun syncAndCheckVerdict(
        pkg: String,
        generation: Long,
    ) {
        val runSync: suspend () -> Unit = syncRunner ?: { Syncs.runNow(applicationContext) }
        withContext(Dispatchers.IO) { runCatching { runSync() } }
        if (!isCurrentRequest(generation, pkg) || state.request.status !is AskStatus.Sent) return
        val verdict =
            withContext(Dispatchers.IO) {
                runCatching {
                    verdictFetcher?.invoke(pkg) ?: fetchLatestVerdict(pkg)
                }.getOrNull()
            }
        // "expired" is the same news as "denied" from the child's side: nobody
        // added time. Approval needs no branch here — the grant itself is what
        // releases the app, and the release path below says so.
        if (isCurrentRequest(generation, pkg) && (verdict == "denied" || verdict == "expired")) {
            state = state.withStatus(AskStatus.Denied())
        }
    }

    private fun fetchLatestVerdict(pkg: String): String? {
        val store = DeviceStore(applicationContext)
        val enrollment = store.load() ?: error("not paired")
        val api = PhoneDiaryApi(DiaryEnvironment.supabaseUrl, DiaryEnvironment.supabaseAnonKey)
        api.restoreSession(enrollment.toSession())
        api.persistSessionTo(store)
        return api.latestTimeRequestState(pkg)
    }

    override fun onPause() {
        super.onPause()
        BlockState.closed()
    }

    override fun onDestroy() {
        askJob?.cancel()
        super.onDestroy()
        BlockState.closed()
    }

    /**
     * The real ask: restore the paired session, persist any renewal, and ask the family for
     * time. The caller runs it on I/O; [askRequest] points here in production, so the tap
     * handler stays about lifecycle and the generation guard.
     */
    private suspend fun sendTimeRequest(
        packageName: String,
        minutes: Int,
        note: String?,
    ): Result<Unit> {
        val store = DeviceStore(applicationContext)
        val enrollment = store.load() ?: error("not paired")
        val api = PhoneDiaryApi(DiaryEnvironment.supabaseUrl, DiaryEnvironment.supabaseAnonKey)
        api.restoreSession(enrollment.toSession())
        api.persistSessionTo(store)
        api.requestTime(packageName, minutes, note)
        return Result.success(Unit)
    }

    private fun goHome() {
        val home =
            Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivity(home) }
        finishAndRemoveTask()
    }

    companion object {
        const val EXTRA_PACKAGE = "package"
        const val EXTRA_BUDGET_SECONDS = "budget_seconds"
        const val EXTRA_USED_SECONDS = "used_seconds"
        const val EXTRA_GRANTED_SECONDS = "granted_seconds"
        const val EXTRA_PAUSED = "paused"

        /** The guard's own classification: `daily_limit`, `bedtime_downtime`, … */
        const val EXTRA_BLOCK_CAUSE = "block_cause"

        /** When the pause or the bedtime window ends, so the screen can name the hour. */
        const val EXTRA_WINDOW_END_MILLIS = "window_end_millis"

        /** The pause's own deadline, kept for callers written before [EXTRA_WINDOW_END_MILLIS]. */
        const val EXTRA_PAUSED_UNTIL = "paused_until"
    }
}
