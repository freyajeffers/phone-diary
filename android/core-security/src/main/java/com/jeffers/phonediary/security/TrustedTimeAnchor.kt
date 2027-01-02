package com.jeffers.phonediary.security

/**
 * The trusted clock's memory across restarts, and the rules for repairing it.
 *
 * [TrustedClock] is stateless on purpose: it decides *how* to combine a wall instant, a monotonic
 * reading and a boot identity. This is the other half — what the phone remembers between runs, and
 * what it does when that memory cannot be believed.
 *
 * Three numbers are kept:
 *
 *  - the **anchor**: one trusted instant (the server's `server_time`), the phone's wall reading at
 *    the same moment, the monotonic reading, and the boot all of it was taken in. The pair of wall
 *    readings is what makes a *move* detectable: inside that boot the phone's clock must advance
 *    exactly as far as the monotonic clock did, whatever the offset from the server was.
 *  - the **floor**: the largest instant a trusted source ever vouched for. Epoch time does not go
 *    backwards by itself, so a wall reading below the floor is a rollback even after a reboot has
 *    invalidated the anchor.
 *  - nothing else. There is deliberately no "last seen wall" separate from the anchor's local
 *    reading: two similar numbers with different update rules is how one of them goes stale.
 *
 * **What a reboot costs, and how it is repaid.** A reboot invalidates the elapsed anchor; the floor
 * survives it, so a rollback is still caught, but the clock is not *anchored* until a trusted source
 * speaks again. That source is the server's `server_time`, already carried by every sync: [learn]
 * takes it with the phone's readings at the moment it arrived and writes a fresh anchor. Until then
 * callers that need trusted time fail closed, which is the correct cost of not knowing.
 *
 * **Tampering.** The stored copy is sealed by the caller under [VaultDomains.CLOCK_ANCHOR] (see
 * `TrustedClockStore`), so an edited value fails to open rather than being read as a new anchor.
 * [parse] also refuses a document whose numbers are internally impossible, so a copy that opens but
 * makes no sense is treated as absent instead of as an anchor in the future.
 */
data class TrustedTimeAnchor(
    /** The instant a trusted source vouched for. */
    val anchorWall: Long,
    /** What this phone's wall clock read at the same moment. */
    val localWall: Long,
    val anchorElapsed: Long,
    val anchorBoot: Long,
    /** The largest instant a trusted source ever vouched for; 0 when none has. */
    val floor: Long,
) {
    fun encode(): String = "$VERSION|$anchorWall|$localWall|$anchorElapsed|$anchorBoot|$floor"

    /**
     * True when this anchor names a real observation.
     *
     * [EMPTY] does not: its boot is -1 and its instants are 0. It must be handed to [TrustedClock] as
     * *absent* anchors rather than as a boot that matches nothing, because "nothing was ever
     * anchored" and "the anchor is from another boot" are different answers, and only the second one
     * means a reboot happened.
     */
    val isPresent: Boolean get() = anchorBoot >= 0L && anchorWall > 0L

    /**
     * A clock over these numbers, with the readings injected.
     *
     * The floor is passed only when it is positive: a stored 0 is "nothing was ever trusted", and
     * passing a floor of 0 would make the epoch itself a claim worth defending. The anchor is passed
     * only when [isPresent], and is vouched for: this value can only be written by a trusted source
     * ([learn]).
     */
    fun clock(
        elapsed: () -> Long,
        wall: () -> Long,
        boot: () -> Long,
    ): TrustedClock {
        val observed =
            TrustedClock.Anchor(
                trustedWall = anchorWall,
                localWall = localWall,
                elapsed = anchorElapsed,
                boot = anchorBoot,
                vouched = true,
            )
        return TrustedClock(
            elapsed = elapsed,
            wall = wall,
            boot = boot,
            anchor = observed.takeIf { isPresent },
            trustedWallFloor = floor.takeIf { it > 0L },
        )
    }

    /**
     * This anchor after a trusted source said [serverMillis] while this phone read [localMillis] at
     * `(elapsedNow, bootNow)`.
     *
     * The floor rises to the vouched instant. A server time that would move the floor *backwards* is
     * refused by the caller rather than stored: the floor is a high-water mark, and lowering it on
     * request is exactly what a rollback wants.
     */
    fun learn(
        serverMillis: Long,
        localMillis: Long,
        elapsedNow: Long,
        bootNow: Long,
    ): TrustedTimeAnchor =
        TrustedTimeAnchor(
            anchorWall = serverMillis,
            localWall = localMillis,
            anchorElapsed = elapsedNow,
            anchorBoot = bootNow,
            floor = maxOf(floor, serverMillis),
        )

    /** This anchor with its floor raised to [candidate], never lowered. */
    fun withFloor(candidate: Long): TrustedTimeAnchor = if (candidate > floor) copy(floor = candidate) else this

    companion object {
        private const val VERSION = "pdtc1"

        /** The anchor a fresh install has: nothing anchored, nothing trusted. */
        val EMPTY = TrustedTimeAnchor(anchorWall = 0L, localWall = 0L, anchorElapsed = 0L, anchorBoot = -1L, floor = 0L)

        /**
         * Reads a stored document, or [EMPTY].
         *
         * [EMPTY] rather than an exception for every failure: a corrupt anchor is a phone with no
         * trusted time, which fails closed at every caller, and that is the same state as a fresh
         * install. The one thing it must never do is read a broken document as a *valid* anchor,
         * which is why every field is checked and the boot is required to be a real count.
         */
        fun parse(text: String?): TrustedTimeAnchor {
            val parts = text?.trim()?.split('|')
            if (parts == null || parts.size != 6 || parts[0] != VERSION) return EMPTY
            val numbers = parts.drop(1).map { it.toLongOrNull() ?: return EMPTY }
            val wall = numbers[0]
            val local = numbers[1]
            val elapsed = numbers[2]
            val boot = numbers[3]
            val floor = numbers[4]
            // An anchor is only an anchor if it names a boot and a positive instant. The floor is
            // deliberately NOT required to be at or below the anchor: it is a high-water mark, so a
            // small server-time correction leaves it above the newest anchor. A floor that is too
            // high can only make the clock more suspicious (a rollback), never more trusted, so it
            // is not a reason to discard the document.
            if (boot < 0L || wall <= 0L || local < 0L || elapsed < 0L || floor < 0L) return EMPTY
            return TrustedTimeAnchor(wall, local, elapsed, boot, floor)
        }
    }
}
