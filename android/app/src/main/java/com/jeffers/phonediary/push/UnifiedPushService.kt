package com.jeffers.phonediary.push

import com.jeffers.phonediary.sync.SyncScheduler
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

/**
 * Narrow UnifiedPush boundary: endpoint changes update the server, while a
 * valid wake only schedules the normal authenticated WorkManager sync.
 */
class UnifiedPushService : PushService() {
    private val receiver =
        UnifiedPushReceiver {
            SyncScheduler.syncNow(applicationContext)
        }

    override fun onNewEndpoint(
        endpoint: PushEndpoint,
        instance: String,
    ) {
        UnifiedPushRegistrar.registerServerEndpoint(applicationContext, endpoint, instance)
    }

    override fun onMessage(
        message: PushMessage,
        instance: String,
    ) {
        receiver.onMessage(message.content)
    }

    override fun onRegistrationFailed(
        reason: FailedReason,
        instance: String,
    ) {
        PushConnectorRegistrationWorker.enqueueRetry(applicationContext)
    }

    override fun onUnregistered(instance: String) {
        UnifiedPushRegistrar.enqueueServerUnregistration(applicationContext, instance)
        PushConnectorRegistrationWorker.enqueueRetry(applicationContext)
    }

    override fun onTempUnavailable(instance: String) {
        PushConnectorRegistrationWorker.enqueueRetry(applicationContext)
    }
}
