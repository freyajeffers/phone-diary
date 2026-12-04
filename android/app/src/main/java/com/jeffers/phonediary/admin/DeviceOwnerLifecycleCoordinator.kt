package com.jeffers.phonediary.admin

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Serializes lifecycle operations that touch the Device Owner boundary.
 *
 * WorkManager and broadcast callbacks normally share one process, but their
 * independent locks previously allowed an APK session submission to overlap
 * with teardown. Keeping this coordinator in the admin package makes the
 * shared critical section explicit without pretending it is a cross-process
 * or kernel-level lease.
 */
object DeviceOwnerLifecycleCoordinator {
    private val lock = ReentrantLock()

    fun <T> withLock(block: () -> T): T = lock.withLock(block)
}
