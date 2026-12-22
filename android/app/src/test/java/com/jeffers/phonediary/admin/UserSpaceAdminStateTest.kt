package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.atomic.AtomicInteger

/**
 * The user-space admin's local flag, held to the platform's answer.
 *
 * The device-admin tier is deterrence: Android asks before the app is removed while an admin is
 * active, and the child can switch that admin off from Settings whenever they like. The only
 * authority on whether it is on is the system, so a stored boolean is a cache and never a
 * decision. These tests drive the real `DevicePolicyManager` through Robolectric's shadow —
 * `setActiveAdmin` / `removeActiveAdmin` is what the system does when the child accepts or
 * refuses the dialog — and pin three things:
 *
 * 1. [UserSpaceAdminState.read] returns the platform's answer even when the cache disagrees,
 *    and rewrites the cache to match (a stale `true` cannot survive a read);
 * 2. the deactivation callback's decision is a pure function of (platform, cache), so the
 *    repeated-callback and concurrent-read races are pinned without waiting for one;
 * 3. [UserSpaceAdminState.syncOnce] never runs two syncs at once and gives up after its
 *    timeout instead of holding the receiver past its leash.
 */
@RunWith(RobolectricTestRunner::class)
class UserSpaceAdminStateTest {
    private lateinit var context: Context
    private lateinit var manager: DevicePolicyManager
    private lateinit var admin: android.content.ComponentName

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        manager = context.getSystemService(DevicePolicyManager::class.java)
        admin = UserSpaceAdmin.component(context)
        UserSpaceAdminState.clear(context)
        if (manager.isAdminActive(admin)) manager.removeActiveAdmin(admin)
    }

    private fun activate() {
        shadowOf(manager).setActiveAdmin(admin)
    }

    private fun deactivate() {
        manager.removeActiveAdmin(admin)
    }

    @Test
    fun `a fresh phone reads inactive`() {
        assertFalse(UserSpaceAdminState.isActive(context))
        assertFalse(UserSpaceAdminState.read(context))
        assertFalse(UserSpaceAdminState.cached(context))
    }

    @Test
    fun `an accepted admin is read and cached`() {
        activate()

        assertTrue(UserSpaceAdminState.read(context))
        assertTrue(UserSpaceAdminState.cached(context))
    }

    /**
     * The stale flag this object exists to retire: the cache says on, the platform says off.
     * A read must answer off and write the answer back.
     */
    @Test
    fun `a cached yes cannot outlive the platform's no`() {
        activate()
        assertTrue(UserSpaceAdminState.read(context))
        deactivate()

        assertFalse("the platform is the answer, not the cache", UserSpaceAdminState.read(context))
        assertFalse("and the stale flag was rewritten", UserSpaceAdminState.cached(context))
    }

    /** The other direction: an admin switched on behind the cache's back is noticed. */
    @Test
    fun `a cached no is corrected when the platform says yes`() {
        assertFalse(UserSpaceAdminState.read(context))
        activate()

        assertTrue(UserSpaceAdminState.read(context))
        assertTrue(UserSpaceAdminState.cached(context))
    }

    @Test
    fun `the deactivation decision follows the platform and tells the family once`() {
        // The transition: the cache still says on, the platform already says off.
        assertEquals(
            UserSpaceAdminState.Deactivation(clearCache = true, notifyFamily = true),
            UserSpaceAdminState.deactivation(platformActive = false, cachedActive = true),
        )
    }

    @Test
    fun `a repeated deactivation callback is not a second event`() {
        // The system can deliver one callback per removal and a retried broadcast delivers it
        // again; the cache is already clear by then, so the family was told the first time.
        assertEquals(
            UserSpaceAdminState.Deactivation(clearCache = true, notifyFamily = false),
            UserSpaceAdminState.deactivation(platformActive = false, cachedActive = false),
        )
    }

    /**
     * The race: the callback arrives while the platform still reports the admin active (the
     * record has not settled, or a concurrent read just re-cached it). Claiming the guard came
     * off while it is on would be a lie, and forgetting the cache would lose the transition.
     */
    @Test
    fun `a callback that races the platform's record claims nothing`() {
        assertEquals(
            UserSpaceAdminState.Deactivation(clearCache = false, notifyFamily = false),
            UserSpaceAdminState.deactivation(platformActive = true, cachedActive = true),
        )
        assertEquals(
            UserSpaceAdminState.Deactivation(clearCache = false, notifyFamily = false),
            UserSpaceAdminState.deactivation(platformActive = true, cachedActive = false),
        )
    }

    @Test
    fun `one sync runs at a time and a second caller waits for it`() =
        runTest {
            val running = AtomicInteger(0)
            val deepest = AtomicInteger(0)
            val order = mutableListOf<Int>()
            val firstStarted = CompletableDeferred<Unit>()
            // The work runs on the test scheduler so the 300ms hold is virtual time: the
            // timeout in syncOnce and the work itself advance on the same clock, which is
            // what makes "the second caller waited" a fact rather than a race.
            val dispatcher = StandardTestDispatcher(testScheduler)

            val first =
                launch {
                    UserSpaceAdminState.syncOnce(timeoutMillis = 5_000, dispatcher = dispatcher) {
                        firstStarted.complete(Unit)
                        val now = running.incrementAndGet()
                        deepest.updateAndGet { max -> maxOf(max, now) }
                        delay(300)
                        synchronized(order) { order += 1 }
                        running.decrementAndGet()
                    }
                }
            firstStarted.await()
            val second =
                launch {
                    UserSpaceAdminState.syncOnce(timeoutMillis = 5_000, dispatcher = dispatcher) {
                        val now = running.incrementAndGet()
                        deepest.updateAndGet { max -> maxOf(max, now) }
                        synchronized(order) { order += 2 }
                        running.decrementAndGet()
                    }
                }
            first.join()
            second.join()

            assertEquals("two syncs overlapped", 1, deepest.get())
            assertEquals("the second sync ran before the first finished", listOf(1), order)
        }

    @Test
    fun `a sync that outlives the wait is abandoned, not cancelled, and the caller returns`() =
        runTest {
            val release = CompletableDeferred<Unit>()
            val finished = CompletableDeferred<Unit>()

            val outcome =
                UserSpaceAdminState.syncOnce(
                    timeoutMillis = 150,
                    dispatcher = StandardTestDispatcher(testScheduler),
                ) {
                    release.await()
                    finished.complete(Unit)
                }

            assertFalse("a sync past the timeout is reported as not finished", outcome)
            release.complete(Unit)
            withTimeout(5_000) { finished.await() }
        }

    @Test
    fun `a sync that throws does not escape the receiver`() =
        runTest {
            val outcome =
                UserSpaceAdminState.syncOnce(
                    timeoutMillis = 1_000,
                    dispatcher = StandardTestDispatcher(testScheduler),
                ) {
                    throw IllegalStateException("network gone")
                }

            assertFalse("the work ran and failed; the failure is reported, never thrown", outcome)
        }

    @Test
    fun `the wait fits inside the receiver's ten-second leash`() {
        assertTrue(UserSpaceAdminState.SYNC_TIMEOUT_MILLIS in 1..9_999)
        assertTrue(UserSpaceAdminState.SYNC_TIMEOUT_MILLIS <= AdminReceipts.FLUSH_TIMEOUT_MILLIS)
    }
}
