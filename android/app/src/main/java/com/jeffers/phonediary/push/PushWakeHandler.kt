package com.jeffers.phonediary.push

/** Coalesces repeated distributor retries into one immediate sync request. */
class PushWakeHandler(
    private val clock: () -> Long = System::currentTimeMillis,
    private val schedule: () -> Unit,
) {
    private var lastAcceptedAt: Long? = null

    @Synchronized
    fun accept(content: ByteArray): Boolean {
        if (!PushWake.isContentFreeSync(content)) return false
        val now = clock()
        val previous = lastAcceptedAt
        if (previous != null && now - previous < COALESCE_MILLIS) return false
        lastAcceptedAt = now
        schedule()
        return true
    }

    companion object {
        const val COALESCE_MILLIS = 10_000L
    }
}
