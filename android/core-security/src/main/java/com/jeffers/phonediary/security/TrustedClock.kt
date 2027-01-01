package com.jeffers.phonediary.security

/**
 * Wall time is a claim the device makes. Elapsed time within one boot is a measurement Android
 * makes, so it wins whenever both describe the same boot.
 *
 * A child who moves the clock forward cannot skip a pause; one who moves it back cannot extend it.
 * After a reboot the elapsed anchor is meaningless and we fall back to wall time — honestly, by
 * reporting [Trust.NO_ANCHOR] or [Trust.BOOT_CHANGED], so callers can refuse to pretend the
 * measurement is trustworthy.
 *
 * **Disagreement is itself evidence.** An [Anchor] is a set of readings taken in one boot, so within
 * that boot it projects what the wall clock *must* read: `localWall + (elapsed - anchor.elapsed)`. A
 * wall reading that differs from that projection by more than [maxWallSkewMillis] means the clock was
 * moved, not that it drifted, and the clock says so with [Trust.WALL_ROLLBACK] or
 * [Trust.WALL_FORWARD_JUMP] instead of quietly returning a number.
 *
 * **The projection is relative on purpose.** A phone whose clock is an hour wrong but stable has a
 * zero skew, so it is judged anchored and its trusted instant (the vouched one advanced by elapsed
 * time) is right despite the wall clock. A phone whose clock was *moved* has a non-zero skew, which
 * is the thing worth refusing.
 *
 * **Across a reboot the anchor is gone**, and the persisted [trustedWallFloor] is what remains: epoch
 * time never goes backwards on its own, so a wall reading below the floor is a rollback even after a
 * restart. A forward jump across a reboot is *not* detectable this way, and is not claimed to be:
 * the clock simply has no anchor for that boot and says so.
 *
 * The anchor is injected rather than read from SharedPreferences here: the clock decides *how* to
 * combine timestamps, while the store decides *which* timestamp was last trusted. Keeping those
 * apart is what makes the clock cases runnable on a JVM without Android.
 */
class TrustedClock(
    private val elapsed: () -> Long,
    private val wall: () -> Long,
    private val boot: () -> Long,
    private val anchor: Anchor? = null,
    /**
     * The largest instant a trusted source (the server's `server_time`, or a previously anchored
     * boot) has ever vouched for, persisted by the caller.
     *
     * Null means nothing was ever persisted, which is not the same as zero: an absent floor can
     * only fail to detect a rollback, while a floor of zero would claim the epoch was trusted.
     */
    private val trustedWallFloor: Long? = null,
    /** How far the wall clock may disagree with measured time before it is untrusted. */
    private val maxWallSkewMillis: Long = DEFAULT_MAX_WALL_SKEW_MILLIS,
) {
    /**
     * Readings taken together in one boot.
     *
     * [trustedWall] is the instant a trusted source vouched for ([vouched]), and [localWall] is
     * what this phone's wall clock said at the same moment. Keeping both is what lets a wrong but
     * stable clock be anchored while a moved one is refused: the move is `localWall`'s change, not
     * the difference between the phone and the server.
     */
    data class Anchor(
        val trustedWall: Long,
        val localWall: Long,
        val elapsed: Long,
        val boot: Long,
        val vouched: Boolean = false,
    ) {
        /** What the wall clock must read [advancedMillis] after this anchor. */
        fun expectedWall(advancedMillis: Long): Long = localWall + advancedMillis

        /** The trusted instant [advancedMillis] after this anchor. */
        fun trustedAt(advancedMillis: Long): Long = trustedWall + advancedMillis
    }

    /** Why this clock may or may not be believed. */
    enum class Trust {
        /** A vouched anchor from this boot exists and the wall clock has not moved since it. */
        ANCHORED,

        /** Nothing trusted has anchored this clock: wall time is a claim, not a measurement. */
        NO_ANCHOR,

        /** An anchor exists, but from a different boot, so its elapsed reading is meaningless. */
        BOOT_CHANGED,

        /** The wall clock reads earlier than measured time (or the trusted floor) allows. */
        WALL_ROLLBACK,

        /** The wall clock reads later than measured time allows: someone moved it forward. */
        WALL_FORWARD_JUMP,
    }

    /** The anchor's advance since it was taken, or null when it cannot be projected on this boot. */
    private fun advance(): Long? {
        val current = anchor ?: return null
        if (boot() != current.boot) return null
        return (elapsed() - current.elapsed).takeIf { it >= 0L }
    }

    /**
     * The trust verdict, computed from the readings rather than stored, so a clock whose injected
     * readings change between calls cannot keep a stale answer.
     *
     * The anchor is asked first, and the floor only when it cannot answer. The floor is absolute
     * (so it catches a rollback across a reboot the anchor cannot survive) and the anchor is
     * relative (so it judges a clock that is wrong but not moved as anchored); asking the floor
     * first would refuse every anchored boot on a phone whose wall clock is simply off.
     */
    fun trust(): Trust {
        val advanced = advance()
        if (advanced != null) {
            val current = anchor ?: error("advance() answered without an anchor")
            val skew = wall() - current.expectedWall(advanced)
            return when {
                skew < -maxWallSkewMillis -> Trust.WALL_ROLLBACK
                skew > maxWallSkewMillis -> Trust.WALL_FORWARD_JUMP
                // Agreeing with the clock it was made from is not evidence of anything, unless a
                // trusted source made it.
                !current.vouched -> Trust.NO_ANCHOR
                else -> Trust.ANCHORED
            }
        }

        val floor = trustedWallFloor
        if (floor != null && wall() < floor - maxWallSkewMillis) return Trust.WALL_ROLLBACK
        return if (anchor == null) Trust.NO_ANCHOR else Trust.BOOT_CHANGED
    }

    /**
     * True only when the clock is anchored to this boot by a vouched anchor **and** the wall clock
     * has not been moved. Callers that make a security decision from a timestamp ask this and fail
     * closed; [Trust.WALL_ROLLBACK] and [Trust.WALL_FORWARD_JUMP] are refusals, not warnings.
     */
    fun isAnchored(): Boolean = trust() == Trust.ANCHORED

    /**
     * The trusted time, in epoch milliseconds.
     *
     * Within an anchored boot, only elapsed time advances the clock: a wall-clock jump in either
     * direction has no effect on the answer. Without an anchor, wall time is all we have — and
     * [trust] has said it is not trusted.
     */
    fun nowMillis(): Long {
        val advanced = advance() ?: return wall()
        return anchor?.trustedAt(advanced) ?: wall()
    }

    /**
     * The trusted time, or null when there is none.
     *
     * This is the fail-closed form: a caller that must not act on a guessed instant gets nothing to
     * act on, rather than a number it has to remember not to believe.
     */
    fun trustedNowMillis(): Long? = if (isAnchored()) nowMillis() else null

    /**
     * A pause is enforced against monotonic elapsed time while its saved boot is still this boot;
     * a pause from an earlier boot must fall back to its wall deadline, because elapsedRealtime was
     * reset and cannot be compared.
     *
     * The boot check is the **only** thing that decides which clock is used. The anchors in this
     * class answer a different question — whether wall time *now* can be trusted — and they were
     * being asked here as well: a phone with no usable anchor (a fresh install, or a
     * Keystore-backed anchor that failed to read) measured a same-boot pause on the wall clock,
     * which is the one clock a child can move. Two readings from one monotonic clock need no anchor
     * to be compared to each other; a deadline of zero is not a deadline, and falls back to the wall
     * instant the parent asked for (R12-CR-09).
     */
    fun pauseActive(
        untilElapsed: Long,
        untilWall: Long,
        savedBoot: Long,
    ): Boolean {
        if (savedBoot == boot() && untilElapsed > 0L) return elapsed() < untilElapsed
        return wall() < untilWall
    }

    companion object {
        /**
         * How far the wall clock may be from the anchored projection before it is called moved.
         *
         * Two minutes: larger than the drift of an unsynchronised clock over the days an anchor
         * may live, and far smaller than any move that would matter to a deadline (the shortest
         * one this app enforces is a thirty-second lockout ladder step, and a pause is minutes).
         * A tighter bound would call ordinary drift a jump and refuse a legitimate deadline.
         */
        const val DEFAULT_MAX_WALL_SKEW_MILLIS: Long = 2L * 60_000L
    }
}
