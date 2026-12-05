package com.jeffers.phonediary.update

import android.content.Context
import com.jeffers.phonediary.admin.DeviceOwnerGuard

/** WorkManager registration for owner-only background updates. */
object SelfUpdateScheduler {
    const val UNIQUE_WORK = "pd_self_update_periodic"
    const val APP_OPEN_CHECK_ENABLED = true

    fun shouldSchedule(isOwner: Boolean): Boolean = isOwner

    fun shouldStartAppOpenCheck(isChecking: Boolean): Boolean = !isChecking

    /** Device Owner phones update silently in the background rather than prompting the child. */
    fun shouldPromptOnAppOpen(
        isOwner: Boolean,
        isChecking: Boolean,
    ): Boolean = !isOwner && shouldStartAppOpenCheck(isChecking)

    fun ensurePeriodic(context: Context) {
        if (!shouldSchedule(DeviceOwnerGuard.isOwner(context))) return
        SilentUpdaterWorker.enqueuePeriodic(context)
    }
}
