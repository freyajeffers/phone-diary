package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.app.admin.WifiSsidPolicy
import android.content.Context
import android.net.wifi.WifiSsid
import android.os.Build
import androidx.annotation.RequiresApi
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.ManagedDevicePolicyGuardrails.NetworkGuardrails
import com.jeffers.phonediary.data.ManagedDevicePolicyGuardrails.WifiSecurityFloor
import java.nio.charset.StandardCharsets

/**
 * The wireless floor: which networks may be joined, and which settings may be changed.
 *
 * Two kinds of control live here because they answer one question — "what can this phone's
 * radio do". The security floor and the SSID allowlist are platform calls added in Android
 * 13; the five user restrictions work on every release this app supports. A floor is only
 * meaningful together with the restriction that stops the child removing the network it
 * applies to, which is why they are applied and read back as one unit.
 */
object WifiGuardrails {
    /** What applying the wireless floor did, in a form the caller cannot misread as "done". */
    enum class Outcome {
        /** The floor and the allowlist were written and read back unchanged. */
        APPLIED,

        /** This Android release has no network-policy call; the restrictions still applied. */
        UNSUPPORTED,

        /** The platform refused, or kept a different value than the one written. */
        FAILED,
    }

    /** The platform value for each floor; `OPEN` is the reset value, not an absence. */
    fun securityLevel(floor: WifiSecurityFloor): Int =
        when (floor) {
            WifiSecurityFloor.OPEN -> DevicePolicyManager.WIFI_SECURITY_OPEN
            WifiSecurityFloor.PERSONAL -> DevicePolicyManager.WIFI_SECURITY_PERSONAL
            WifiSecurityFloor.ENTERPRISE -> DevicePolicyManager.WIFI_SECURITY_ENTERPRISE_EAP
        }

    /** The user restrictions this block turns on, with no state of their own to keep. */
    fun restrictions(guardrails: NetworkGuardrails?): Set<String> =
        buildSet {
            if (guardrails == null) return@buildSet
            if (guardrails.lockWifiConfig) add(DeviceOwnerRestrictions.ADD_WIFI_CONFIG)
            if (guardrails.lockAirplaneMode) add(DeviceOwnerRestrictions.AIRPLANE_MODE)
            if (guardrails.lockDataRoaming) add(DeviceOwnerRestrictions.DATA_ROAMING)
            if (guardrails.lockMobileNetworkConfig) add(DeviceOwnerRestrictions.CONFIG_MOBILE_NETWORKS)
            if (guardrails.lockLocationConfig) add(DeviceOwnerRestrictions.CONFIG_LOCATION)
        }

    /**
     * The sentence the child's status screen shows.
     *
     * Written from the platform's own read-back rather than the policy, because the screen
     * answers "what is true now" — a policy the phone refused must not read as active.
     */
    fun describe(
        floor: Int,
        allowedNetworks: Int,
    ): String {
        val parts = mutableListOf<String>()
        parts +=
            when (floor) {
                DevicePolicyManager.WIFI_SECURITY_PERSONAL -> "Wi-Fi needs a password"
                DevicePolicyManager.WIFI_SECURITY_ENTERPRISE_EAP,
                DevicePolicyManager.WIFI_SECURITY_ENTERPRISE_192,
                -> "Wi-Fi needs a managed (enterprise) network"
                else -> "Wi-Fi security: no floor"
            }
        if (allowedNetworks > 0) parts += "$allowedNetworks allowed network(s)"
        return parts.joinToString(" · ")
    }

    /**
     * Applies the floor and the allowlist, then reads both back.
     *
     * A release without the Android 13 network-policy calls answers [Outcome.UNSUPPORTED]
     * rather than failing: the five user restrictions beside it do work on every supported
     * release, and refusing the whole hardening pass would leave the phone with no policy at
     * all — strictly worse than a floor that could not be set. The limitation is recorded,
     * so the child's receipt says what happened instead of claiming a floor is in force.
     * A genuine refusal or a value the platform changed answers [Outcome.FAILED].
     */
    fun apply(
        context: Context,
        guardrails: NetworkGuardrails,
    ): Outcome {
        if (!DeviceOwnerGuard.isOwner(context)) return Outcome.FAILED
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return Outcome.FAILED
        // The API-level guard is the platform comparison itself, so lint and a reader see the
        // same fact: every call below arrived in Android 13, which is this build's floor
        // (`minSdk` 33), so on a supported phone the branch is the platform's own answer
        // rather than a compatibility path.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            CaptureLog.forContext(context).record(
                "DO_WIFI_GUARDRAILS_UNSUPPORTED",
                "This Android release has no Wi-Fi security floor or SSID policy",
            )
            return Outcome.UNSUPPORTED
        }
        val expectedFloor = securityLevel(guardrails.minWifiSecurity)
        return runCatching {
            manager.setMinimumRequiredWifiSecurityLevel(expectedFloor)
            manager.setWifiSsidPolicy(ssidPolicy(guardrails.wifiSsidAllowlist))
            val floor = manager.getMinimumRequiredWifiSecurityLevel()
            val current = manager.getWifiSsidPolicy()
            val names = current?.ssids.orEmpty()
            val ssids = names.map { it.toString() }.toSet()
            val floorApplied = floor == expectedFloor
            val ssidApplied = ssids == guardrails.wifiSsidAllowlist
            CaptureLog.forContext(context).record(
                "DO_WIFI_GUARDRAILS_APPLIED",
                "floor=$floor ($expectedFloor expected); ${ssids.size} allowed network(s); " +
                    "verified=${floorApplied && ssidApplied}",
            )
            if (floorApplied && ssidApplied) Outcome.APPLIED else Outcome.FAILED
        }.getOrDefault(Outcome.FAILED)
    }

    /** Returns the phone to the platform default: no floor, every network allowed. */
    fun clear(context: Context): Boolean {
        if (!DeviceOwnerGuard.isOwner(context)) return false
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return runCatching {
            manager.setMinimumRequiredWifiSecurityLevel(DevicePolicyManager.WIFI_SECURITY_OPEN)
            manager.setWifiSsidPolicy(null)
            manager.getMinimumRequiredWifiSecurityLevel() == DevicePolicyManager.WIFI_SECURITY_OPEN &&
                manager.getWifiSsidPolicy() == null
        }.getOrDefault(false)
    }

    /**
     * The allowlist as a policy object, or null when every network is allowed.
     *
     * `WifiSsid.fromBytes` and the policy object itself are Android 13. The annotation keeps
     * that fact with the function; the only caller has already checked the release.
     */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun ssidPolicy(allowlist: Set<String>): WifiSsidPolicy? {
        if (allowlist.isEmpty()) return null
        val ssids = allowlist.map { name -> WifiSsid.fromBytes(name.toByteArray(StandardCharsets.UTF_8)) }.toSet()
        return WifiSsidPolicy(WifiSsidPolicy.WIFI_SSID_POLICY_TYPE_ALLOWLIST, ssids)
    }
}
