package com.jeffers.phonediary.security

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock

/**
 * Where the trusted clock's memory lives, and the one rule for changing it.
 *
 * The anchor is a *pair* of observations (see [TrustedTimeAnchor]), so it can only be written at a
 * moment when both are available: [learn] takes the server's instant and the phone's readings
 * together. It is never rewritten from a wall reading alone, because that would make every clock
 * change the new truth.
 *
 * **Why it is sealed.** The anchor holds no secret, but it decides whether the wall clock may be
 * believed: a child who can edit it can erase the evidence of a clock change and have the next
 * launch adopt the moved clock as the anchor. It is therefore stored through [seal]/[open] bound to
 * [VaultDomains.CLOCK_ANCHOR] (the app's hardware-backed wrapping key in production), so an edit is
 * a value that does not open rather than a new anchor. A value that does not open is
 * [TrustedTimeAnchor.EMPTY] — no trusted time at all, which every caller treats as a refusal, never
 * as "no change".
 *
 * The lambdas are the same seam [TrustedClock] uses: this class is testable on a JVM that has
 * neither Android nor a Keystore.
 */
class TrustedClockStore(
    private val preferences: SharedPreferences,
    private val seal: (ByteArray) -> String,
    private val open: (String) -> ByteArray?,
    private val elapsed: () -> Long = { SystemClock.elapsedRealtime() },
    private val wall: () -> Long = { System.currentTimeMillis() },
    private val boot: () -> Long = { BootCount.UNKNOWN },
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
        { plain -> DeviceKeyVault.seal(plain, VaultDomains.CLOCK_ANCHOR) },
        { stored ->
            runCatching { DeviceKeyVault.openTagged(stored, VaultDomains.CLOCK_ANCHOR).plaintext }
                .getOrNull()
        },
        boot = { BootCount.read(context.applicationContext) },
    )

    /**
     * What this phone remembers, or [TrustedTimeAnchor.EMPTY].
     *
     * Three ways to get nothing, all deliberately the same answer: no record, a record that does
     * not open (edited, or written by a Keystore this phone no longer has), and a record whose
     * numbers are impossible ([TrustedTimeAnchor.parse] refuses those).
     */
    @Synchronized
    fun anchor(): TrustedTimeAnchor {
        val stored = preferences.getString(KEY_ANCHOR, null) ?: return TrustedTimeAnchor.EMPTY
        val plain = open(stored) ?: return TrustedTimeAnchor.EMPTY
        return TrustedTimeAnchor.parse(String(plain, Charsets.UTF_8))
    }

    /** The clock over the stored anchor and this phone's live readings. */
    @Synchronized
    fun clock(): TrustedClock = anchor().clock(elapsed = elapsed, wall = wall, boot = boot)

    /**
     * Takes [serverMillis] as the truth, with the readings taken now, and answers whether it was
     * stored.
     *
     * Refused (false) when the server's time is behind what this phone already trusted: the floor
     * is a high-water mark, and lowering it on request is exactly what a rolled-back clock would
     * ask for. Also refused when the write cannot be read back, because an anchor that exists only
     * in memory is gone at the next launch and the caller should not report success for it.
     */
    @Synchronized
    fun learn(serverMillis: Long): Boolean {
        if (serverMillis <= 0L) return false
        val current = anchor()
        if (serverMillis + ALLOWED_SERVER_LAG_MILLIS < current.floor) return false
        val updated = current.learn(serverMillis, wall(), elapsed(), boot())
        return write(updated)
    }

    /**
     * Raises the floor to a wall instant the caller has already decided is trustworthy (for example
     * the instant a verified policy names).
     *
     * The anchor itself is untouched: a floor is a bound, not an observation.
     */
    @Synchronized
    fun raiseFloor(candidate: Long): Boolean {
        if (candidate <= 0L) return false
        val current = anchor()
        if (candidate <= current.floor) return false
        return write(current.withFloor(candidate))
    }

    private fun write(anchor: TrustedTimeAnchor): Boolean {
        val sealed = seal(anchor.encode().toByteArray(Charsets.UTF_8))
        // commit(), not apply(): the next call reads it back through the Keystore, and an anchor
        // that is still in memory when the process dies is one the phone never had.
        if (!preferences.edit().putString(KEY_ANCHOR, sealed).commit()) return false
        // Read back through the same opening path the next launch will use, so a value this
        // process cannot open is not reported as stored.
        return anchor() == anchor
    }

    companion object {
        const val PREFERENCES_NAME: String = "pd_trusted_clock"
        private const val KEY_ANCHOR = "anchor"

        /**
         * How far behind the floor a server time may be before it is refused.
         *
         * The server's own clock is authoritative, but a phone's floor can be a few minutes ahead
         * because a previous answer was rounded or the wall was briefly fast; refusing
         * exactly-equal-or-lower would make one bad reading permanent. An hour is far larger than
         * that and far smaller than a real rollback.
         */
        const val ALLOWED_SERVER_LAG_MILLIS: Long = 60L * 60_000L
    }
}
