package com.jeffers.phonediary.guard

import android.content.Context

/**
 * The owner-only update schedule, as the boot receiver needs it.
 *
 * The self-updater lives in `:app`. The boot and unlock receiver lives here, because it
 * is also what tells the guard the screen went dark. The call therefore travels back up
 * through a function the app installs at process start.
 */
fun interface UpdateSchedule {
    fun ensurePeriodic(context: Context)
}

/** The installed schedule, or a no-op on a process that has not installed one. */
object Updates {
    @Volatile
    private var schedule: UpdateSchedule = UpdateSchedule { }

    fun install(schedule: UpdateSchedule) {
        this.schedule = schedule
    }

    fun ensurePeriodic(context: Context) = schedule.ensurePeriodic(context)
}
