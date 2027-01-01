package com.jeffers.phonediary

import android.app.Application
import com.jeffers.phonediary.admin.AdminDeviceOwnerActions
import com.jeffers.phonediary.admin.IdentityPushClear
import com.jeffers.phonediary.admin.PolicyDriftScheduler
import com.jeffers.phonediary.admin.PushEndpointHandoff
import com.jeffers.phonediary.admin.ZeroTouchHandoff
import com.jeffers.phonediary.apps.QuarantineController
import com.jeffers.phonediary.comms.AndroidCommsObservers
import com.jeffers.phonediary.consent.ConsentPreferences
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.CollectionGate
import com.jeffers.phonediary.data.CollectionGateStore
import com.jeffers.phonediary.data.DiaryEnvironment
import com.jeffers.phonediary.data.PinnedSigningKeys
import com.jeffers.phonediary.data.SplitCustodyStore
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.guard.CommsObservers
import com.jeffers.phonediary.guard.DeviceOwner
import com.jeffers.phonediary.guard.DnsPause
import com.jeffers.phonediary.guard.ParentDnsPause
import com.jeffers.phonediary.guard.ParentDnsResume
import com.jeffers.phonediary.guard.SyncWake
import com.jeffers.phonediary.guard.Syncs
import com.jeffers.phonediary.guard.UpdateSchedule
import com.jeffers.phonediary.guard.Updates
import com.jeffers.phonediary.network.PrivateDnsManager
import com.jeffers.phonediary.pairing.ZeroTouchPairWorker
import com.jeffers.phonediary.push.PushEndpointCleanup
import com.jeffers.phonediary.security.DeviceKeyVault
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
            // A debug build may talk to the local stack over plain HTTP; a release build may
            // not, and refuses every request to an http:// backend (R10-NET-01).
            allowCleartext = BuildConfig.DEBUG,
        )
        // A release build refuses a wrapping key that is not in secure hardware instead
        // of silently downgrading to the TEE (R9-CR-09); a debug build keeps the fallback
        // so an emulator without StrongBox can still run.
        DeviceKeyVault.allowNonStrongBoxFallback = BuildConfig.DEBUG
        // Installed before anything can accept a policy: the pin is what makes a key id a
        // key, and a policy verified through the trust-on-first-use fallback because this
        // ran late would have taught the phone the wrong key for good (R12-A2-02).
        PinnedSigningKeys.install(PinnedSigningKeys.parse(BuildConfig.PINNED_SIGNING_KEYS))
        // W12-02C: the one-way custody latch and the parent keys it pins come from the
        // SQLCipher store, read lazily so installing them does not open the database here.
        SplitCustodyStore.install(this)
        // And before any collector can run: Class D collection is allowed only where the
        // person holding this phone has opted in, whatever the signed policy asks for
        // (R10-ADV8-02), and only while no emergency stop is live (R9-SM-01). Until this line
        // runs, `CollectionGate` answers no.
        //
        // The interlock is a lambda over `CollectionGateStore`, not a cached boolean: a stop
        // can be recorded between two reads in this process, and the collectors must see it on
        // their next one. The store fails closed itself, so a record that cannot be read is a
        // closed gate here as well.
        CollectionGate.install(
            resolver = { category ->
                val prefs = ConsentPreferences(this)
                if (category == CollectionGate.CATEGORY_SCREEN_SCREENSHOT) {
                    prefs.screenshotsConsented()
                } else {
                    prefs.categoryOptedIn(category)
                }
            },
            revoker = { category, reason ->
                CaptureLog.forContext(this).record("CONSENT_REVOKED", "$category: $reason")
            },
            interlock = { CollectionGateStore.isOpen(this) },
        )
        DeviceOwner.install(AdminDeviceOwnerActions)
        Syncs.install(SyncWake { context -> SyncWorker.runNow(context) })
        Updates.install(UpdateSchedule { context -> SelfUpdateScheduler.ensurePeriodic(context) })
        // The DNS half of an offline break-glass code: the write is a Device Owner call, so it
        // lives in :feature-admin and arrives here as one function (R12-A8-07).
        DnsPause.install(ParentDnsPause { minutes -> PrivateDnsManager.pauseForBreakGlass(this, minutes) })
        // And the other half: a paused window ends on its own deadline, not on a callback that
        // may never run (R12-A8-07).
        DnsPause.installResume(ParentDnsResume { PrivateDnsManager.resumeBreakGlassPause(this) })
        // A scanned provisioning QR is staged by :feature-admin and spent by the worker; the
        // bridge is installed here because pairing needs this module's enrollment path.
        ZeroTouchHandoff.install(ZeroTouchPairWorker.handoff)
        // The push unregistration an unenroll needs, for the same module-direction reason:
        // the distributor and WorkManager live here, the teardown lives below.
        PushEndpointHandoff.install(
            IdentityPushClear { context, enrollment ->
                PushEndpointCleanup.prepareForIdentityClear(context, enrollment)
            },
        )
        // R7-06: the guard's SMS/call-log ContentObservers live in this module because the
        // collectors read consent preferences and the policy store.
        CommsObservers.install(AndroidCommsObservers())
        // A phone that is already managed when this build arrives has never run the
        // scheduler; enqueueing is idempotent, so every start may ask.
        runCatching { PolicyDriftScheduler.ensurePeriodic(this) }

        // Open the encrypted store, and import the legacy JSON files it replaces, before a
        // collector needs it. The first open also unwraps the key and runs the cutover, and
        // doing that from a notification receiver would put a Keystore call and a migration
        // on the main thread at the worst possible moment. Failures are deliberately
        // swallowed here: the store reports its own state and every caller fails closed.
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { DiaryDatabase.get(this@PhoneDiaryApplication) }
            // A suspension outlives the process that set it, and the policy that approved it
            // may have arrived while the phone was off. Re-check once, after the store the
            // policy lives in is open, so a child is not held out of an approved app until
            // the next sync.
            runCatching { QuarantineController.reconcile(this@PhoneDiaryApplication) }
            // A break-glass DNS window that ran out while the app was not running: its
            // restore worker may have been killed with the process, and the locked host is
            // the safe state. This asks the deadline, not a timer (R12-A8-07).
            runCatching { DnsPause.resumeExpiredIfDue(this@PhoneDiaryApplication) }
        }
    }
}
