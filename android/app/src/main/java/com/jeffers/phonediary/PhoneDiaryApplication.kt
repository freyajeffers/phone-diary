package com.jeffers.phonediary

import android.app.Application
import com.jeffers.phonediary.admin.AdminDeviceOwnerActions
import com.jeffers.phonediary.admin.ZeroTouchHandoff
import com.jeffers.phonediary.data.DiaryEnvironment
import com.jeffers.phonediary.data.PinnedSigningKeys
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.guard.DeviceOwner
import com.jeffers.phonediary.guard.SyncWake
import com.jeffers.phonediary.guard.Syncs
import com.jeffers.phonediary.guard.UpdateSchedule
import com.jeffers.phonediary.guard.Updates
import com.jeffers.phonediary.pairing.ZeroTouchPairWorker
import com.jeffers.phonediary.sync.SyncWorker
import com.jeffers.phonediary.update.SelfUpdateScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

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
        DiaryEnvironment.install(
            url = BuildConfig.SUPABASE_URL,
            anonKey = BuildConfig.SUPABASE_ANON_KEY,
            portalUrl = BuildConfig.PORTAL_URL,
        )
        // Installed before anything can accept a policy: the pin is what makes a key id a
        // key, and a policy verified through the trust-on-first-use fallback because this
        // ran late would have taught the phone the wrong key for good (R12-A2-02).
        PinnedSigningKeys.install(PinnedSigningKeys.parse(BuildConfig.PINNED_SIGNING_KEYS))
        DeviceOwner.install(AdminDeviceOwnerActions)
        Syncs.install(SyncWake { context -> SyncWorker.runNow(context) })
        Updates.install(UpdateSchedule { context -> SelfUpdateScheduler.ensurePeriodic(context) })
        // A scanned provisioning QR is staged by :feature-admin and spent by the worker; the
        // bridge is installed here because pairing needs this module's enrollment path.
        ZeroTouchHandoff.install(ZeroTouchPairWorker.handoff)

        // Open the encrypted store, and import the legacy JSON files it replaces, before a
        // collector needs it. The first open also unwraps the key and runs the cutover, and
        // doing that from a notification receiver would put a Keystore call and a migration
        // on the main thread at the worst possible moment. Failures are deliberately
        // swallowed here: the store reports its own state and every caller fails closed.
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { DiaryDatabase.get(this@PhoneDiaryApplication) }
        }
    }
}
