package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReference

/**
 * What this phone believes about the user-space device admin, and what the platform says.
 *
 * The device-admin tier is the one control an ordinary install can offer (Android has to ask
 * before this app is removed or switched off while an admin is active). Its state lives in the
 * system, not in this app: the child can switch it off from Settings at any moment, and the
 * system is the only authority on whether it is on.
 *
 * A local flag that outlives that change is worse than no flag at all. The offer card reads
 * [UserSpaceAdminOffer.shouldOffer] on every resume for exactly that reason, and the receipt
 * path exists so the deactivation is *recorded as it happened* rather than inferred later from
 * a cached boolean: [UserSpaceAdmin.onDisabled] is the platform telling us, and [read] is the
 * phone asking again.
 *
 * The stored flag is a cache with an observation time, never a source of truth: [read]
 * reconciles it against the platform on every call, and a disagreement is written back (the
 * platform wins) before the answer is returned.
 */
object UserSpaceAdminState {
    const val PREFS = "user_space_admin"

    /** The last state the platform was observed to hold. Advisory only. */
    const val KEY_ACTIVE = "active"

    /** When [KEY_ACTIVE] was observed, epoch millis. 0 when nothing was ever written. */
    const val KEY_OBSERVED_AT = "observed_at"

    /**
     * The authoritative answer: is this receiver an active device administrator?
     *
     * Every failure reads as inactive, which is the safe direction for the *offer* (asking
     * again is harmless; staying silent while the admin is gone is the deterrence that
     * disappeared) and the honest one for the receipt (we cannot claim it is on).
     */
    fun isActive(context: Context): Boolean {
        val app = context.applicationContext
        return runCatching {
            val manager = app.getSystemService(DevicePolicyManager::class.java)
            manager?.isAdminActive(UserSpaceAdmin.component(app)) == true
        }.getOrDefault(false)
    }

    /**
     * The platform's answer, written back to the local cache when it differs.
     *
     * @return the authoritative state, never the cached one.
     */
    fun read(context: Context): Boolean {
        val active = isActive(context)
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val stored = prefs.getBoolean(KEY_ACTIVE, false)
        if (stored != active || prefs.getLong(KEY_OBSERVED_AT, 0L) == 0L) {
            prefs
                .edit()
                .putBoolean(KEY_ACTIVE, active)
                .putLong(KEY_OBSERVED_AT, System.currentTimeMillis())
                .apply()
        }
        return active
    }

    /**
     * The cached value, for a surface that must draw something before it can ask the platform.
     *
     * A caller that uses this to decide anything is using the stale flag this object exists to
     * retire; [read] is the decision.
     */
    fun cached(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ACTIVE, false)

    /** Forgets the cache. Called when the admin is removed and when a phone is reset. */
    fun clear(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
    }

    /**
     * What a deactivation callback should do, given the platform and the cached flag.
     *
     * Pure, so the race can be pinned without a device. [UserSpaceAdmin.onDisabled] runs after
     * the system has decided to remove the admin, but two things can still disagree with the
     * cache: a concurrent [read] (the offer card resuming) may have written `true` a moment
     * before, and on some images the admin record has not settled when the callback arrives,
     * so [isActive] can still answer true.
     *
     * The rule is that the platform decides:
     *
     *  - it still says active: claim nothing and forget nothing. A receipt saying the guard
     *    came off while it is still on is a lie, and the cache keeps the transition pending
     *    so the next callback or read settles it;
     *  - it says inactive and the cache said active: this is the transition. Drop the cache
     *    and tell the family, once;
     *  - it says inactive and the cache already said so: a repeated callback (the system can
     *    deliver one per removal, and a retried broadcast delivers it again) is not a second
     *    event. The family was told the first time.
     */
    fun deactivation(
        platformActive: Boolean,
        cachedActive: Boolean,
    ): Deactivation =
        when {
            platformActive -> Deactivation(clearCache = false, notifyFamily = false)
            cachedActive -> Deactivation(clearCache = true, notifyFamily = true)
            else -> Deactivation(clearCache = true, notifyFamily = false)
        }

    /** The deactivation callback's decision: what to forget, and whether to tell the family. */
    data class Deactivation(
        val clearCache: Boolean,
        val notifyFamily: Boolean,
    )

    /**
     * How long a receiver may wait for a sync before it has to return.
     *
     * A broadcast receiver gets ten seconds and is killed after them. The receipt write and
     * the return path need a share of that, and a sync that outlives the wait is not lost: it
     * is already queued for the next scheduled run.
     */
    const val SYNC_TIMEOUT_MILLIS = 6_000L

    private val inFlight = AtomicReference<Job?>(null)
    private val flightLock = Any()

    /**
     * Runs [work] with no second copy running, waiting at most [timeoutMillis] for it.
     *
     * Two admin callbacks can arrive back to back (the request and the completion of a
     * deactivation, two removals, a retried broadcast), and two overlapping syncs of the same
     * queue is exactly the race the sync gate exists to prevent: both would upload the same
     * batch and both would trim it, and the second trim deletes events that were never in its
     * envelope. A caller that arrives while one is running waits for that one instead of
     * starting another.
     *
     * Suspending, never blocking: both callers are broadcast receivers on the main thread, so
     * a blocking wait would be an ANR. The receiver keeps its process alive with `goAsync()`
     * while this runs.
     *
     * @return true when the work finished successfully inside the wait. A failure or a
     *   timeout is false, and never an exception: the system's device-admin dialog must not
     *   crash because a sync did.
     */
    suspend fun syncOnce(
        timeoutMillis: Long = SYNC_TIMEOUT_MILLIS,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        work: suspend () -> Unit,
    ): Boolean {
        val failure = AtomicReference<Throwable?>(null)
        val started =
            synchronized(flightLock) {
                val current = inFlight.get()
                if (current != null && current.isActive) {
                    current to false
                } else {
                    @Suppress("TooGenericExceptionCaught") // a sync failure is a refusal, never a crash
                    val job =
                        CoroutineScope(SupervisorJob() + dispatcher).launch {
                            try {
                                work()
                            } catch (error: Exception) {
                                // A cancellation is a coroutine's own control flow and is
                                // rethrown; every other failure is recorded so the caller
                                // that started this sync can report it as false. What can
                                // arrive here is the platform's own vocabulary: a DPM refusal,
                                // a network client's IOException, a database error.
                                if (error is CancellationException) throw error
                                failure.set(error)
                            }
                        }
                    inFlight.set(job)
                    job to true
                }
            }
        val (job, mine) = started
        val finished = withTimeoutOrNull(timeoutMillis) { job.join() } != null
        if (mine) inFlight.compareAndSet(job, null)
        // A failed job is completed but cancelled; the failure itself is only visible to the
        // caller that started it.
        return finished && !job.isCancelled && failure.get() == null
    }
}
