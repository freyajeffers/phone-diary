package com.jeffers.phonediary.admin

import android.content.Context
import android.provider.Settings
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PolicyStore
import java.util.concurrent.TimeUnit

/**
 * Once a day, compare what the policy asks for with what the phone is carrying and put it
 * back.
 *
 * It is a worker rather than a boot hook because the drift this exists for is an OEM update
 * rewriting settings *after* boot, while the phone sits in a drawer. A boot hook would run
 * before the update finished and see a clean phone.
 *
 * It heals by re-applying the signed policy rather than by setting each missing restriction
 * itself: one implementation of "apply the policy" means the reconciler cannot drift from
 * the applier, and every heal exercises the path a parent's next publish uses.
 */
class PolicyDriftWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val context = applicationContext
        if (!DeviceOwnerGuard.isOwner(context)) return Result.success()
        val store = PolicyStore(context)
        val stored = store.load() ?: return Result.success()
        val policy = ManagedDevicePolicy.fromBody(stored.body)
        val status = runCatching { DeviceOwnerStatusReader.read(context) }.getOrNull() ?: return Result.success()
        if (!status.isOwner) return Result.success()

        val desired =
            PolicyDrift.desired(
                policy = policy,
                accessibilityServiceRequired = store.requiredCategories().isNotEmpty() || store.rules().isNotEmpty(),
            )
        val actual =
            ActualDeviceState(
                restrictions = status.restrictions.toSet(),
                privateDnsHost = status.privateDns,
                vpnPackage = status.vpn,
                accessibilityServiceEnabled = accessibilityServiceEnabled(context),
            )
        val differences = PolicyDrift.diff(desired, actual)
        if (differences.isEmpty()) return Result.success()

        val outcome = DeviceOwnerPolicyController.apply(context, policy, store.requiredCategories())
        return when (outcome) {
            is DeviceOwnerPolicyController.Outcome.Failed -> {
                CaptureLog.forContext(context).record(
                    "POLICY_DRIFT_HEAL_FAILED",
                    "${differences.size} setting(s) stayed wrong: ${outcome.reason}",
                )
                // A failed heal is worth another attempt, but not a tight retry loop: the
                // next daily run is the normal cadence and a policy publish heals sooner.
                Result.retry()
            }
            else -> {
                CaptureLog.forContext(context).record(
                    "POLICY_DRIFT_HEALED",
                    differences.joinToString(", "),
                )
                Log.i(TAG, "policy drift healed: ${differences.joinToString(", ")}")
                Result.success()
            }
        }
    }

    private fun accessibilityServiceEnabled(context: Context): Boolean =
        runCatching {
            val key = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            val enabled = Settings.Secure.getString(context.contentResolver, key)
            val expected = "${context.packageName}/${APP_GUARD_SERVICE_NAME}"
            enabled?.split(':')?.any { it == expected } == true
        }.getOrDefault(false)

    companion object {
        private const val TAG = "PD_DRIFT"

        /** The service's canonical class name, spelled without a reference to :app. */
        const val APP_GUARD_SERVICE_NAME = "com.jeffers.phonediary.guard.AppGuardService"

        const val WORK_NAME = "policy_drift_reconciler"
    }
}

/** Schedules the daily reconciliation; idempotent, so every caller may ask. */
object PolicyDriftScheduler {
    fun ensurePeriodic(context: Context) {
        val request =
            PeriodicWorkRequestBuilder<PolicyDriftWorker>(1, TimeUnit.DAYS)
                // A quarter of an hour after the policy is first applied, so a provisioning
                // session that is still finishing is not measured half-done.
                .setInitialDelay(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.NONE)
                .build()
        runCatching {
            WorkManager
                .getInstance(context)
                .enqueueUniquePeriodicWork(
                    PolicyDriftWorker.WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request,
                )
        }.onFailure { error -> Log.w("PD_DRIFT", "could not schedule the drift reconciler", error) }
    }
}
