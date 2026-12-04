package com.jeffers.phonediary.push

import android.content.Context
import android.util.Log
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.Enrollment

/**
 * Owns endpoint cleanup that must remain bound to the identity being removed.
 * Keeping this separate from registration also keeps the registrar small enough
 * for the project's static-analysis limits.
 */
object PushEndpointCleanup {
    private const val TAG = "PD_PUSH_CLEANUP"

    /** Removes pending registration work and the local wrapped endpoint. */
    fun clearLocalEndpoint(context: Context) {
        val appContext = context.applicationContext
        PushRegistrationWorker.cancelRegistration(appContext)
        PushConnectorRegistrationWorker.cancel(appContext)
        PushEndpointStore.clear(appContext)
    }

    /**
     * Binds old-device cleanup before the current enrollment can disappear.
     * The cleanup worker keeps using this saved enrollment even if a new phone
     * is paired before the network request succeeds.
     */
    fun prepareForIdentityClear(
        context: Context,
        enrollment: Enrollment,
    ): Boolean =
        runCatching {
            val appContext = context.applicationContext
            val connectorInstance = PushEndpointStore.load(appContext)?.connectorInstance
            PendingPushCleanupStore.save(appContext, enrollment, connectorInstance)
            UnifiedPushRegistrar.unregisterDistributor(appContext, connectorInstance)
            clearLocalEndpoint(appContext)
            PushRegistrationWorker.enqueueUnregistration(appContext)
            true
        }.onFailure { error ->
            Log.e(TAG, "Could not persist old push cleanup; retaining enrollment", error)
        }.getOrDefault(false)

    /** Performs server cleanup from a durable worker. */
    internal fun unregisterStoredEndpoint(context: Context): PushRegistrationAttempt {
        val appContext = context.applicationContext
        val pending = PendingPushCleanupStore.load(appContext)
        val currentRegistration =
            if (pending == null) PushEndpointStore.load(appContext) else null
        if (pending == null &&
            currentRegistration != null &&
            !currentRegistration.hasPendingUnregistration
        ) {
            return PushRegistrationAttempt.SKIP
        }
        val enrollment = cleanupEnrollment(pending, DeviceStore(appContext).load())
        if (enrollment == null) {
            return PushRegistrationAttempt.SKIP
        }
        return if (UnifiedPushRegistrar.unregisterServerEndpoint(appContext, enrollment)) {
            if (pending != null) {
                PendingPushCleanupStore.clear(appContext)
                if (PushEndpointStore.load(appContext) != null) {
                    PushRegistrationWorker.enqueueRegistration(appContext)
                }
            } else {
                finishCurrentCleanup(appContext, currentRegistration)
            }
            PushRegistrationAttempt.SUCCESS
        } else {
            PushRegistrationAttempt.RETRY
        }
    }

    private fun finishCurrentCleanup(
        context: Context,
        registrationAtStart: PushRegistration?,
    ) {
        val current = PushEndpointStore.load(context)
        if (current == null) return
        if (registrationAtStart == null || current.registrationId != registrationAtStart.registrationId) {
            PushRegistrationWorker.enqueueRegistration(context)
            return
        }
        if (current.hasPendingUnregistration) {
            if (PushEndpointStore.clearPendingUnregistrationIfMatches(
                    context,
                    current.registrationId,
                )
            ) {
                PushEndpointStore.clear(context)
            }
        } else {
            PushRegistrationWorker.enqueueRegistration(context)
        }
    }

    internal fun cleanupEnrollment(
        pending: Enrollment?,
        current: Enrollment?,
    ): Enrollment? = pending ?: current
}
