package com.jeffers.phonediary.guard

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import com.jeffers.phonediary.data.BlockDebounce
import com.jeffers.phonediary.data.CaptureBlocklist
import com.jeffers.phonediary.data.CapturePolicy
import com.jeffers.phonediary.data.CollectionGate
import com.jeffers.phonediary.data.CollectionGateStore
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.EventStore
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.OverrideStore
import com.jeffers.phonediary.data.PauseScope
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.data.ScreenSchematicStore
import com.jeffers.phonediary.data.UsageCollector
import com.jeffers.phonediary.limits.AccessibilitySettingsObserver
import com.jeffers.phonediary.limits.AccessibilitySettingsRegistration
import com.jeffers.phonediary.limits.AndroidContentObserverRegistrar
import com.jeffers.phonediary.limits.LimitsWatchdog
import com.jeffers.phonediary.screen.ScreenText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import pd.screen_snapshot.v1.CaptureEnv
import pd.screen_snapshot.v1.MAX_SNAPSHOT_BYTES
import pd.screen_snapshot.v1.capture
import pd.screen_snapshot.v1.fromAccessibility
import java.security.MessageDigest
import java.time.Instant
import java.time.ZonedDateTime
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Applies the verified policy to what is actually on screen.
 *
 * Privacy posture: window content retrieval is enabled only because screen-text
 * collection is an explicit, policy-gated feature. The service captures no text
 * by default; when a family policy enables it, captures are bounded, skip blocked
 * apps and password fields, and are retained through the same auditable ingest path.
 * No audio/video, arbitrary app database, or hidden capture is performed.
 *
 * Enforcement is local and immediate because it has to be: a budget must be
 * applied the moment an app opens, and a sync is at best fifteen minutes away.
 * The ledger here is the authority for "used today".
 *
 * Two races are handled explicitly, because both happen in practice:
 *  - an app's own launch sequence can start another activity *after* the block
 *    screen appears, putting the app back on top. So a repeat window change for
 *    a managed package re-checks whether the block screen is still showing.
 *  - time must stop accruing while the block screen is up, or a child who
 *    leaves the screen open keeps "using" the app.
 *
 * A third assumption had to go with multi-window: that the focused package is the only app
 * on screen. Split screen, freeform windows and a foldable's two panes keep a second managed
 * app visible and usable while something else has focus, so [SidePanes] accrues and
 * enforces the panes [VisibleWindows] reports beside the focused one. Without it, "put the
 * video in one half" is a free pass on a limit — Android offers that from the recent-apps
 * button, and the model this service was written against could not see it.
 */
@Suppress("LargeClass", "TooManyFunctions")
class AppGuardService : AccessibilityService() {
    private lateinit var policy: PolicyStore
    private lateinit var ledger: UsageLedger

    /** Last time each package's block was written to the diary. */
    private val lastLimitEventAt = mutableMapOf<String, Long>()
    private lateinit var collector: UsageCollector
    private lateinit var bonuses: BonusStore
    private lateinit var pauses: PauseStore

    @Volatile private var currentPackage: String? = null
    private var currentWindow: UsageWindow? = null

    /** Latest immutable window snapshot captured on the main looper for [sidePanes]. */
    private var pendingWindowSnapshot: List<GuardWindow> = emptyList()

    /**
     * Dedicated single-threaded executor that serializes all mutable guard state
     * (`currentPackage`, `currentWindow`, `sidePanes`, `lastForegroundAt`, `lastLimitEventAt`,
     * `blockDebounce`) and performs all SQLCipher/disk I/O off the Android main looper.
     */
    private val guardExecutor: ExecutorService =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, GUARD_WORKER_THREAD_NAME).apply { isDaemon = true }
        }

    /**
     * The panes beside the focused window — the other half of a split screen, a freeform
     * window, a second display, or the pane a folded phone is not using. The bookkeeping
     * lives in [SidePanes]; this service supplies the screen, the ledger, the diary and the
     * block screen.
     */
    private val sidePanes by lazy {
        SidePanes(
            onScreen = { VisibleWindows.beside(pendingWindowSnapshot, currentPackage, exemptPackages) },
            onOpened = { pkg -> recordForeground(pkg) },
            onAccrue = { pkg, window, emitEvent -> flush(pkg, window, emitEvent) },
            onEnforce = { pkg -> enforce(pkg, allowWhileShowing = false) },
        )
    }

    /**
     * Swallows one app's relaunch burst, per app.
     *
     * This was a single scalar: any block within the window was dropped, so a child whose
     * budget ran out in one app, and then in a second one 1.2 seconds later, got a block
     * screen for the first app and nothing for the second — a bypass that needs nothing more
     * than opening two apps (R12-A1-07). [BlockDebounce] owns the rule so it can be tested
     * without a device.
     */
    private val blockDebounce = BlockDebounce()
    private var lastSeedAtMillis: Long = 0

    /** Last time the panes were re-read after a window-list or content change. */
    private var lastPaneSweepAtMillis: Long = 0

    /** Last foreground event per package, to keep the queue readable. */
    private val lastForegroundAt = mutableMapOf<String, Long>()

    private val lastCaptureAt = mutableMapOf<String, Long>()
    private val powerManager: PowerManager? by lazy { getSystemService(PowerManager::class.java) }
    private val keyguardManager: KeyguardManager? by lazy { getSystemService(KeyguardManager::class.java) }
    private val lastCaptureHash = mutableMapOf<String, String>()
    private var lastPersistedScreenHash: String? = null
    private val captureExecutor: ExecutorService =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "pd-screen-capture").apply { isDaemon = true }
        }

    private val screenCaptureTick =
        object : Runnable {
            override fun run() {
                dispatchGuard {
                    val pkg = currentPackage ?: return@dispatchGuard
                    captureScreenText(pkg, null)
                    scheduleScreenCaptureTick(pkg)
                }
            }
        }

    private val events by lazy {
        com.jeffers.phonediary.data
            .EventStore(applicationContext)
    }

    private val capturePolicy by lazy {
        CaptureBlocklist(applicationContext)
    }

    /** Launcher, system UI, keyboards, and this app: never paused, never budgeted. */
    private var exemptPackages: Set<String> = emptySet()

    /**
     * The dialer, everything that answers `ACTION_DIAL`, and the in-call screen this device
     * actually has. Resolved once at connect for the same reason as [exemptPackages]: the
     * package manager does not change while the service runs, and asking it on every window
     * change would be wasteful. Reconnecting the service (any accessibility toggle, a reboot)
     * re-resolves it, which is when a changed default dialer would land.
     */
    private var dialerPackages: Set<String> = emptySet()

    private val screenReceiver =
        ScreenStateReceiver { action ->
            dispatchGuard {
                if (!this::policy.isInitialized) return@dispatchGuard
                when (action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        tickHandler.removeCallbacks(screenCaptureTick)
                        endCurrent()
                        sidePanes.closeAll()
                        scheduleBudgetTick()
                    }
                    Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT ->
                        currentPackage?.let(::scheduleScreenCaptureTick)
                }
            }
        }

    private var screenReceiverRegistered = false

    private val accessibilitySettingsObserver by lazy {
        AccessibilitySettingsObserver(Handler(Looper.getMainLooper())) {
            dispatchGuard {
                runCatching { LimitsWatchdog.refresh(applicationContext) }
                    .onFailure { error -> Log.w(TAG, "could not refresh after Accessibility setting change", error) }
            }
        }
    }

    private val accessibilitySettingsRegistration by lazy {
        AccessibilitySettingsRegistration(
            AndroidContentObserverRegistrar(contentResolver),
            accessibilitySettingsObserver,
        )
    }

    private var accessibilitySettingsObserverRegistered = false

    /**
     * A child staying in one app never produces another window event, so an
     * event-only guard cannot stop at the budget: it stops whenever the app
     * next changes window, which may be never. This tick flushes the interval
     * and re-checks the limit while the same app is still on screen.
     */
    private val tickHandler = Handler(Looper.getMainLooper())

    /** Re-check after Home/PiP/Bubble transitions settle in the window manager. */
    private val delayedPaneRecheck =
        Runnable {
            val snapshot = snapshotWindowsOnMain()
            val now = SystemClock.elapsedRealtime()
            dispatchGuard {
                if (!this::policy.isInitialized) return@dispatchGuard
                reconcileSidePanes(snapshot, currentPackage, now, emitEndedEvents = true)
            }
        }

    private val budgetTick =
        object : Runnable {
            override fun run() {
                val snapshot = snapshotWindowsOnMain()
                val now = SystemClock.elapsedRealtime()
                dispatchGuard {
                    if (!this@AppGuardService::policy.isInitialized) return@dispatchGuard
                    var nextDelayMillis = BudgetTick.MAX_DELAY_MILLIS
                    try {
                        // Retries a registration that was refused for a missing permission; a no-op
                        // once both observers are live, so this does not start threads per tick.
                        CommsObservers.start(applicationContext)
                        // Usage access is an AppOps permission, not a Secure setting. The bounded
                        // watchdog tick is its change detector; the two Secure settings above wake
                        // this same reconciliation immediately for Accessibility and notifications.
                        runCatching { LimitsWatchdog.refresh(applicationContext) }
                            .onFailure { error -> Log.w(TAG, "could not refresh access state", error) }
                        currentPackage?.let { pkg ->
                            // Accrue the interval, but do not emit an "app ended"
                            // event every minute: that would flood the diary with
                            // rows for an app that never left the screen.
                            flushCurrent(emitEvent = false)
                            enforce(pkg, allowWhileShowing = true)
                            nextDelayMillis = nextBudgetTickDelay(pkg)
                        }
                        // The same steps for the panes beside the focused one: accrue without
                        // writing a row, re-check the limit, and let a pane's own deadline wake
                        // the tick if it is sooner than the focused app's.
                        reconcileSidePanes(snapshot, currentPackage, now, emitEndedEvents = false)
                        sidePanes.soonestDeadline(::nextBudgetTickDelay)?.let { sideDelay ->
                            nextDelayMillis = minOf(nextDelayMillis, sideDelay)
                        }
                    } finally {
                        scheduleBudgetTick(nextDelayMillis)
                    }
                }
            }
        }

    /**
     * Whether a home app could be identified at all. If it could not, `scope: all`
     * degrades to `managed` — a pause must never be able to leave someone with
     * nothing to go back to.
     */
    private var homeResolved: Boolean = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        policy = PolicyStore(applicationContext)
        ledger = UsageLedger(applicationContext)
        collector = UsageCollector(applicationContext)
        bonuses = BonusStore(applicationContext)
        pauses = PauseStore(applicationContext)
        resolveExemptions()
        registerScreenReceiver()
        registerAccessibilitySettingsObserver()
        scheduleBudgetTick()
        tickHandler.post(screenCaptureTick)
        dispatchGuard {
            // R7-06: SMS/call-log changes are captured as they land instead of waiting for the
            // next sync window; the host checks permission, policy, consent and emergency stop.
            CommsObservers.start(applicationContext)
            Log.i(
                TAG,
                "guard connected; managed=${policy.rules().keys} homeResolved=$homeResolved " +
                    "exempt=$exemptPackages dialers=$dialerPackages",
            )
            seedFromPlatformStats(force = true)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val type = event?.eventType ?: return
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            // A pane appears or vanishes without the app in front changing: dragging one in
            // from the recent-apps button is a window-list change, and a video that stops is
            // a content change. Neither reached the panes before this card, so the second
            // half of a split screen could run a full tick — up to a minute — past its limit.
            // Content changes arrive in bursts while anything scrolls, so they are swept on a
            // bounded beat; a window-list change is acted on as it arrives, because a pane
            // that just disappeared is a session that has really ended.
            val isWindowListChange = type == AccessibilityEvent.TYPE_WINDOWS_CHANGED
            if (isWindowListChange || type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
                val now = SystemClock.elapsedRealtime()
                if (isWindowListChange || now - lastPaneSweepAtMillis >= PANE_SWEEP_INTERVAL_MILLIS) {
                    lastPaneSweepAtMillis = now
                    val snapshot = snapshotWindowsOnMain()
                    dispatchGuard {
                        if (!this::policy.isInitialized) return@dispatchGuard
                        reconcileSidePanes(snapshot, currentPackage, now, emitEndedEvents = isWindowListChange)
                    }
                    // Home, PiP and bubbles can publish their window list in stages. Re-read
                    // after the platform settles so a transient list cannot become a bypass.
                    tickHandler.removeCallbacks(delayedPaneRecheck)
                    tickHandler.postDelayed(delayedPaneRecheck, VisibleWindows.POST_HOME_RECHECK_DELAY_MILLIS)
                }
            }
            return
        }
        val pkg = event.packageName?.toString() ?: return
        if (pkg == GuardExemptions.SYSTEM_UI) return

        val snapshot = snapshotWindowsOnMain()
        val now = SystemClock.elapsedRealtime()

        // Our own screens are not usage; they also end the previous app's turn.
        if (pkg == applicationContext.packageName) {
            tickHandler.removeCallbacks(screenCaptureTick)
            dispatchGuard {
                if (!this::policy.isInitialized) return@dispatchGuard
                endCurrent()
                // Our own screen — the block screen included — takes focus away from the app, but
                // a pane beside it is still visible and usable. Re-check the panes now, with no
                // app in front, instead of leaving a second blocked app running until the tick.
                reconcileSidePanes(snapshot, null, now, emitEndedEvents = true)
                scheduleBudgetTick(nextTickDelay())
            }
            return
        }

        dispatchGuard {
            if (!this::policy.isInitialized) return@dispatchGuard
            handleWindowStateChangedOnWorker(pkg, event, snapshot, now)
        }
    }

    private fun handleWindowStateChangedOnWorker(
        pkg: String,
        event: AccessibilityEvent,
        snapshot: List<GuardWindow>,
        now: Long,
    ) {
        if (pkg == currentPackage) {
            // Same app, new window: it may have raced back on top of the block.
            reconcileSidePanes(snapshot, currentPackage, now, emitEndedEvents = true)
            enforce(pkg, allowWhileShowing = true)
            scheduleBudgetTick(nextTickDelay())
            return
        }

        endCurrent()
        currentPackage = pkg
        currentWindow = UsageWindow(pkg, now)
        recordForeground(pkg)
        captureScreenText(pkg, event)
        scheduleScreenCaptureTick(pkg)
        // Before enforcement: a pane that has been on screen for the last minute is over its
        // budget at this event, and the ledger is what says so.
        withPaneSnapshot(snapshot) {
            sidePanes.reconcile(currentPackage, ::trackablePane, now, emitEndedEvents = true)
        }
        enforce(pkg, allowWhileShowing = false)
        scheduleBudgetTick(nextTickDelay())
    }

    /**
     * An app was brought to the front.
     *
     * Throttled per package: a child flicking between two apps would otherwise
     * fill the queue with events that say nothing new, and the parent's digest
     * counts opens, not window changes.
     */
    private fun recordForeground(packageName: String) {
        // An app open is a usage event: without a usage requirement there is
        // nothing to record. Not recorded-and-counted — simply not collected.
        if (!CollectionGateStore.isOpen(applicationContext)) return
        if ("usage" !in policy.requiredCategories()) return
        if (capturePolicy.isBlocked(packageName)) return

        val now = System.currentTimeMillis()
        val last = lastForegroundAt[packageName] ?: 0L
        // The interval is the policy's call, not ours: ten seconds by default,
        // clamped by AppOpenThrottle so a policy cannot flood or mute the queue.
        if (now - last < policy.capture().appOpenSeconds * 1000L) return
        lastForegroundAt[packageName] = now

        runCatching {
            val stamp =
                java.time.Instant
                    .ofEpochMilli(now)
                    .toString()
            events.append(
                com.jeffers.phonediary.data.DeviceEvent(
                    eventId =
                        java.util.UUID
                            .randomUUID()
                            .toString(),
                    eventType = "APP_FOREGROUND_STARTED",
                    observedAt = stamp,
                    recordedAt = stamp,
                    payload =
                        buildJsonObject {
                            put("package_name", packageName)
                            put("label", resolvePackageLabel(applicationContext, packageName))
                        },
                ),
            )
        }
    }

    /**
     * Checks emergency stop, policy, consent, blocklist, and throttle off the main thread
     * before asking the main looper to inspect the accessibility tree, then hands immutable
     * data to [captureExecutor] for normalization and storage.
     */
    @Suppress("UNUSED_PARAMETER", "LongMethod")
    private fun captureScreenText(
        packageName: String,
        event: AccessibilityEvent?,
    ) {
        val body = policy.load()?.body
        val screenTextSeconds = CapturePolicy.fromPolicyBody(body).screenTextSeconds

        // Keep the rejection order explicit: the emergency stop and category policy must
        // short-circuit before consent, blocklist, device state, or any accessibility read.
        if (!CollectionGateStore.isOpen(applicationContext)) return
        val requiredCategories = PolicyStore.requiredCategoriesFromBody(body)
        if ("screen_text" !in requiredCategories) return
        if (!CollectionGate.allows("screen_text")) return
        val now = System.currentTimeMillis()
        if (now - (lastCaptureAt[packageName] ?: 0L) < screenTextSeconds * 1000L) return
        if (!ScreenCaptureTick.shouldCaptureOnTick(
                packageName,
                applicationContext.packageName,
                gateOpen = true,
                requiredCategories = requiredCategories,
                consentAllowed = true,
                blocked = captureBlocks(),
                interactive = powerManager?.isInteractive == true,
                keyguardLocked = keyguardManager?.isKeyguardLocked == true,
            )
        ) {
            return
        }

        tickHandler.post {
            if (currentPackage != packageName) return@post
            // All AccessibilityService access stays on the main thread.
            val active = runCatching { rootInActiveWindow }.getOrNull()
            val activePackage = active?.packageName?.toString()
            val root = if (activePackage == packageName) active else null
            if (root == null) return@post
            val windows =
                runCatching {
                    val all = getWindowsOnAllDisplays()
                    buildList {
                        for (index in 0 until all.size()) addAll(all.valueAt(index))
                    }
                }.getOrDefault(emptyList())
            val raw = ScreenText.Gatherer()
            gatherText(root, 0, raw)
            val rawText = raw.toString()
            val dp = resources.displayMetrics.density.takeIf { it.isFinite() && it > 0f } ?: 1f
            val captureEnv = CaptureEnv(dp = dp, packageName = packageName)
            val rawWindows =
                runCatching {
                    fromAccessibility(windows, root, captureEnv)
                }.getOrNull()
            runCatching {
                captureExecutor.execute {
                    if (!CollectionGateStore.isOpen(applicationContext)) return@execute
                    val result = ScreenText.normalise(rawText)
                    if (result.isEmpty) return@execute
                    val bundle =
                        rawWindows?.let {
                            capture(it, captureEnv.copy(screenText = result.text))
                        }
                    val snapshotJson =
                        bundle
                            ?.snapshotJson
                            ?.takeIf { it.toByteArray(Charsets.UTF_8).size <= MAX_SNAPSHOT_BYTES }
                    val hash = sha256(result.text + "\u0000" + (snapshotJson ?: ""))
                    lastCaptureAt[packageName] = now
                    persistScreenSchematicIfStale(packageName, hash, snapshotJson)
                    if (lastCaptureHash[packageName] == hash) return@execute
                    lastCaptureHash[packageName] = hash
                    recordScreenTextEvent(packageName, result.text, result.truncated, hash, snapshotJson)
                }
            }
        }
    }

    private fun recordScreenTextEvent(
        packageName: String,
        screenText: String,
        truncated: Boolean,
        hash: String,
        snapshotJson: String?,
    ) {
        val eventId = UUID.randomUUID().toString()
        val stamp = Instant.now().toString()
        if (CollectionGate.allows(CollectionGate.CATEGORY_SCREEN_SCREENSHOT)) {
            ScreenScreenshotCapturer.captureAsync(this, captureExecutor, eventId, packageName) { screenshot ->
                appendScreenTextEvent(
                    eventId = eventId,
                    stamp = stamp,
                    packageName = packageName,
                    screenText = screenText,
                    truncated = truncated,
                    hash = hash,
                    snapshotJson = snapshotJson,
                    screenshot = screenshot,
                )
            }
        } else {
            appendScreenTextEvent(
                eventId = eventId,
                stamp = stamp,
                packageName = packageName,
                screenText = screenText,
                truncated = truncated,
                hash = hash,
                snapshotJson = snapshotJson,
                screenshot = null,
            )
        }
    }

    @Suppress("LongParameterList")
    private fun appendScreenTextEvent(
        eventId: String,
        stamp: String,
        packageName: String,
        screenText: String,
        truncated: Boolean,
        hash: String,
        snapshotJson: String?,
        screenshot: CapturedScreenshotMeta?,
    ) {
        runCatching {
            events.append(
                DeviceEvent(
                    eventId = eventId,
                    eventType = "SCREEN_TEXT",
                    observedAt = stamp,
                    recordedAt = stamp,
                    consentCategory = "screen_text",
                    payload =
                        buildJsonObject {
                            put("package_name", packageName)
                            put("label", resolvePackageLabel(applicationContext, packageName))
                            put("screen_text", screenText)
                            put("truncated", truncated)
                            put("content_hash", hash)
                            snapshotJson?.let {
                                val snapshot = Json.parseToJsonElement(it)
                                put("screen_snapshot", snapshot)
                            }
                            screenshot?.let { shot ->
                                put("screenshot_path", shot.objectPath)
                                put("screenshot_width", shot.width)
                                put("screenshot_height", shot.height)
                                put("screenshot_sha256", shot.sha256)
                            }
                        },
                ),
            )
        }
    }

    private fun persistScreenSchematicIfStale(
        packageName: String,
        hash: String,
        snapshotJson: String?,
    ) {
        if (lastPersistedScreenHash == hash) return
        if (persistScreenSchematic(packageName, snapshotJson)) {
            lastPersistedScreenHash = hash
        }
    }

    private fun persistScreenSchematic(
        packageName: String,
        snapshotJson: String?,
    ): Boolean {
        val encoded = snapshotJson ?: return true
        return runCatching {
            ScreenSchematicStore(applicationContext).save(
                eventId = UUID.randomUUID().toString(),
                observedAt = Instant.now().toString(),
                packageName = packageName,
                label = resolvePackageLabel(applicationContext, packageName),
                schematic = Json.parseToJsonElement(encoded).jsonObject,
            )
        }.isSuccess
    }

    /**
     * Walks the visible tree and gathers unredacted text from visible nodes.
     *
     * The buffer drops a value it has just taken, which is how a button that spells its
     * label in both `text` and `contentDescription`, and a row whose container repeats
     * its child's title, reach the parent once instead of twice.
     */
    private fun gatherText(
        node: android.view.accessibility.AccessibilityNodeInfo?,
        depth: Int,
        out: ScreenText.Gatherer,
    ) {
        if (node == null || depth > 25 || out.isFull) return

        out.append(node.text)
        out.append(node.contentDescription)

        for (index in 0 until node.childCount) {
            gatherText(node.getChild(index), depth + 1, out)
        }
    }

    /** The family's block list, as last synced from the server. */
    private fun captureBlocks(): Set<String> =
        runCatching {
            applicationContext
                .getSharedPreferences("capture", 0)
                .getString("blocked", "")
                .orEmpty()
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSet()
        }.getOrDefault(emptySet())

    /**
     * The guard only sees usage while it is running, but the limit covers the
     * whole day. Without this, a budget set at noon would be measured from noon
     * and a child could spend the morning's allowance afterwards.
     *
     * Reseeding is periodic rather than per-event: querying the platform on
     * every window change would cost more than it is worth.
     */
    private fun seedFromPlatformStats(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastSeedAtMillis < policy.capture().usageReseedSeconds * 1000L) return
        lastSeedAtMillis = now

        if (!collector.hasAccess()) return

        val managed = policy.rules().keys
        val buckets = collector.todayBuckets().filter { it.packageName in managed }
        if (buckets.isEmpty()) return

        buckets.forEach { ledger.setAtLeast(it.packageName, it.foregroundSeconds) }
        Log.i(
            TAG,
            "seeded from usage stats: " +
                buckets.joinToString { "${it.packageName}=${it.foregroundSeconds}s" },
        )
    }

    /**
     * Resolves the exemptions at connect time, through the one definition every surface uses.
     *
     * Asking the package manager on every window change would be wasteful, and the launcher
     * does not change while the service is running. [GuardExemptions] owns the walk now,
     * because the block screen re-checks its own block and used to do it with two empty
     * sets (R12-A1-07) — and because the dialer set belongs beside the exemption set: a
     * caller that resolved one and not the other is how `scope: all` lost the phone call.
     */
    private fun resolveExemptions() {
        val resolved = GuardExemptions.resolve(applicationContext)
        exemptPackages = resolved.packages
        dialerPackages = resolved.dialers
        homeResolved = resolved.homeResolved
    }

    private fun nextBudgetTickDelay(pkg: String): Long {
        val limit = policy.rules()[pkg] ?: return BudgetTick.MAX_DELAY_MILLIS
        val budget =
            Allowance.effectiveBudgetSeconds(
                limitSeconds = limit,
                bonusMinutes = bonuses.bonusToday(pkg),
                floorSeconds = bonuses.floorToday(pkg),
            )
        return BudgetTick.delayMillis(budget - ledger.secondsToday(pkg))
    }

    /**
     * The soonest deadline across the focused app and every pane beside it.
     *
     * A single tick drives all of them, so the delay is the earliest limit: a split screen
     * whose second pane expires in ten seconds must not wait for the focused app's hour.
     * No managed package at all leaves the tick at its resting interval.
     */
    private fun nextTickDelay(): Long {
        val focused = currentPackage?.let { nextBudgetTickDelay(it) } ?: BudgetTick.MAX_DELAY_MILLIS
        val side = sidePanes.soonestDeadline(::nextBudgetTickDelay) ?: BudgetTick.MAX_DELAY_MILLIS
        return minOf(focused, side)
    }

    private fun scheduleBudgetTick(delayMillis: Long = BudgetTick.MAX_DELAY_MILLIS) {
        tickHandler.removeCallbacks(budgetTick)
        tickHandler.postDelayed(budgetTick, delayMillis)
    }

    private fun flushCurrent(emitEvent: Boolean = true) {
        val pkg = currentPackage ?: return
        val window = currentWindow ?: return
        flush(pkg, window, emitEvent)
    }

    /**
     * Records one window's accumulated time, and — when asked — the event that closes it.
     *
     * The focused window and each pane beside it go through here, so a minute spent in a
     * split screen is written exactly like a minute spent on a phone: seconds into the
     * ledger (the authority for "used today") and one APP_FOREGROUND_ENDED row describing
     * the whole interval rather than its last tick.
     */
    private fun flush(
        pkg: String,
        window: UsageWindow,
        emitEvent: Boolean,
    ) {
        val nowElapsed = SystemClock.elapsedRealtime()
        val accruedSeconds = window.accrueWholeSeconds(nowElapsed)
        ledger.addSeconds(pkg, accruedSeconds)

        // Two seconds is the floor: shorter than that is a window transition, not
        // a session, and a parent reading "3 seconds" learns nothing.
        val totalSeconds = window.totalWholeSeconds(nowElapsed)
        if (emitEvent && totalSeconds >= 2 && "usage" in policy.requiredCategories()) {
            runCatching {
                val now = System.currentTimeMillis()
                val stamp =
                    java.time.Instant
                        .ofEpochMilli(now)
                        .toString()
                events.append(
                    com.jeffers.phonediary.data.DeviceEvent(
                        eventId =
                            java.util.UUID
                                .randomUUID()
                                .toString(),
                        eventType = "APP_FOREGROUND_ENDED",
                        observedAt = stamp,
                        recordedAt = stamp,
                        payload =
                            buildJsonObject {
                                put("package_name", pkg)
                                put("label", resolvePackageLabel(applicationContext, pkg))
                                put("duration_seconds", totalSeconds)
                            },
                    ),
                )
            }
        }
    }

    /**
     * Tonight's bedtime, after the day's own inputs.
     *
     * A place profile may move bedtime (a child at a grandparent's house), and a policy
     * that names no place leaves the base window untouched. The policy store reads the
     * signed body; the place and any one-tap override come from local state.
     */
    private fun dayBedtime(now: ZonedDateTime): ManagedDevicePolicy.DailyWindow? {
        val model =
            runCatching { policy.load()?.let { stored -> ManagedDevicePolicy.fromBody(stored.body) } }.getOrNull()
                ?: return policy.bedtimeWindow()
        val state = ProfileState(this)
        return DayPlan.resolve(now, model, state.placeIn(model), state.override(now.toLocalDate())).bedtime
    }

    private fun endCurrent() {
        if (currentPackage != null && currentWindow != null) {
            flushCurrent()
        }
        currentPackage = null
        currentWindow = null
    }

    /**
     * Captures an immutable snapshot of visible windows on the main looper so [guardExecutor]
     * can reconcile [sidePanes] without touching AccessibilityService handles off-thread.
     */
    private fun snapshotWindowsOnMain(): List<GuardWindow> =
        runCatching {
            val displays = getWindowsOnAllDisplays()
            buildList {
                for (index in 0 until displays.size()) {
                    displays.valueAt(index).forEach { info ->
                        add(
                            GuardWindow(
                                packageName = runCatching { info.root?.packageName?.toString() }.getOrNull(),
                                type = info.type,
                                layer = info.layer,
                            ),
                        )
                    }
                }
            }
        }.getOrDefault(emptyList())

    private data class PanePolicySnapshot(
        val managed: Set<String>,
        val pauseCoversUnmanaged: Boolean,
    )

    private var activePanePolicy: PanePolicySnapshot? = null

    private inline fun withPaneSnapshot(
        snapshot: List<GuardWindow>,
        block: () -> Unit,
    ) {
        pendingWindowSnapshot = snapshot
        val body = policy.load()?.body
        activePanePolicy =
            PanePolicySnapshot(
                managed = PolicyStore.rulesFromBody(body).keys,
                pauseCoversUnmanaged =
                    homeResolved &&
                        pauses.activeDeadline() != null &&
                        PolicyStore.pauseScopeFromBody(body) == PauseScope.ALL,
            )
        try {
            block()
        } finally {
            activePanePolicy = null
        }
    }

    private fun reconcileSidePanes(
        snapshot: List<GuardWindow>,
        focused: String?,
        nowElapsedMillis: Long,
        emitEndedEvents: Boolean,
    ) {
        withPaneSnapshot(snapshot) {
            sidePanes.reconcile(focused, ::trackablePane, nowElapsedMillis, emitEndedEvents)
        }
    }

    private fun trackablePane(pkg: String): Boolean {
        val snapshot = activePanePolicy
        val managed = snapshot?.managed ?: policy.rules().keys
        val pauseCoversUnmanaged =
            snapshot?.pauseCoversUnmanaged
                ?: (homeResolved && pauses.activeDeadline() != null && policy.pauseScope() == PauseScope.ALL)
        return PaneScope.watch(
            packageName = pkg,
            managed = managed,
            exempt = exemptPackages,
            pauseCoversUnmanaged = pauseCoversUnmanaged,
        )
    }

    private fun dispatchGuard(task: () -> Unit) {
        runCatching { guardExecutor.execute(task) }
    }

    /**
     * The five-minute warning, if this app has one coming.
     *
     * `remaining` is the effective budget minus today's usage: bonuses and a grant's floor
     * both count, because those are what the guard will actually enforce. A pause means
     * there is no countdown to warn about — the app is already gone — and an app whose rule
     * was removed has no budget either; both cases retire a notice already in the shade
     * instead of leaving a claim the phone no longer honours.
     */
    private fun warnBeforeLimit(pkg: String) {
        val remaining =
            if (pauses.isPaused()) {
                null
            } else {
                policy.rules()[pkg]?.let { limit ->
                    Allowance.effectiveBudgetSeconds(
                        limitSeconds = limit,
                        bonusMinutes = bonuses.bonusToday(pkg),
                        floorSeconds = bonuses.floorToday(pkg),
                    ) - ledger.secondsToday(pkg)
                }
            }
        LimitHeadsUp.reconsider(applicationContext, pkg, remaining, ledger.today())
    }

    private fun enforce(
        pkg: String,
        allowWhileShowing: Boolean,
    ) {
        seedFromPlatformStats()
        // Before enforcement on purpose: this is the only notice that arrives *before* an
        // app closes, and it has to arrive on both paths — the shipped handset enforces
        // through Device Owner suspension, so a warning wired only into the overlay path
        // would never be seen by the child it is for.
        warnBeforeLimit(pkg)
        if (DeviceOwner.isNativeEnforcement(applicationContext)) {
            // Device Owner suspension is the authoritative path: unlike an overlay it also
            // closes split-screen, PiP, notification, and background-launch bypasses.
            DeviceOwner.reapplyIfNeeded(applicationContext, pkg)
            return
        }
        val rules = policy.rules()

        // A pause is checked before the managed-app lookup, because "all" means
        // apps with no rule are paused too. The scope and the emergency allowlist
        // live in PauseScope so the rule can be tested without a device. The dialer
        // set is resolved from this handset (DialerPackages) because the hard-coded
        // list only knows AOSP and Google spellings, and an OEM dialer is still a
        // phone call (T41).
        // With no home app identified, `all` degrades to `managed`: a pause must
        // not be able to strand someone with no way back to a usable phone.
        var scope = policy.pauseScope()
        if (scope == PauseScope.ALL && !homeResolved) {
            Log.w(TAG, "no home app resolved; treating pause scope 'all' as 'managed'")
            scope = PauseScope.MANAGED
        }

        val used = ledger.secondsToday(pkg)
        val activePause = pauses.activeDeadline()
        if (activePause != null &&
            PauseScope.shouldBlock(pkg, scope, rules.keys, exemptPackages, dialerPackages)
        ) {
            block(
                pkg,
                budgetSeconds = 0,
                usedSeconds = used,
                cause = BlockCause.PARENT_PAUSE,
                windowEndMillis = activePause.untilWall,
            )
            return
        }

        val limit = rules[pkg] ?: return

        // Bedtime is a rule about managed apps, like a budget is, so it is checked once the
        // app is known to be managed and before the budget: a spent budget and an active
        // bedtime can both be true, and bedtime is the cause a child can act on (sleep)
        // rather than one they can negotiate. Until this card only the Device Owner
        // reconcile path enforced bedtime, so an overlay-mode phone honoured the window in
        // the portal and not on the phone.
        val wallNow = ZonedDateTime.now()
        val bedtimeEnd = BlockCause.bedtimeEndMillis(wallNow, dayBedtime(wallNow))
        if (bedtimeEnd != null) {
            block(
                pkg,
                budgetSeconds = 0,
                usedSeconds = used,
                cause = BlockCause.BEDTIME_DOWNTIME,
                windowEndMillis = bedtimeEnd,
            )
            return
        }

        // A parent's yes adds to today's allowance and raises a floor measured from the
        // moment of the grant, so "fifteen more minutes" is worth fifteen more minutes even
        // when the request came from the block screen with the day already spent.
        val budget =
            Allowance.effectiveBudgetSeconds(
                limitSeconds = limit,
                bonusMinutes = bonuses.bonusToday(pkg),
                floorSeconds = bonuses.floorToday(pkg),
            )
        if (used < budget) return

        // A parent's time-boxed yes: the app is allowed while the window is open, and the
        // same rule that blocked it takes over the moment it closes. It never outranks
        // bedtime (returned above) or a pause, which is why this sits after both.
        if (OverrideStore(applicationContext).active(pkg)) return

        val now = SystemClock.elapsedRealtime()
        // The block screen stands in for the one app it names. A different app beside it is a
        // different question — a split screen holds two — so a pane over its own limit is
        // still enforced while our screen is up for its neighbour.
        if (BlockState.showing && BlockState.blockedPackage == pkg) {
            if (!allowWhileShowing) return
            // The app is on top again while our screen is still alive: re-block.
            Log.i(TAG, "re-blocking $pkg after a launch race")
        }
        if (!blockDebounce.admit(pkg, now)) return
        // A rule of zero seconds is not a budget that ran out — it is an app this family
        // set to "not available", and the screen must not offer fifteen minutes for it.
        val cause = if (limit <= 0 && budget <= 0) BlockCause.ALWAYS_BLOCKED else BlockCause.DAILY_LIMIT
        // Pass the *gap* between budget and limit, not the counted bonus: a grant leaves
        // a floor behind even after its minutes stop counting today, and a parent who set
        // one minute then reads "59 minutes" on the block screen with no explanation.
        block(pkg, budget, used, cause = cause, grantedSeconds = (budget - limit).coerceAtLeast(0))
    }

    private fun block(
        pkg: String,
        budgetSeconds: Int,
        usedSeconds: Int,
        cause: BlockCause,
        windowEndMillis: Long = 0L,
        grantedSeconds: Int = 0,
    ) {
        Log.i(TAG, "blocking $pkg (used=${usedSeconds}s budget=${budgetSeconds}s cause=${cause.wireValue})")
        recordLimitReached(pkg, budgetSeconds, usedSeconds, cause)
        val intent =
            Intent(this, BlockActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(BlockActivity.EXTRA_PACKAGE, pkg)
                putExtra(BlockActivity.EXTRA_BUDGET_SECONDS, budgetSeconds)
                putExtra(BlockActivity.EXTRA_USED_SECONDS, usedSeconds)
                putExtra(BlockActivity.EXTRA_PAUSED, cause == BlockCause.PARENT_PAUSE)
                putExtra(BlockActivity.EXTRA_GRANTED_SECONDS, grantedSeconds)
                // The cause and the window end are what let the screen say "bedtime" or
                // "paused until 8:30" instead of "time's up for everything".
                putExtra(BlockActivity.EXTRA_BLOCK_CAUSE, cause.wireValue)
                putExtra(BlockActivity.EXTRA_WINDOW_END_MILLIS, windowEndMillis)
                // Kept for the screen's older fallback: only a pause has an end of its own.
                putExtra(
                    BlockActivity.EXTRA_PAUSED_UNTIL,
                    if (cause == BlockCause.PARENT_PAUSE) windowEndMillis else 0L,
                )
            }
        tickHandler.post {
            runCatching { startActivity(intent) }
                .onFailure { error -> Log.w(TAG, "could not launch BlockActivity for $pkg", error) }
        }
    }

    /**
     * Writes the block into the diary. The child sees the block screen; without this the
     * parent sees a gap, cannot tell a working limit from a phone that stopped syncing,
     * and the child is left explaining a screen nothing corroborates.
     *
     * Throttled per package: the guard sees the same app repeatedly while the block
     * screen is showing, and one entry per minute is a record, not a stream.
     */
    private fun recordLimitReached(
        pkg: String,
        budgetSeconds: Int,
        usedSeconds: Int,
        cause: BlockCause,
    ) {
        val now = SystemClock.elapsedRealtime()
        val previous = lastLimitEventAt[pkg]
        if (previous != null && now - previous < LIMIT_EVENT_INTERVAL_MILLIS) return
        lastLimitEventAt[pkg] = now

        val appLabel =
            runCatching {
                packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
            }.getOrDefault(pkg)

        runCatching {
            val stamp = Instant.now().toString()
            EventStore(applicationContext).append(
                DeviceEvent(
                    eventId = UUID.randomUUID().toString(),
                    eventType = "LIMIT_REACHED",
                    observedAt = stamp,
                    recordedAt = stamp,
                    payload =
                        buildJsonObject {
                            put("package", pkg)
                            // The parent reads an app name, not org.lineageos.jelly.
                            put("label", appLabel)
                            put("budget_seconds", budgetSeconds)
                            put("used_seconds", usedSeconds)
                            put("paused", cause == BlockCause.PARENT_PAUSE)
                            // The parent's diary should say *why* an app closed: a pause, a
                            // bedtime and a spent budget look identical in the numbers.
                            put("cause", cause.wireValue)
                        },
                ),
            )
        }.onFailure { Log.w(TAG, "could not record limit event for $pkg: ${it.message}") }
    }

    override fun onInterrupt() {
        tickHandler.removeCallbacks(screenCaptureTick)
    }

    override fun onDestroy() {
        tickHandler.removeCallbacks(budgetTick)
        tickHandler.removeCallbacks(delayedPaneRecheck)
        tickHandler.removeCallbacks(screenCaptureTick)
        runCatching {
            val flushTask =
                guardExecutor.submit {
                    if (this::policy.isInitialized) {
                        endCurrent()
                        sidePanes.closeAll()
                    }
                }
            guardExecutor.shutdown()
            runCatching { flushTask.get(SHUTDOWN_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS) }
            if (!guardExecutor.awaitTermination(SHUTDOWN_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                guardExecutor.shutdownNow()
            }
        }.onFailure {
            guardExecutor.shutdownNow()
        }
        captureExecutor.shutdownNow()
        CommsObservers.stop(applicationContext)
        unregisterAccessibilitySettingsObserver()
        runCatching { unregisterReceiver(screenReceiver) }
        super.onDestroy()
    }

    private fun registerAccessibilitySettingsObserver() {
        if (accessibilitySettingsObserverRegistered) return
        val result =
            runCatching {
                accessibilitySettingsRegistration.register()
                accessibilitySettingsObserverRegistered = true
            }
        Log.i(
            TAG,
            "accessibility settings observer registered=${result.isSuccess} ${result.exceptionOrNull() ?: ""}",
        )
    }

    private fun unregisterAccessibilitySettingsObserver() {
        if (!accessibilitySettingsObserverRegistered) return
        runCatching { accessibilitySettingsRegistration.unregister() }
            .onFailure { error -> Log.w(TAG, "could not unregister Accessibility observer", error) }
        accessibilitySettingsObserverRegistered = false
    }

    private fun scheduleScreenCaptureTick(packageName: String) {
        tickHandler.removeCallbacks(screenCaptureTick)
        if (packageName == applicationContext.packageName) return
        tickHandler.postDelayed(screenCaptureTick, ScreenCaptureTick.delayMillis(policy.capture().screenTextSeconds))
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    /**
     * Screen, lock, and unlock are implicit broadcasts: Android blocks them for
     * manifest receivers while the app is in the background ("Background execution
     * not allowed"), so they are registered here, while the service is alive.
     * BOOT_COMPLETED stays in the manifest because it is exempt and arrives when
     * nothing of ours is running.
     */
    private fun registerScreenReceiver() {
        if (screenReceiverRegistered) return
        val filter =
            android.content.IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
        val result =
            runCatching {
                registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                screenReceiverRegistered = true
            }
        Log.i(TAG, "screen receiver registered=${result.isSuccess} ${result.exceptionOrNull() ?: ""}")
    }

    companion object {
        private const val TAG = "PD_GUARD"

        /** Brief enough to win a launch race, long enough not to spin. */
        private const val LIMIT_EVENT_INTERVAL_MILLIS = 60_000L

        /** How often a content change may make the panes re-read the window list. */
        private const val PANE_SWEEP_INTERVAL_MILLIS = 500L

        internal const val GUARD_WORKER_THREAD_NAME = "pd-guard-worker"
        private const val SHUTDOWN_TIMEOUT_MILLIS = 2_000L
    }
}

/**
 * Whether the block screen is currently resumed. The service needs this to tell
 * "the app is on top and unbocked" from "our screen is on top, leave it alone".
 *
 * It also names the app the screen is about, because "our screen is up" and "this app is
 * being blocked" stopped being the same statement once a split screen could hold a second
 * managed app: suppressing enforcement for every package while our screen showed for one
 * of them left the other half unblocked.
 */
object BlockState {
    @Volatile
    var showing: Boolean = false
        private set

    /** The package the visible block screen is about; null whenever [showing] is false. */
    @Volatile
    var blockedPackage: String? = null
        private set

    /** The block screen for [packageName] is on screen. */
    fun opened(packageName: String) {
        blockedPackage = packageName
        showing = true
    }

    /** Nothing of ours is on screen any more. */
    fun closed() {
        showing = false
        blockedPackage = null
    }
}
