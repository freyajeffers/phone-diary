package com.jeffers.phonediary.sync

import android.content.Context
import com.jeffers.phonediary.admin.DeviceOwnerGuard
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.EventStore
import com.jeffers.phonediary.data.PolicyFailureTracker
import com.jeffers.phonediary.data.PolicyStore
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID

/** Applies a verified, app-private last-known-good body after repeated sync failures. */
object PolicyRollbackCoordinator {
    fun recordFailure(context: Context): Boolean {
        val tracker = PolicyFailureTracker(context)
        if (!tracker.recordFailure()) return false
        val store = PolicyStore(context)
        val current = store.load() ?: return false
        val good = store.lastKnownGood() ?: return false
        val hardening =
            DeviceOwnerGuard.harden(
                context,
                com.jeffers.phonediary.data.ManagedDevicePolicy
                    .fromBody(good.body),
                PolicyStore.requiredCategoriesFromBody(good.body),
            )
        if (hardening is com.jeffers.phonediary.admin.DeviceOwnerPolicyController.Outcome.Failed) return false
        val restored = store.restoreLastKnownGood() ?: return false
        val event =
            DeviceEvent(
                eventId = UUID.randomUUID().toString(),
                eventType = "POLICY_AUTO_ROLLBACK",
                observedAt = Instant.now().toString(),
                source = "policy_rollback",
                policyRevision = restored.revision,
                payload =
                    buildJsonObject {
                        put("failed_revision", current.revision)
                        put("restored_revision", good.revision)
                        put("reason", "three_sync_failures_in_ten_minutes")
                    },
            )
        EventStore(context).append(event)
        CaptureLog.forContext(context).record("POLICY_AUTO_ROLLBACK", "policy revision ${good.revision}")
        tracker.recordSuccess()
        return true
    }

    fun recordSuccess(context: Context) {
        PolicyFailureTracker(context).recordSuccess()
    }
}
