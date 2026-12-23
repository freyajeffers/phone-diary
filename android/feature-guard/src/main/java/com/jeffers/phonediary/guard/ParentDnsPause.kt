package com.jeffers.phonediary.guard

import android.content.Context
import android.os.SystemClock
import com.jeffers.phonediary.security.BootCount
import com.jeffers.phonediary.security.DnsPauseStore

/**
 * The one network action the guard cannot perform, and cannot import.
 *
 * A locked Private DNS host is written through `DevicePolicyManager`, which lives in
 * `:feature-admin` — a module that depends on this one, so calling it from here would make
 * the two a cycle. The app installs the implementation at process start, exactly as it does
 * for [DeviceOwner], [Syncs] and [Updates].
 *
 * Uninstalled — every ordinary install, and any code path that ran before `onCreate` — the
 * answer is "this phone cannot pause its DNS", which is true: the phone is not managed, so
 * there is no lock to lift.
 */
fun interface ParentDnsPause {
    /**
     * Pauses the phone's locked Private DNS for [minutes] and answers whether the phone is
     * now open.
     *
     * A phone with no locked host answers true: nothing is being filtered, which is the
     * state the parent asked for. A phone that is not an owner answers false, because the
     * write is impossible rather than unnecessary.
     */
    fun pauseFor(minutes: Int): Boolean
}

/**
 * The other half of [ParentDnsPause]: putting the locked host back when a window ends.
 *
 * Separate from the pause because it is not the inverse of one call: a pause may have been
 * refused after its window was written, and the resume is what makes the window a window.
 * Same installation rule, same reason.
 */
fun interface ParentDnsResume {
    /** Restores the locked host now; answers whether the phone is locked again. */
    fun resume(): Boolean
}

/** The installed [ParentDnsPause] and [ParentDnsResume]. */
object DnsPause {
    private val unmanagedPause = ParentDnsPause { false }
    private val unmanagedResume = ParentDnsResume { false }

    @Volatile
    private var installedPause: ParentDnsPause = unmanagedPause

    @Volatile
    private var installedResume: ParentDnsResume = unmanagedResume

    fun install(pause: ParentDnsPause) {
        installedPause = pause
    }

    fun installResume(resume: ParentDnsResume) {
        installedResume = resume
    }

    fun pauseFor(minutes: Int): Boolean = installedPause.pauseFor(minutes)

    fun resume(): Boolean = installedResume.resume()

    /**
     * Clears an expired break-glass window and restores the locked host, if one is due.
     *
     * The single answer to "is the pause over, and who puts the host back", asked by the
     * process start and by the DNS restore worker. The deadline is [DnsPauseStore]'s, so
     * both callers agree on it without either holding a timer: a window that outlived its
     * callback, its process or its boot is closed on the first look after it.
     *
     * A window from an earlier boot counts as expired: `elapsedRealtime` restarted, so
     * nothing is left to honour and the locked host is the safe state.
     *
     * @return true when an expired window was found and cleared. An open window is left
     *   alone, and so is a phone with no window at all.
     */
    fun resumeExpiredIfDue(
        context: Context,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        nowBootCount: Long = BootCount.read(context),
    ): Boolean = resumeExpiredIfDue(DnsPauseStore(context), nowElapsedMs, nowBootCount, ::resume)
}

/**
 * Ends a break-glass DNS pause whose window has run out, and says whether it did.
 *
 * The pause is a promise with a deadline, so something has to keep it when the phone is not
 * on the block screen. Two callers do: the DNS restore worker, and the process start, so a
 * phone whose worker was lost to a force-stop still puts its host back on the next launch
 * rather than staying open until the next reboot.
 *
 * A window from an earlier boot is taken too: `elapsedRealtime` restarted, so there is no
 * remaining time to honour and the locked host is the safe state.
 */
fun resumeExpiredIfDue(
    store: DnsPauseStore,
    nowElapsedMs: Long,
    nowBootCount: Long,
    resume: () -> Boolean,
): Boolean {
    if (!store.takeExpired(nowElapsedMs, nowBootCount)) return false
    resume()
    return true
}

/**
 * Ends the break-glass record because its pause ended early, and answers whether there was one.
 *
 * [resumeExpiredIfDue] is the deadline's path; this is the other way a pause ends: the
 * validated-network callback puts the locked host back as soon as the network is usable, well
 * before the code's window would run out. The shared fallback flag is then clear, but the
 * record is not, and a later captive-portal fallback can reopen the phone while that old
 * record is still pending -- whose expiry would then restore the locked host in the middle of
 * the unrelated window (cutting short a sign-in page that belongs to a different pause).
 *
 * Clearing it here makes the record mean "a break-glass pause is still open": once it is gone,
 * nothing can fire on its behalf.
 */
fun endBreakGlassPauseEarly(
    store: DnsPauseStore,
    nowElapsedMs: Long,
    nowBootCount: Long,
): Boolean {
    val window = store.load() ?: return false
    store.clear()
    // Only a window that had time left is "ended early"; an expired one is the deadline's.
    return window.isOpen(nowElapsedMs, nowBootCount)
}
