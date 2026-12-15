package com.jeffers.phonediary.security

/**
 * Wall time is a claim the device makes. Elapsed time within one boot is a
 * measurement Android makes, so it wins whenever both describe the same boot.
 *
 * A child who moves the clock forward cannot skip a pause; one who moves it back
 * cannot extend it. After a reboot the elapsed anchor is meaningless and we fall
 * back to wall time — honestly, by reporting `isAnchored() == false`, so callers
 * can refuse to pretend the measurement is trustworthy.
 *
 * The anchor is injected rather than read from SharedPreferences here: the clock
 * decides *how* to combine timestamps, while the store decides *which* timestamp
 * was last trusted. Keeping those apart is what makes the eight clock cases
 * runnable on a JVM without Android.
 */
class TrustedClock(
    private val elapsed: () -> Long,
    private val wall: () -> Long,
    private val boot: () -> Long,
    private val anchorElapsed: Long? = null,
    private val anchorWall: Long? = null,
    private val anchorBoot: Long? = null,
) {
    /** True only when the anchors exist and still describe this boot. */
    fun isAnchored(): Boolean {
        if (anchorElapsed == null || anchorWall == null || anchorBoot == null) return false
        return boot() == anchorBoot
    }

    /**
     * The trusted time, in epoch milliseconds.
     *
     * Within an anchored boot, only elapsed time advances the clock: a wall-clock
     * jump in either direction has no effect. Without an anchor, wall time is all
     * we have — and the caller has been told it is not trusted.
     */
    fun nowMillis(): Long {
        val anchorE = anchorElapsed
        val anchorW = anchorWall
        if (anchorE == null || anchorW == null || !isAnchored()) return wall()
        val advanced = elapsed() - anchorE
        return if (advanced < 0) anchorW else anchorW + advanced
    }

    /**
     * A pause is enforced against monotonic elapsed time while its saved boot is
     * still this boot; a pause from an earlier boot must fall back to its wall
     * deadline, because elapsedRealtime was reset and cannot be compared.
     *
     * The boot check is the **only** thing that decides which clock is used. The
     * anchors in this class answer a different question — whether wall time *now*
     * can be trusted — and they were being asked here as well: a phone with no
     * usable anchor (a fresh install, or a Keystore-backed anchor that failed to
     * read) measured a same-boot pause on the wall clock, which is the one clock a
     * child can move. Two readings from one monotonic clock need no anchor to be
     * compared to each other; a deadline of zero is not a deadline, and falls back
     * to the wall instant the parent asked for (R12-CR-09).
     */
    fun pauseActive(
        untilElapsed: Long,
        untilWall: Long,
        savedBoot: Long,
    ): Boolean {
        if (savedBoot == boot() && untilElapsed > 0L) return elapsed() < untilElapsed
        return wall() < untilWall
    }
}
