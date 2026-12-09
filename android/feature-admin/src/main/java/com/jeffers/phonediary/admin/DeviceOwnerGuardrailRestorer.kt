package com.jeffers.phonediary.admin

import android.content.Context
import com.jeffers.phonediary.data.CaptureLog

/**
 * Releases the three settings that only exist while this app is the Device Owner.
 *
 * Offboarding is the one moment these controls can be taken off, and the last one: once
 * `clearDeviceOwnerApp()` returns, there is no call left that can remove an application
 * restriction, a Wi-Fi security floor or a system update policy. A phone that reported
 * "stop managing this phone" and kept incognito blocked, a password-only Wi-Fi floor and a
 * frozen update channel would be a phone still managed by an app that says it is not.
 *
 * Each release is attempted even when an earlier one failed: the errors are collected, not
 * short-circuited, because a browser bundle that could not be cleared must not stop the
 * update policy from being lifted. The caller refuses to clear ownership when any of them
 * failed, so the failure is visible rather than silent.
 */
object DeviceOwnerGuardrailRestorer {
    fun release(context: Context): List<String> {
        if (!DeviceOwnerGuard.isOwner(context)) return listOf("not_device_owner")
        val errors = mutableListOf<String>()
        runCatching { ManagedBrowserRestrictions.clear(context) }
            .onFailure { errors += "release_browser_policy" }
        runCatching {
            if (!WifiGuardrails.clear(context)) errors += "release_wifi_guardrails"
        }.onFailure { errors += "release_wifi_guardrails" }
        runCatching {
            if (!OsUpdateControl.clear(context)) errors += "release_os_update_policy"
        }.onFailure { errors += "release_os_update_policy" }
        if (errors.isEmpty()) {
            CaptureLog.forContext(context).record(
                "DO_GUARDRAILS_RELEASED",
                "Browser, wireless and update controls released before ownership removal",
            )
        }
        return errors
    }
}
