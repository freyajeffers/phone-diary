package com.jeffers.phonediary.push

import android.app.Activity
import android.content.Context
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.data.PhoneDiaryApi
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.PushEndpoint
import java.util.UUID

/**
 * Owns the optional UnifiedPush lifecycle. Pairing and authenticated polling do
 * not depend on this object succeeding.
 */
object UnifiedPushRegistrar {
    /** Returns whether the user has already selected a live distributor. */
    fun hasSavedDistributor(context: Context): Boolean =
        runCatching { !UnifiedPush.getSavedDistributor(context).isNullOrBlank() }.getOrDefault(false)

    fun registerIfAvailable(context: Context) {
        val appContext = context.applicationContext
        if (startConnectorRegistration(appContext) == PushConnectorRegistrationAttempt.RETRY) {
            PushConnectorRegistrationWorker.enqueueRetry(appContext)
        }
    }

    internal fun startConnectorRegistration(context: Context): PushConnectorRegistrationAttempt =
        runCatching {
            val appContext = context.applicationContext
            if (DeviceStore(appContext).load() == null) return PushConnectorRegistrationAttempt.SKIP
            val distributor =
                UnifiedPush.getSavedDistributor(appContext)?.takeIf { it.isNotBlank() }
                    ?: return PushConnectorRegistrationAttempt.SKIP
            val current = PushEndpointStore.load(appContext)
            if (current != null &&
                current.distributor == distributor &&
                !current.hasPendingUnregistration
            ) {
                return PushConnectorRegistrationAttempt.SKIP
            }
            if (current != null &&
                current.distributor != distributor &&
                !current.hasPendingUnregistration
            ) {
                PushEndpointStore.markPendingUnregistration(appContext)
                PushRegistrationWorker.enqueueUnregistration(appContext)
                unregisterDistributor(appContext, current.connectorInstance)
            }
            UnifiedPush.register(appContext, UUID.randomUUID().toString())
            PushConnectorRegistrationAttempt.STARTED
        }.getOrDefault(PushConnectorRegistrationAttempt.RETRY)

    /**
     * Starts the connector's user-visible distributor selection flow. This is
     * called only from an explicit UI action, never from pairing or a worker.
     */
    fun chooseDistributor(
        activity: Activity,
        onComplete: (available: Boolean) -> Unit,
    ) {
        UnifiedPush.tryUseCurrentOrDefaultDistributor(activity) { available ->
            if (available) refreshRegistrationIfAvailable(activity.applicationContext)
            onComplete(available)
        }
    }

    /**
     * Explicitly rotates the connector registration. The distributor may have
     * removed its registration while the local wrapped endpoint still exists,
     * so the normal idempotent registration path is intentionally insufficient.
     *
     * The server row is keyed by device, so there is nothing to delete here: the
     * incoming endpoint overwrites the one the old generation published. Deleting
     * would remove the row the replacement is about to claim.
     */
    internal fun refreshRegistrationIfAvailable(context: Context): PushConnectorRegistrationAttempt =
        runCatching {
            val appContext = context.applicationContext
            if (DeviceStore(appContext).load() == null) return PushConnectorRegistrationAttempt.SKIP
            if (
                UnifiedPush.getSavedDistributor(appContext).isNullOrBlank()
            ) {
                return PushConnectorRegistrationAttempt.SKIP
            }
            val current = PushEndpointStore.load(appContext)
            val plan = PushRegistrationRefreshPolicy.plan(current)
            if (plan.cleanupCurrent && current != null) {
                PushRegistrationRefreshIntentStore.mark(
                    appContext,
                    plan.connectorInstanceToUnregister,
                )
                PushEndpointStore.markPendingUnregistration(appContext)
                PushRegistrationWorker.cancelRegistration(appContext)
                unregisterDistributor(appContext, plan.connectorInstanceToUnregister)
            }
            if (plan.startNewRegistration) {
                UnifiedPush.register(appContext, UUID.randomUUID().toString())
                PushConnectorRegistrationAttempt.STARTED
            } else {
                PushConnectorRegistrationAttempt.SKIP
            }
        }.getOrDefault(PushConnectorRegistrationAttempt.RETRY)

    /** Sends a local distributor unregistration request when possible. */
    fun unregisterDistributor(
        context: Context,
        connectorInstance: String? = null,
    ) {
        runCatching {
            val appContext = context.applicationContext
            if (connectorInstance.isNullOrBlank()) {
                UnifiedPush.unregister(appContext)
            } else {
                UnifiedPush.unregister(appContext, connectorInstance)
            }
        }
    }

    /**
     * Removes the server endpoint using the old authenticated enrollment. The
     * call is best effort because local polling remains the reliability path.
     */
    fun unregisterServerEndpoint(
        context: Context,
        enrollment: Enrollment,
    ): Boolean =
        runCatching {
            val appContext = context.applicationContext
            val currentDeviceId = DeviceStore(appContext).load()?.deviceId
            authenticatedApi(
                context = appContext,
                enrollment = enrollment,
                persistSession = currentDeviceId == enrollment.deviceId,
            ).unregisterPush()
            true
        }.getOrDefault(false)

    /**
     * Persists the connector endpoint and hands server registration to durable work.
     * The callback service can be torn down after the connector's short bind window.
     */
    fun registerServerEndpoint(
        context: Context,
        endpoint: PushEndpoint,
        instance: String,
    ): Boolean =
        runCatching {
            val appContext = context.applicationContext
            if (DeviceStore(appContext).load() == null) return false
            val pendingInstance = PendingPushCleanupStore.loadConnectorInstance(appContext)
            if (pendingInstance != null && pendingInstance == instance) return false
            val current = PushEndpointStore.load(appContext)
            if (current != null &&
                !current.hasPendingUnregistration &&
                current.connectorInstance.isNotBlank() &&
                current.connectorInstance != instance
            ) {
                return false
            }
            val distributor =
                UnifiedPush.getSavedDistributor(appContext)?.takeIf { it.isNotBlank() } ?: return false
            val registration =
                PushRegistrationMapper.map(
                    distributor = distributor,
                    endpoint = endpoint.url,
                    authSecret = null,
                    p256dh = endpoint.pubKeySet?.pubKey,
                    auth = endpoint.pubKeySet?.auth,
                    instance = instance,
                )
            PushEndpointStore.save(appContext, registration)
            PushRegistrationWorker.enqueueRegistration(appContext)
            true
        }.getOrDefault(false)

    /** Performs a stored endpoint registration from a durable worker. */
    internal fun registerStoredEndpoint(context: Context): PushRegistrationAttempt {
        val appContext = context.applicationContext
        val enrollment = DeviceStore(appContext).load() ?: return PushRegistrationAttempt.SKIP
        val registration = PushEndpointStore.load(appContext) ?: return PushRegistrationAttempt.SKIP
        if (registration.hasPendingUnregistration) return PushRegistrationAttempt.SKIP
        return runCatching {
            authenticatedApi(appContext, enrollment).registerPush(
                distributor = registration.distributor,
                endpoint = registration.endpoint,
                authSecret = registration.authSecret,
                p256dh = registration.p256dh,
                auth = registration.auth,
            )
            PushRegistrationAttempt.SUCCESS
        }.getOrDefault(PushRegistrationAttempt.RETRY)
    }

    /** Enqueues server cleanup after the connector reports an unregistration. */
    fun enqueueServerUnregistration(
        context: Context,
        instance: String,
    ) {
        val appContext = context.applicationContext
        // A refresh unregisters the old generation on purpose. The callback that
        // follows is that rotation's echo, and deleting the server row would drop
        // the endpoint the replacement generation is publishing.
        if (PushRegistrationRefreshIntentStore.consumeIfMatches(appContext, instance)) {
            return
        }
        val pending = PendingPushCleanupStore.load(appContext)
        val current = PushEndpointStore.load(appContext)
        if (pending == null &&
            (current == null || current.connectorInstance != instance)
        ) {
            return
        }
        if (pending == null) {
            PushEndpointStore.markPendingUnregistration(appContext)
        }
        PushRegistrationWorker.enqueueUnregistration(appContext)
    }

    private fun authenticatedApi(
        context: Context,
        enrollment: Enrollment,
        persistSession: Boolean = true,
    ): PhoneDiaryApi =
        PhoneDiaryApi(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY).also { api ->
            api.restoreSession(enrollment.toSession())
            if (persistSession) api.persistSessionTo(DeviceStore(context))
        }
}
