package com.jeffers.phonediary.network

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.jeffers.phonediary.admin.DeviceOwnerFrpBaseline
import com.jeffers.phonediary.admin.DeviceOwnerGuard
import com.jeffers.phonediary.admin.DeviceOwnerPrivateDnsBaseline
import com.jeffers.phonediary.admin.DeviceOwnerVpnBaseline
import com.jeffers.phonediary.admin.PhoneDiaryAdmin
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.guard.DnsPause
import com.jeffers.phonediary.guard.endBreakGlassPauseEarly
import com.jeffers.phonediary.security.BootCount
import com.jeffers.phonediary.security.DnsPauseStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.net.IDN
import java.util.concurrent.TimeUnit

private const val PREFS = "private_dns_manager"
private const val HOST = "locked_host"
private const val FALLBACK_ACTIVE = "fallback_active"

/** `SystemClock.elapsedRealtime()` at the moment the downgrade started. */
private const val FALLBACK_STARTED = "fallback_started_elapsed"

/**
 * How long this downgrade may last, when something other than a captive portal asked for it.
 *
 * A captive portal's window is [PrivateDnsManager.CEILING_MS]. A break-glass code names its
 * own window ("fifteen minutes"), and a code that opened the phone for longer than it said
 * would be a code nobody can reason about.
 */
private const val FALLBACK_BUDGET = "fallback_budget_ms"
private const val FALLBACK_WINDOW_STARTED = "fallback_window_started_elapsed"
private const val FALLBACK_COUNT = "fallback_count"
private const val RESTORE_WORK = "pd_private_dns_restore"

private val privateDnsCallbackLock = Any()
private var privateDnsCallback: ConnectivityManager.NetworkCallback? = null

data class NetworkTeardownState(
    val privateDnsMode: Int,
    val privateDnsHost: String?,
    val vpnPackage: String?,
    val vpnLockdown: Boolean,
    val vpnAllowlist: Set<String>,
    val frpEnabled: Boolean,
    val frpAccounts: List<String>,
)

object NetworkTeardownPolicy {
    fun neutral(): NetworkTeardownState =
        NetworkTeardownState(
            privateDnsMode = DevicePolicyManager.PRIVATE_DNS_MODE_OPPORTUNISTIC,
            privateDnsHost = null,
            vpnPackage = null,
            vpnLockdown = false,
            vpnAllowlist = emptySet(),
            frpEnabled = false,
            frpAccounts = emptyList(),
        )

    fun fromBaselines(
        privateDns: DeviceOwnerPrivateDnsBaseline,
        vpn: DeviceOwnerVpnBaseline,
        frp: DeviceOwnerFrpBaseline,
    ): NetworkTeardownState =
        NetworkTeardownState(
            privateDnsMode = privateDns.mode,
            privateDnsHost = privateDns.host,
            vpnPackage = vpn.packageName,
            vpnLockdown = vpn.lockdown,
            vpnAllowlist = vpn.lockdownAllowlist,
            frpEnabled = frp.enabled,
            frpAccounts = frp.accountIds,
        )
}

@Suppress("TooManyFunctions") // one named operation per Device Owner DNS write, plus their pure predicates
object PrivateDnsManager {
    /**
     * The first attempt at putting the locked host back. Ten minutes is inside the 5–15 minute
     * ceiling the audit asks for: a captive portal is a sign-in page, not a lifestyle.
     */
    const val FALLBACK_DELAY_MS = 10L * 60L * 1000L

    /**
     * The ceiling. Past this, the phone restores its locked host whether or not the network
     * ever validated (R10-NET-02).
     *
     * The old code retried the restore work forever while `NET_CAPABILITY_VALIDATED` stayed
     * false — which is exactly the state a hostile or broken access point can hold a phone in.
     * A downgrade that can be extended by the network that caused it is not a bounded window.
     */
    const val CEILING_MS = 15L * 60L * 1000L

    /** Captive portals may not force repeated DNS downgrades indefinitely. */
    const val FALLBACK_WINDOW_MS = 60L * 60L * 1000L
    const val MAX_FALLBACKS_PER_HOUR = 3

    fun fallbackAllowed(
        count: Int,
        windowStartedElapsedMs: Long,
        nowElapsedMs: Long,
    ): Boolean = nowElapsedMs - windowStartedElapsedMs >= FALLBACK_WINDOW_MS || count < MAX_FALLBACKS_PER_HOUR

    private val label = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")

    /**
     * What the phone should do about an active captive-portal downgrade.
     *
     * [nowElapsedMs] is `SystemClock.elapsedRealtime()`, a monotonic clock: a wall clock the
     * captive portal could influence must not decide how long the portal lasts.
     */
    enum class FallbackAction {
        /** Nothing is downgraded. */
        NONE,

        /** The network validated, so the locked host can go back now. */
        RESTORE,

        /** The ceiling has passed: restore even without a validation. */
        RESTORE_AT_CEILING,

        /** Still inside the window and not validated yet. */
        WAIT,
    }

    fun fallbackAction(
        fallbackActive: Boolean,
        startedElapsedMs: Long,
        nowElapsedMs: Long,
        validated: Boolean,
        ceilingMs: Long = CEILING_MS,
    ): FallbackAction {
        if (!fallbackActive) return FallbackAction.NONE
        if (validated) return FallbackAction.RESTORE
        val elapsed = nowElapsedMs - startedElapsedMs
        // A negative elapsed means the clock source restarted (a reboot); the stored start is
        // then meaningless and the ceiling is treated as passed rather than as infinite.
        if (elapsed < 0 || elapsed >= ceilingMs.coerceIn(1L, CEILING_MS)) return FallbackAction.RESTORE_AT_CEILING
        return FallbackAction.WAIT
    }

    /** Strict RFC 1123 hostname validation; IP literals and URL syntax are not accepted. */
    fun isValidHostname(host: String): Boolean {
        if (
            host.length !in 1..253 ||
            host.any(Char::isWhitespace) ||
            host.contains('/') ||
            host.contains(':') ||
            host.matches(Regex("\\d{1,3}(?:\\.\\d{1,3}){3}"))
        ) {
            return false
        }
        if (host.endsWith('.') || host.startsWith('.') || host.contains("..")) return false
        if (host.toLongOrNull() != null) return false
        return runCatching {
            val ascii = IDN.toASCII(host)
            ascii.split('.').all { it.isNotEmpty() && it.length <= 63 && label.matches(it) } &&
                ascii.any { it == '.' }
        }.getOrDefault(false)
    }

    fun shouldFallback(
        captivePortal: Boolean,
        validated: Boolean,
    ): Boolean = captivePortal && !validated

    fun shouldRestore(
        fallbackActive: Boolean,
        validated: Boolean,
    ): Boolean = fallbackActive && validated

    fun apply(
        context: Context,
        host: String?,
    ): Boolean = runBlocking(Dispatchers.IO) { applyPrivateDnsOnIo(context, host, preserveFallbackHost = false) }

    /** Restores a captured public DPM mode; unsupported modes remain a blocking error. */
    fun restoreBaseline(
        context: Context,
        mode: Int,
        host: String?,
    ): Boolean =
        when (mode) {
            DevicePolicyManager.PRIVATE_DNS_MODE_OPPORTUNISTIC -> apply(context, null)
            DevicePolicyManager.PRIVATE_DNS_MODE_PROVIDER_HOSTNAME ->
                host?.takeIf(::isValidHostname)?.let { apply(context, it) } == true
            else -> false
        }

    /** Clears Device Owner DNS state to opportunistic mode and removes retry state. */
    fun clearForOffboarding(context: Context): Boolean =
        runBlocking(Dispatchers.IO) {
            val applied = applyPrivateDnsOnIo(context, null, preserveFallbackHost = false)
            stopPrivateDnsMonitoring(context)
            applied
        }

    /** Clears only the updater/fallback bookkeeping after the DPM state was restored. */
    fun clearLocalState(context: Context) {
        clearFallbackState(context)
        stopPrivateDnsMonitoring(context)
    }

    /**
     * Opens the phone's Private DNS for [minutes] on a parent's offline code.
     *
     * The same downgrade a captive portal gets, with the same ceiling and the same restore
     * worker, because a second mechanism would be a second thing to get wrong: the phone
     * goes back to its locked host on its own, without a network and without being asked
     * again. The window is clamped to [CEILING_MS], so no code can open the phone for longer
     * than the design allows — and none can extend it, because the restore runs from a
     * monotonic start that the network and the child both cannot move (R12-A8-07).
     *
     * A phone with no locked host is already open, which is the state the parent asked for;
     * it answers true and writes nothing.
     */
    fun pauseForBreakGlass(
        context: Context,
        minutes: Int,
    ): Boolean {
        if (!DeviceOwnerGuard.isOwner(context)) return false
        val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val host = preferences.getString(HOST, null)?.takeIf { it.isNotBlank() }
        if (host == null) {
            CaptureLog.forContext(context).record(
                "DO_PRIVATE_DNS_BREAKGLASS_NOOP",
                "Break-glass pause requested with no locked host",
            )
            return true
        }
        val bounded = minutes.coerceIn(1, (CEILING_MS / 60_000L).toInt())
        val budget = bounded * 60_000L
        val started = SystemClock.elapsedRealtime()
        val applied = runBlocking(Dispatchers.IO) { applyPrivateDnsOnIo(context, null, preserveFallbackHost = true) }
        if (!applied) {
            CaptureLog.forContext(context).record(
                "DO_PRIVATE_DNS_BREAKGLASS_FAILED",
                "Private DNS could not be opened for a break-glass code",
            )
            return false
        }
        preferences
            .edit()
            .putString(HOST, host)
            .putBoolean(FALLBACK_ACTIVE, true)
            .putLong(FALLBACK_STARTED, started)
            .putLong(FALLBACK_BUDGET, budget)
            .apply()
        CaptureLog.forContext(context).record(
            "DO_PRIVATE_DNS_BREAKGLASS",
            "Private DNS opened for $bounded minutes on an offline parent code",
        )
        enqueuePrivateDnsRestore(context, budget)
        return true
    }

    /**
     * Puts the locked host back and forgets the window, for a pause that has ended.
     *
     * The deadline decides, not this function: it is called when [DnsPauseStore] says the
     * window is closed (or was armed on another boot), so the only thing left to do is the
     * restore.
     *
     * @return true when the phone is locked again (or was never open), false when the
     *   restore was attempted and failed. A phone that is not an owner answers false: the
     *   write is impossible, not unnecessary.
     */
    fun resumeBreakGlassPause(context: Context): Boolean {
        if (!DeviceOwnerGuard.isOwner(context)) return false
        val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // The break-glass record ends with this pause, whichever way it ends. The callback
        // path reaches here as soon as the network validates, not at the code's deadline, and
        // a record left behind would later cut short an unrelated captive-portal window.
        val endedEarly =
            endBreakGlassPauseEarly(
                DnsPauseStore(context),
                SystemClock.elapsedRealtime(),
                BootCount.read(context),
            )
        if (endedEarly) {
            CaptureLog.forContext(context).record(
                "DO_PRIVATE_DNS_BREAKGLASS_RESUMED",
                "The break-glass window ended early; its record is cleared",
            )
        }
        if (!preferences.getBoolean(FALLBACK_ACTIVE, false)) {
            // Nothing to put back: the callback's restore already did it. The record is gone,
            // so a later fallback's expiry cannot fire on this pause's behalf.
            return true
        }
        val host = preferences.getString(HOST, null)
        if (host.isNullOrBlank()) return true
        val restored = runBlocking(Dispatchers.IO) { applyPrivateDnsOnIo(context, host, preserveFallbackHost = false) }
        if (restored) {
            CaptureLog.forContext(context).record(
                "DO_PRIVATE_DNS_BREAKGLASS_RESUMED",
                "The break-glass window ended; Private DNS is locked again",
            )
        }
        return restored
    }

    /**
     * Picks up a downgrade that outlived the process or the boot.
     *
     * The fallback start is stored against the monotonic clock, so it does not survive a
     * restart. Rather than leaving a phone downgraded forever, a start that cannot be compared
     * is treated as "ceiling passed": the locked host goes back, and a second captive portal
     * starts a fresh window (R10-NET-02).
     */
    fun resumePendingFallback(context: Context) {
        // Boot can invalidate the previous callback; always register against the current default
        // network before inspecting persisted fallback state.
        startPrivateDnsMonitoring(context.applicationContext)
        val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!preferences.getBoolean(FALLBACK_ACTIVE, false)) return
        if (preferences.getString(HOST, null).isNullOrBlank()) return
        if (!preferences.contains(FALLBACK_STARTED)) {
            // Written by an older build: no start time, so the window has no evidence behind it.
            restoreConfiguredHost(context)
            return
        }
        enqueuePrivateDnsRestore(context)
    }
}

private fun applyPrivateDnsOnIo(
    context: Context,
    host: String?,
    preserveFallbackHost: Boolean,
): Boolean {
    if (!DeviceOwnerGuard.isOwner(context)) return false
    val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return false
    val admin = PhoneDiaryAdmin.component(context)
    if (host == null) {
        manager.setGlobalPrivateDnsModeOpportunistic(admin)
        val applied =
            runCatching {
                manager.getGlobalPrivateDnsMode(admin) == DevicePolicyManager.PRIVATE_DNS_MODE_OPPORTUNISTIC
            }.getOrDefault(false)
        if (applied && !preserveFallbackHost) {
            clearFallbackState(context)
            stopPrivateDnsMonitoring(context)
        }
        if (applied) {
            CaptureLog.forContext(context).record(
                "DO_PRIVATE_DNS_CLEARED",
                "Private DNS returned to automatic mode",
            )
        }
        return applied
    }
    require(PrivateDnsManager.isValidHostname(host)) { "private DNS host is not a valid RFC 1123 hostname" }
    val result = manager.setGlobalPrivateDnsModeSpecifiedHost(admin, host)
    val applied =
        result == DevicePolicyManager.PRIVATE_DNS_SET_NO_ERROR &&
            runCatching {
                manager.getGlobalPrivateDnsMode(admin) == DevicePolicyManager.PRIVATE_DNS_MODE_PROVIDER_HOSTNAME &&
                    manager.getGlobalPrivateDnsHost(admin) == host
            }.getOrDefault(false)
    if (applied) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(HOST, host)
            .putBoolean(FALLBACK_ACTIVE, false)
            .apply()
        startPrivateDnsMonitoring(context)
    }
    CaptureLog.forContext(context).record("DO_PRIVATE_DNS_SET", "Private DNS locked to $host (result=$result)")
    return applied
}

private fun fallbackToOpportunistic(context: Context) {
    val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val now = android.os.SystemClock.elapsedRealtime()
    val windowStarted = preferences.getLong(FALLBACK_WINDOW_STARTED, now)
    val count = preferences.getInt(FALLBACK_COUNT, 0)
    if (!PrivateDnsManager.fallbackAllowed(count, windowStarted, now)) {
        CaptureLog.forContext(context).record(
            "DO_PRIVATE_DNS_FALLBACK_RATE_LIMITED",
            "Private DNS captive-portal fallback rate limit reached",
        )
        return
    }
    val host = preferences.getString(HOST, null) ?: return
    if (!DeviceOwnerGuard.isOwner(context)) return
    val applied = runBlocking(Dispatchers.IO) { applyPrivateDnsOnIo(context, null, preserveFallbackHost = true) }
    if (!applied) {
        CaptureLog.forContext(context).record(
            "DO_PRIVATE_DNS_FALLBACK_FAILED",
            "Private DNS could not be returned to automatic mode for a captive portal",
        )
        return
    }
    val (nextWindowStart, nextCount) = fallbackWindow(now, windowStarted, count)
    context
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .edit()
        .putString(HOST, host)
        .putBoolean(FALLBACK_ACTIVE, true)
        // The ceiling is measured from here, on a clock the network cannot move.
        .putLong(FALLBACK_STARTED, now)
        .putLong(FALLBACK_WINDOW_STARTED, nextWindowStart)
        .putInt(FALLBACK_COUNT, nextCount)
        // A downgrade the network caused is a captive-portal window, not a parent's: the
        // budget a break-glass pause left behind would otherwise outlive its own code.
        .remove(FALLBACK_BUDGET)
        .apply()
    CaptureLog.forContext(context).record(
        "DO_PRIVATE_DNS_FALLBACK",
        "Private DNS temporarily returned to automatic mode for captive portal access",
    )
    enqueuePrivateDnsRestore(context)
}

/** The (window start, count) a fallback should record: a fresh window once the old one expired. */
private fun fallbackWindow(
    now: Long,
    windowStarted: Long,
    count: Int,
): Pair<Long, Int> =
    if (now - windowStarted >= PrivateDnsManager.FALLBACK_WINDOW_MS) {
        now to 1
    } else {
        windowStarted to count + 1
    }

private fun restoreConfiguredHost(context: Context): Boolean {
    val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val host = preferences.getString(HOST, null) ?: return false
    if (!preferences.getBoolean(FALLBACK_ACTIVE, false)) return false
    return runBlocking(Dispatchers.IO) {
        applyPrivateDnsOnIo(context, host, preserveFallbackHost = false)
    }
}

private fun startPrivateDnsMonitoring(context: Context) {
    val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return
    synchronized(privateDnsCallbackLock) {
        if (privateDnsCallback != null) return
        val requested =
            object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(
                    network: Network,
                    capabilities: NetworkCapabilities,
                ) {
                    val captive = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
                    val validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    val appContext = context.applicationContext
                    val fallbackActive =
                        appContext
                            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                            .getBoolean(FALLBACK_ACTIVE, false)
                    when {
                        PrivateDnsManager.shouldFallback(captive, validated) && !fallbackActive -> {
                            fallbackToOpportunistic(appContext)
                        }
                        PrivateDnsManager.shouldRestore(fallbackActive, validated) -> {
                            if (!restoreConfiguredHost(appContext)) enqueuePrivateDnsRestore(appContext)
                        }
                    }
                }
            }
        runCatching {
            // `registerDefaultNetworkCallback`, not `registerNetworkCallback` against a
            // hand-built request: a captive portal is a property of the *default* network, and
            // a request that matches some other transport never fires for it (R10-NET-02).
            connectivity.registerDefaultNetworkCallback(requested)
            privateDnsCallback = requested
        }.onFailure {
            CaptureLog.forContext(context).record(
                "DO_PRIVATE_DNS_MONITOR_FAILED",
                "Private DNS captive-portal monitoring could not be registered",
            )
        }
    }
}

private fun stopPrivateDnsMonitoring(context: Context) {
    val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return
    synchronized(privateDnsCallbackLock) {
        privateDnsCallback?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
        privateDnsCallback = null
    }
}

private fun enqueuePrivateDnsRestore(
    context: Context,
    delayMillis: Long = PrivateDnsManager.FALLBACK_DELAY_MS,
) {
    val request =
        OneTimeWorkRequestBuilder<PrivateDnsRestoreWorker>()
            .setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
            .setConstraints(
                Constraints
                    .Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            ).setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
    WorkManager.getInstance(context).enqueueUniqueWork(RESTORE_WORK, ExistingWorkPolicy.KEEP, request)
}

private fun clearFallbackState(context: Context) {
    context
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .edit()
        .remove(HOST)
        .remove(FALLBACK_ACTIVE)
        .remove(FALLBACK_BUDGET)
        .remove(FALLBACK_WINDOW_STARTED)
        .remove(FALLBACK_COUNT)
        .apply()
    runCatching { WorkManager.getInstance(context).cancelUniqueWork(RESTORE_WORK) }
}

class PrivateDnsRestoreWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result =
        withContext(Dispatchers.IO) {
            if (!DeviceOwnerGuard.isOwner(applicationContext)) return@withContext Result.success()
            // A break-glass window is the one downgrade with a deadline of its own. When it is
            // over, the locked host goes back now instead of waiting out the captive-portal
            // ceiling below (R12-A8-07).
            if (DnsPause.resumeExpiredIfDue(applicationContext)) {
                restorePrivateDnsForWorker(applicationContext)
            }
            // The ceiling decides, not the network. A captive portal that never validates can
            // hold a phone downgraded forever if the only exit is `Result.retry()` behind a
            // validated-network check (R10-NET-02).
            val action = privateDnsFallbackAction(applicationContext)
            when (action) {
                PrivateDnsManager.FallbackAction.NONE ->
                    Result.success()
                PrivateDnsManager.FallbackAction.RESTORE ->
                    if (restorePrivateDnsForWorker(applicationContext)) Result.success() else Result.retry()
                PrivateDnsManager.FallbackAction.RESTORE_AT_CEILING -> {
                    val restored = restorePrivateDnsForWorker(applicationContext)
                    if (!restored) {
                        CaptureLog.forContext(applicationContext).record(
                            "DO_PRIVATE_DNS_CEILING_RESTORE_FAILED",
                            "Private DNS restore failed at the monotonic fallback ceiling",
                        )
                    }
                    // Do not let WorkManager retry forever after the deterministic ceiling. The
                    // next Device Owner reconciliation will retry the locked host.
                    Result.success()
                }
                PrivateDnsManager.FallbackAction.WAIT -> Result.retry()
            }
        }
}

/** What the stored downgrade says to do now, with the monotonic clock read through. */
private fun privateDnsFallbackAction(context: Context): PrivateDnsManager.FallbackAction {
    val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val active = preferences.getBoolean(FALLBACK_ACTIVE, false)
    if (!active) return PrivateDnsManager.FallbackAction.NONE
    // A break-glass pause stores the window it was asked for; a captive portal has none and
    // keeps the design's ceiling.
    val ceiling = preferences.getLong(FALLBACK_BUDGET, PrivateDnsManager.CEILING_MS)
    // A missing start means an older build wrote the flag; there is no window to honour, so the
    // ceiling is treated as reached rather than reset.
    val started = preferences.getLong(FALLBACK_STARTED, Long.MIN_VALUE / 2)
    return PrivateDnsManager.fallbackAction(
        fallbackActive = true,
        startedElapsedMs = started,
        nowElapsedMs = android.os.SystemClock.elapsedRealtime(),
        validated = hasValidatedNetworkForWorker(context),
        ceilingMs = ceiling,
    )
}

private fun hasValidatedNetworkForWorker(context: Context): Boolean =
    runCatching {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = connectivity.activeNetwork ?: return false
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return false
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(false)

private fun restorePrivateDnsForWorker(context: Context): Boolean =
    runCatching {
        val preferences = context.getSharedPreferences("private_dns_manager", Context.MODE_PRIVATE)
        if (!preferences.getBoolean("fallback_active", false)) return false
        val host = preferences.getString("locked_host", null) ?: return false
        PrivateDnsManager.apply(context, host)
    }.getOrDefault(false)

object AlwaysOnVpnCoordinator {
    fun effectiveLockdownAllowlist(
        configured: Set<String>,
        lockdown: Boolean,
    ): Set<String> = if (lockdown) configured + "com.jeffers.phonediary" else emptySet()

    fun apply(
        context: Context,
        vpnPackage: String?,
        lockdown: Boolean,
        configuredAllowlist: Set<String>,
        /**
         * The certificate digest the policy pins for [vpnPackage] (R12-AN-03).
         *
         * Required whenever a package is configured. A package name is not an identity, and
         * lockdown hands the phone's whole network path to whatever is installed under that
         * name — so an unpinned VPN is refused rather than activated.
         */
        expectedSignerSha256: String?,
    ): Boolean {
        if (!DeviceOwnerGuard.isOwner(context)) return false
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        val admin = PhoneDiaryAdmin.component(context)
        if (vpnPackage != null) {
            val installed =
                runCatching { context.packageManager.getPackageInfo(vpnPackage, 0) }.isSuccess
            val signers = if (installed) VpnSigner.signerDigests(context, vpnPackage) else emptyList()
            val verdict = VpnSigner.verdict(expectedSignerSha256, signers)
            if (!verdict.accepted) {
                CaptureLog.forContext(context).record(
                    "DO_VPN_POLICY_REFUSED",
                    "Always-on VPN $vpnPackage not activated: ${verdict.reason}",
                )
                return false
            }
        }
        val allowlist = effectiveLockdownAllowlist(configuredAllowlist, lockdown)
        manager.setAlwaysOnVpnPackage(admin, vpnPackage, lockdown, allowlist)
        val applied =
            runCatching {
                manager.getAlwaysOnVpnPackage(admin) == vpnPackage &&
                    manager.isAlwaysOnVpnLockdownEnabled(admin) == lockdown &&
                    manager.getAlwaysOnVpnLockdownWhitelist(admin) == allowlist
            }.getOrDefault(false)
        CaptureLog.forContext(context).record(
            "DO_VPN_POLICY_APPLIED",
            if (vpnPackage == null) "Always-on VPN cleared" else "Always-on VPN: $vpnPackage; lockdown=$lockdown",
        )
        return applied
    }

    /**
     * Pins Phone Diary's own local DNS VpnService as Always-On VPN when `web_filter.enabled`
     * is true and no third-party Always-On VPN is configured. Uses `lockdown = false` so
     * non-DNS traffic and Wi-Fi captive portals continue to operate normally.
     */
    fun applyLocalWebFilter(context: Context): Boolean {
        if (!DeviceOwnerGuard.isOwner(context)) return false
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        val admin = PhoneDiaryAdmin.component(context)
        val selfPackage = context.packageName
        manager.setAlwaysOnVpnPackage(admin, selfPackage, false, emptySet())
        val applied =
            runCatching {
                manager.getAlwaysOnVpnPackage(admin) == selfPackage &&
                    !manager.isAlwaysOnVpnLockdownEnabled(admin)
            }.getOrDefault(false)
        CaptureLog.forContext(context).record(
            "DO_LOCAL_WEB_FILTER_VPN_APPLIED",
            "Always-on local DNS filter VPN pinned to $selfPackage",
        )
        return applied
    }
}

object FrpPolicyManager {
    fun normalizedAccounts(accounts: List<String>): List<String> =
        accounts
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()

    fun apply(
        context: Context,
        accounts: List<String>,
    ): Boolean {
        if (!DeviceOwnerGuard.isOwner(context)) return false
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        val admin = PhoneDiaryAdmin.component(context)
        val normalized = normalizedAccounts(accounts)
        val policy =
            if (normalized.isEmpty()) {
                null
            } else {
                android.app.admin.FactoryResetProtectionPolicy
                    .Builder()
                    .setFactoryResetProtectionAccounts(normalized)
                    .setFactoryResetProtectionEnabled(true)
                    .build()
            }
        manager.setFactoryResetProtectionPolicy(admin, policy)
        val restored = manager.getFactoryResetProtectionPolicy(admin)
        val applied =
            if (normalized.isEmpty()) {
                restored == null || !restored.isFactoryResetProtectionEnabled
            } else {
                restored?.isFactoryResetProtectionEnabled == true &&
                    restored.factoryResetProtectionAccounts == normalized
            }
        CaptureLog.forContext(context).record(
            "DO_FRP_POLICY_UPDATED",
            if (normalized.isEmpty()) {
                "Factory reset protection cleared"
            } else {
                "Factory reset protection enabled for " +
                    "${normalized.size} parent account(s)"
            },
        )
        return applied
    }
}
