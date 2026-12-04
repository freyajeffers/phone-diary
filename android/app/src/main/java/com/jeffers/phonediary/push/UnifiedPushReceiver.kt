package com.jeffers.phonediary.push

/**
 * Application-facing UnifiedPush receiver boundary.
 *
 * UnifiedPush may deliver retries or distributor messages from a background
 * service. This class accepts only the content-free wake marker and delegates
 * to the durable sync scheduler; it never interprets commands or child data.
 */
class UnifiedPushReceiver(
    scheduleSync: () -> Unit,
) {
    private val wakeHandler = PushWakeHandler(schedule = scheduleSync)

    /** Returns true only when this delivery caused an immediate-sync request. */
    fun onMessage(content: ByteArray): Boolean = wakeHandler.accept(content)
}
