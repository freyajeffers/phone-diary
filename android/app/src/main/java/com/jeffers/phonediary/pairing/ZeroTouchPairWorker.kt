package com.jeffers.phonediary.pairing

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.admin.PairingHandoff
import com.jeffers.phonediary.admin.ZeroTouchBundle
import com.jeffers.phonediary.data.ApiException
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.attributeProvisioning
import com.jeffers.phonediary.data.redeemProvisioningToken
import com.jeffers.phonediary.security.ZeroTouchStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Spends the token a scanned QR handed over, off the setup wizard's main thread.
 *
 * The sequence is the same one a parent would perform by hand, in the same order, because
 * it is the same server contract: sign in anonymously, trade the token for a pairing code,
 * enroll with that code, say which device the token bought. What it adds is that no step
 * needs a keyboard, and that a failure is classified instead of dumped: a dead token
 * clears itself, a bad minute of network retries.
 *
 * `ExistingWorkPolicy.KEEP` on one unique name, so the two provisioning entry points
 * delivering the same bundle cannot race two redemptions — the second would find the
 * token already spent, and the phone would report a failure for a setup that worked.
 */
class ZeroTouchPairWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) { spend() }

    private fun spend(): Result {
        val store = ZeroTouchStore(applicationContext)
        val payload = store.pending() ?: return Result.success()
        val bundle = ZeroTouchBundle.fromJson(payload)
        if (bundle == null) {
            store.clear()
            record("PROVISION_QR_CORRUPT", "staged bundle did not parse")
            return Result.failure()
        }

        // The address is checked again at the point of use: an app update can leave a token
        // staged for a backend this build no longer trusts (see namesCompiledBackend).
        if (!bundle.namesCompiledBackend()) {
            store.clear()
            record("PROVISION_QR_REJECTED", "BAD_URL")
            return Result.failure()
        }

        // A phone that paired between staging and this attempt (the parent typed the code
        // from the same square) must not be enrolled twice.
        if (DeviceStore(applicationContext).isEnrolled()) {
            store.clear()
            return Result.success()
        }

        if (bundle.isStale(System.currentTimeMillis(), store.stagedAtMillis())) {
            store.clear()
            record("PROVISION_QR_EXPIRED", "staged longer than the token's life")
            return Result.failure()
        }

        store.recordAttempt()
        return runCatching { redeemAndPair(bundle, store) }
            .fold(
                onSuccess = {
                    store.clear()
                    record("PROVISION_QR_PAIRED", bundle.profile)
                    Result.success()
                },
                onFailure = { error -> failed(store, error) },
            )
    }

    private fun redeemAndPair(
        bundle: ZeroTouchBundle,
        store: ZeroTouchStore,
    ) {
        val api = PhoneDiaryApi(bundle.supabaseUrl, BuildConfig.SUPABASE_ANON_KEY)
        val session = api.signInAnonymously()
        val redemption = api.redeemProvisioningToken(bundle.token)

        // The server's copy of the nickname is authoritative: it was typed in the portal,
        // where corrections can be made, and it is what the family's device list expects.
        val nickname = redemption.nickname.ifBlank { bundle.nickname }
        val enrollment =
            EnrollmentService
                .pair(
                    context = applicationContext,
                    code = redemption.code,
                    nickname = nickname,
                    supabaseUrl = bundle.supabaseUrl,
                    session = session,
                ).getOrThrow()

        // Best effort, and only after the save: the phone is paired either way, and an
        // attribution failure must not clear a token that has already been spent.
        runCatching { api.attributeProvisioning(enrollment.deviceId) }
            .onFailure { record("PROVISION_ATTRIBUTION_FAILED", store.attempts().toString()) }
    }

    private fun failed(
        store: ZeroTouchStore,
        error: Throwable,
    ): Result {
        val apiError = (error as? ApiException)?.error
        val step = ZeroTouchPairing.decide(runAttemptCount, apiError)
        record("PROVISION_QR_FAILED", apiError?.name ?: "TRANSPORT")
        return if (step == ZeroTouchStep.RETRY) {
            Result.retry()
        } else {
            store.clear()
            Result.failure()
        }
    }

    private fun record(
        action: String,
        detail: String,
    ) {
        runCatching { CaptureLog.forContext(applicationContext).record(action, detail) }
    }

    companion object {
        /**
         * One name, so a retry replaces nothing and two enqueues are one attempt. False
         * when WorkManager refused to queue the work at all, which the caller must not
         * report as "pairing started".
         */
        fun enqueue(context: Context): Boolean =
            runCatching {
                val request =
                    OneTimeWorkRequestBuilder<ZeroTouchPairWorker>()
                        .setConstraints(
                            Constraints
                                .Builder()
                                .setRequiredNetworkType(NetworkType.CONNECTED)
                                .build(),
                        ).build()
                WorkManager.getInstance(context).enqueueUniqueWork(
                    WORK_NAME,
                    ExistingWorkPolicy.KEEP,
                    request,
                )
                true
            }.getOrDefault(false)

        /** What the handler installs as its upward bridge. */
        val handoff: PairingHandoff = PairingHandoff { context -> enqueue(context) }

        private const val WORK_NAME = "pd_zero_touch_pair"
    }
}
