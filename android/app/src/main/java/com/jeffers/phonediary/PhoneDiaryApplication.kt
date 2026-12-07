package com.jeffers.phonediary

import android.app.Application
import com.jeffers.phonediary.admin.AdminDeviceOwnerActions
import com.jeffers.phonediary.data.DiaryEnvironment
import com.jeffers.phonediary.guard.DeviceOwner
import com.jeffers.phonediary.guard.SyncWake
import com.jeffers.phonediary.guard.Syncs
import com.jeffers.phonediary.guard.UpdateSchedule
import com.jeffers.phonediary.guard.Updates
import com.jeffers.phonediary.sync.SyncWorker
import com.jeffers.phonediary.update.SelfUpdateScheduler

/**
 * The composition root.
 *
 * The app is split into modules that point one way — `:app` knows `:feature-admin`, which
 * knows `:feature-guard`, which knows `:core-data` and `:core-ui` — so the few things a
 * lower module needs from a higher one are interfaces it declares and this class fills in.
 *
 * It is an `Application` rather than a set of lazy initialisers because the platform
 * guarantees `onCreate` runs before any service, receiver or activity in the process.
 * The accessibility service is built by the system, not by us, and it enforces a limit the
 * moment a window changes: if the bridge were still empty then, a Device Owner phone would
 * fall back to the overlay path and a pause would not survive split-screen.
 */
class PhoneDiaryApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        DiaryEnvironment.install(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY)
        DeviceOwner.install(AdminDeviceOwnerActions)
        Syncs.install(SyncWake { context -> SyncWorker.runNow(context) })
        Updates.install(UpdateSchedule { context -> SelfUpdateScheduler.ensurePeriodic(context) })
    }
}
