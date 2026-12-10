package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.app.admin.SystemUpdateInfo
import android.app.admin.SystemUpdatePolicy
import android.content.Context
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.ManagedDevicePolicy.DailyWindow
import com.jeffers.phonediary.data.ManagedDevicePolicyGuardrails
import com.jeffers.phonediary.data.ManagedDevicePolicyGuardrails.OsUpdateMode
import com.jeffers.phonediary.data.ManagedDevicePolicyGuardrails.OsUpdatePolicy
import java.time.LocalTime

/**
 * When Android may install its own updates.
 *
 * This is the one control whose absence a family cannot see: a phone left on the automatic
 * policy installs a system update whenever the OEM pushed it, which on a school morning is
 * "the phone restarted during a lesson" and at night is fine. The window keeps installs in
 * the hours it names; the freeze holds them until a parent lifts it. Neither affects app
 * updates — those are the self-updater's business in `:core-data`.
 */
object OsUpdateControl {
    const val DAY_MILLIS: Long = 24L * 60L * 60L * 1000L

    /** The minutes-past-midnight pair Android takes, or null when the pair is not usable. */
    fun windowMinutes(window: DailyWindow): Pair<Int, Int>? {
        val start = window.start.toMinuteOfDay()
        val end = window.end.toMinuteOfDay()
        if (start == end) return null
        if (start % ManagedDevicePolicyGuardrails.WINDOW_STEP_MINUTES != 0) return null
        if (end % ManagedDevicePolicyGuardrails.WINDOW_STEP_MINUTES != 0) return null
        return start to end
    }

    /** The policy object for a mode, or null when a windowed policy has no usable window. */
    fun policyFor(update: OsUpdatePolicy): SystemUpdatePolicy? =
        when (update.mode) {
            OsUpdateMode.AUTOMATIC -> SystemUpdatePolicy.createAutomaticInstallPolicy()
            OsUpdateMode.FREEZE -> SystemUpdatePolicy.createPostponeInstallPolicy()
            OsUpdateMode.WINDOWED -> {
                val minutes = windowMinutes(update.effectiveWindow())
                if (minutes == null) {
                    null
                } else {
                    SystemUpdatePolicy.createWindowedInstallPolicy(minutes.first, minutes.second)
                }
            }
        }

    /**
     * Applies the install policy and reads it back.
     *
     * A windowed policy whose times cannot be expressed falls back to the default overnight
     * window rather than failing: the value came from a signed policy, the fallback is the
     * one the plan names, and refusing would leave the phone on "install whenever" — the
     * state the setting exists to leave.
     */
    fun apply(
        context: Context,
        update: OsUpdatePolicy,
    ): Boolean {
        if (!DeviceOwnerGuard.isOwner(context)) return false
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        val admin = PhoneDiaryAdmin.component(context)
        val requested =
            policyFor(update)
                ?: policyFor(OsUpdatePolicy(mode = OsUpdateMode.WINDOWED))
                ?: return false
        return runCatching {
            manager.setSystemUpdatePolicy(admin, requested)
            val applied = manager.getSystemUpdatePolicy()
            val matches = samePolicy(applied, requested)
            CaptureLog.forContext(context).record(
                "DO_OS_UPDATE_APPLIED",
                "${describePolicy(applied)}; verified=$matches",
            )
            matches
        }.getOrDefault(false)
    }

    /** Returns Android to its own default, which is to install when it likes. */
    fun clear(context: Context): Boolean {
        if (!DeviceOwnerGuard.isOwner(context)) return false
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        return runCatching {
            // A null policy is how this API clears one; there is no separate "clear" call.
            manager.setSystemUpdatePolicy(PhoneDiaryAdmin.component(context), null)
            manager.getSystemUpdatePolicy() == null
        }.getOrDefault(false)
    }

    /**
     * Whether a pending security patch has been waiting longer than the policy allows.
     *
     * `SECURITY_PATCH_STATE_TRUE` is the platform saying "this update carries a security
     * fix"; `UNKNOWN` and `FALSE` are not a reason to tell a parent their phone is behind,
     * and a zero receive time means the platform did not say when it arrived.
     */
    fun isStale(
        receivedAtMillis: Long,
        securityPatchState: Int,
        nowMillis: Long,
        staleAfterDays: Int,
    ): Boolean {
        if (securityPatchState != SystemUpdateInfo.SECURITY_PATCH_STATE_TRUE) return false
        if (receivedAtMillis <= 0L) return false
        return nowMillis - receivedAtMillis >= staleAfterDays * DAY_MILLIS
    }

    /** Days a pending update has been waiting, or null when nothing is pending. */
    fun pendingAgeDays(
        receivedAtMillis: Long,
        nowMillis: Long,
    ): Long {
        if (receivedAtMillis <= 0L) return 0L
        return ((nowMillis - receivedAtMillis) / DAY_MILLIS).coerceAtLeast(0L)
    }

    /** The sentence the child's status screen shows for the install policy. */
    fun describePolicy(policy: SystemUpdatePolicy?): String =
        when (policy?.policyType) {
            null -> "Android decides when to install updates"
            SystemUpdatePolicy.TYPE_INSTALL_AUTOMATIC -> "updates install automatically"
            SystemUpdatePolicy.TYPE_POSTPONE -> "updates frozen until a parent lifts the freeze"
            SystemUpdatePolicy.TYPE_INSTALL_WINDOWED ->
                "updates install between ${clock(policy.installWindowStart)} and ${clock(policy.installWindowEnd)}"
            else -> "Android decides when to install updates"
        }

    /** The pending-patch sentence, or "" when nothing is waiting or it is not yet late. */
    fun pendingSentence(
        context: Context,
        update: OsUpdatePolicy?,
        nowMillis: Long,
    ): String {
        if (!DeviceOwnerGuard.isOwner(context)) return ""
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return ""
        val info =
            runCatching {
                manager.getPendingSystemUpdate(PhoneDiaryAdmin.component(context))
            }.getOrNull() ?: return ""
        val staleAfterDays = update?.staleAfterDays ?: ManagedDevicePolicyGuardrails.DEFAULT_STALE_AFTER_DAYS
        val stale =
            isStale(
                receivedAtMillis = info.receivedTime,
                securityPatchState = info.securityPatchState,
                nowMillis = nowMillis,
                staleAfterDays = staleAfterDays,
            )
        if (!stale) return ""
        val days = pendingAgeDays(info.receivedTime, nowMillis)
        CaptureLog.forContext(context).record(
            "DO_OS_UPDATE_PENDING",
            "A security patch has waited $days day(s)",
        )
        return "A security patch has been waiting $days day(s)"
    }

    private fun samePolicy(
        applied: SystemUpdatePolicy?,
        requested: SystemUpdatePolicy,
    ): Boolean {
        if (applied == null) return false
        if (applied.policyType != requested.policyType) return false
        if (requested.policyType != SystemUpdatePolicy.TYPE_INSTALL_WINDOWED) return true
        return applied.installWindowStart == requested.installWindowStart &&
            applied.installWindowEnd == requested.installWindowEnd
    }
}

private fun clock(minutes: Int): String {
    val normalized = ((minutes % 1440) + 1440) % 1440
    // Locale.ROOT: this is a clock reading the screen shows, and a locale that writes its own
    // digits would render "02:00" as something the sentence around it does not describe.
    return String.format(java.util.Locale.ROOT, "%02d:%02d", normalized / 60, normalized % 60)
}

private fun LocalTime.toMinuteOfDay(): Int = hour * 60 + minute
