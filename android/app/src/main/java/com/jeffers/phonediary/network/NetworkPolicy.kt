package com.jeffers.phonediary.network

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.net.IDN
import java.util.concurrent.TimeUnit

private const val PREFS = "private_dns_manager"
private const val HOST = "locked_host"
private const val FALLBACK_ACTIVE = "fallback_active"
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

object PrivateDnsManager {
    const val FALLBACK_DELAY_MS = 15L * 60L * 1000L

    private val label = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")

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
    val host = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(HOST, null) ?: return
    if (!DeviceOwnerGuard.isOwner(context)) return
    val applied = runBlocking(Dispatchers.IO) { applyPrivateDnsOnIo(context, null, preserveFallbackHost = true) }
    if (!applied) return
    context
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .edit()
        .putString(HOST, host)
        .putBoolean(FALLBACK_ACTIVE, true)
        .apply()
    CaptureLog.forContext(context).record(
        "DO_PRIVATE_DNS_FALLBACK",
        "Private DNS temporarily returned to automatic mode for captive portal access",
    )
    enqueuePrivateDnsRestore(context)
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
            connectivity.registerNetworkCallback(
                NetworkRequest
                    .Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(),
                requested,
            )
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

private fun enqueuePrivateDnsRestore(context: Context) {
    val request =
        OneTimeWorkRequestBuilder<PrivateDnsRestoreWorker>()
            .setInitialDelay(PrivateDnsManager.FALLBACK_DELAY_MS, TimeUnit.MILLISECONDS)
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
            if (!hasValidatedNetworkForWorker(applicationContext)) return@withContext Result.retry()
            if (restorePrivateDnsForWorker(applicationContext)) Result.success() else Result.retry()
        }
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
    ): Boolean {
        if (!DeviceOwnerGuard.isOwner(context)) return false
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        val admin = PhoneDiaryAdmin.component(context)
        if (vpnPackage != null) {
            runCatching { context.packageManager.getPackageInfo(vpnPackage, 0) }
                .getOrElse { throw IllegalArgumentException("VPN package is not installed") }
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
