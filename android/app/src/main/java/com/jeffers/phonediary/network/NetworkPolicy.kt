package com.jeffers.phonediary.network

import android.app.admin.DevicePolicyManager
import android.content.Context
import com.jeffers.phonediary.admin.DeviceOwnerGuard
import com.jeffers.phonediary.admin.PhoneDiaryAdmin
import com.jeffers.phonediary.data.CaptureLog
import java.net.IDN

object PrivateDnsManager {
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

    fun apply(
        context: Context,
        host: String?,
    ): Boolean {
        if (!DeviceOwnerGuard.isOwner(context)) return false
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        val admin = PhoneDiaryAdmin.component(context)
        if (host == null) {
            manager.setGlobalPrivateDnsModeOpportunistic(admin)
            CaptureLog.forContext(context).record("DO_PRIVATE_DNS_CLEARED", "Private DNS returned to automatic mode")
            return true
        }
        require(isValidHostname(host)) { "private DNS host is not a valid RFC 1123 hostname" }
        val result = manager.setGlobalPrivateDnsModeSpecifiedHost(admin, host)
        val applied =
            result == DevicePolicyManager.PRIVATE_DNS_SET_NO_ERROR &&
                runCatching {
                    manager.getGlobalPrivateDnsMode(admin) == DevicePolicyManager.PRIVATE_DNS_MODE_PROVIDER_HOSTNAME &&
                        manager.getGlobalPrivateDnsHost(admin) == host
                }.getOrDefault(false)
        CaptureLog.forContext(context).record("DO_PRIVATE_DNS_SET", "Private DNS locked to $host (result=$result)")
        return applied
    }
}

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
