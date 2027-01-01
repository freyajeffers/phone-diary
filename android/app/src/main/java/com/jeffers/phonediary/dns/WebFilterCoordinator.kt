package com.jeffers.phonediary.dns

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.util.Log
import com.jeffers.phonediary.admin.DeviceOwnerGuard
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PolicyStore

/**
 * Reconciles the local DNS [LocalDnsVpnService] with the signed policy in [PolicyStore].
 *
 * Respects mutual exclusion with any third-party Always-On VPN configured in `device_owner`,
 * and records when VPN consent is required on non-Device-Owner installs so Settings can prompt
 * the user with a clear explanation before requesting Android VPN permission.
 */
object WebFilterCoordinator {
    private const val TAG = "WebFilterCoordinator"

    fun needsVpnConsent(context: Context): Boolean {
        val policy = PolicyStore(context).webFilterPolicy()
        if (!policy.enabled) return false
        if (hasExternalAlwaysOnVpn(context)) return false
        if (DeviceOwnerGuard.isOwner(context)) return false
        return VpnService.prepare(context) != null
    }

    fun reconcile(context: Context) {
        val appContext = context.applicationContext
        val policy = PolicyStore(appContext).webFilterPolicy()
        if (!policy.enabled || hasExternalAlwaysOnVpn(appContext)) {
            stop(appContext)
            return
        }

        val prepareIntent = VpnService.prepare(appContext)
        if (prepareIntent != null && !DeviceOwnerGuard.isOwner(appContext)) {
            CaptureLog.forContext(appContext).record(
                "WEB_FILTER_VPN_PERMISSION_REQUIRED",
                "Local DNS domain filter is enabled in policy and awaiting Android VPN consent",
            )
            return
        }

        startOrReload(appContext)
    }

    fun startOrReload(context: Context) {
        val intent =
            Intent(context, LocalDnsVpnService::class.java).apply {
                action = LocalDnsVpnService.ACTION_START_OR_RELOAD
            }
        runCatching { context.startService(intent) }
            .onFailure { error -> Log.w(TAG, "could not start LocalDnsVpnService", error) }
    }

    fun stop(context: Context) {
        val intent =
            Intent(context, LocalDnsVpnService::class.java).apply {
                action = LocalDnsVpnService.ACTION_STOP
            }
        runCatching { context.startService(intent) }
            .onFailure { error -> Log.w(TAG, "could not stop LocalDnsVpnService", error) }
    }

    private fun hasExternalAlwaysOnVpn(context: Context): Boolean {
        val body = PolicyStore(context).load()?.body ?: return false
        val managed = ManagedDevicePolicy.parse(body) ?: return false
        val vpnPkg = managed.vpnPackage?.trim().orEmpty()
        return vpnPkg.isNotEmpty() && vpnPkg != context.packageName
    }
}
