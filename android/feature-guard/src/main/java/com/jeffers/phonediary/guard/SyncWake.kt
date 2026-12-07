package com.jeffers.phonediary.guard

import android.content.Context

/**
 * Asks the sync engine for one immediate pass.
 *
 * The block screen polls while it is open: a parent's answer arrives as a command or a
 * time-request row, and the child is waiting in front of it. The sync engine depends on
 * this module (it applies commands into it), so the call has to travel the other way
 * through a function the app installs — otherwise this module and `:app` would depend on
 * each other.
 */
fun interface SyncWake {
    suspend fun runNow(context: Context)
}

/** The installed wake-up, or a no-op on a process that has not installed one. */
object Syncs {
    @Volatile
    private var wake: SyncWake = SyncWake { }

    fun install(wake: SyncWake) {
        this.wake = wake
    }

    suspend fun runNow(context: Context) = wake.runNow(context)
}
