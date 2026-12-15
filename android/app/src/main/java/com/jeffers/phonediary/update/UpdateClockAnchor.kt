package com.jeffers.phonediary.update

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import java.time.Instant
import java.time.OffsetDateTime

/**
 * Where the updater's idea of "now" comes from, and why it is not `System.currentTimeMillis()`.
 *
 * A release pin carries an expiry, and an expiry compared against a clock the phone's user can
 * move is not a deadline: a child who sets the date back a year makes last month's approval
 * valid again, and an attacker with a settings screen can do the same thing deliberately. The
 * server already tells every phone what time it is — `rpc_sync_v1` answers `server_time` — so the
 * anchor is the pair *(server time, elapsed realtime at the moment it arrived, boot it arrived
 * in)*.
 *
 * Within one boot, `elapsedRealtime()` is a measurement rather than a claim, so the anchored
 * clock advances with it and a wall-clock jump has no effect at all. After a reboot the elapsed
 * baseline is meaningless; the anchor is treated as absent until the next sync, and the gate
 * refuses rather than pretending — "we cannot tell what time it is" is never "the pin is still
 * good".
 *
 * A week-old anchor is also treated as absent: an anchor that old still advances correctly, but
 * nothing has corroborated it since, and the cost of refusing is a phone that waits for the
 * next sync rather than one that installs a build after its approval lapsed.
 */
data class SyncAnchor(
    val bootCount: Int,
    val elapsedMillis: Long,
    val serverMillis: Long,
)

object UpdateClockAnchor {
    /** Past this age an anchor still ticks but nothing has vouched for it; refuse. */
    const val MAX_AGE_MILLIS = 7L * 24 * 60 * 60 * 1000

    /**
     * `rpc_sync_v1`'s `server_time`, as epoch milliseconds.
     *
     * Postgres renders `now()` with an offset (`2026-12-14T18:00:00.123456+00:00`), which
     * `Instant.parse` refuses because it wants a `Z`. Both spellings are tried and an
     * unreadable answer is 0, which the store treats as "no anchor" — the same direction as a
     * missing one, rather than a rollback to the epoch.
     */
    fun epochMillis(raw: String?): Long {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return 0L
        return runCatching { Instant.parse(text).toEpochMilli() }.getOrNull()
            ?: runCatching { OffsetDateTime.parse(text).toInstant().toEpochMilli() }.getOrNull()
            ?: 0L
    }

    /**
     * The gate's clock, projected from a stored anchor and the phone's own monotonic reading.
     *
     * Pure, so the eight clock cases are testable on a JVM with no device: the caller supplies
     * the readings rather than the function reaching for them.
     */
    fun project(
        anchor: SyncAnchor?,
        bootCount: Int,
        elapsedMillis: Long,
        wallMillis: Long,
    ): SelfUpdateReleaseGate.Clock {
        if (anchor == null || anchor.bootCount != bootCount) {
            return SelfUpdateReleaseGate.Clock(nowMillis = wallMillis, anchored = false)
        }
        val advanced = elapsedMillis - anchor.elapsedMillis
        // A negative advance inside one boot means the stored reading came from a different
        // monotonic base; treat it as no anchor rather than clamping to the server time.
        if (advanced < 0) return SelfUpdateReleaseGate.Clock(nowMillis = wallMillis, anchored = false)
        if (advanced > MAX_AGE_MILLIS) return SelfUpdateReleaseGate.Clock(nowMillis = wallMillis, anchored = false)
        return SelfUpdateReleaseGate.Clock(nowMillis = anchor.serverMillis + advanced, anchored = true)
    }
}

/**
 * Persists the anchor. Metadata only: a boot number, a monotonic reading and a server time.
 *
 * SharedPreferences rather than the encrypted store because none of the three values is a
 * secret, and because the updater reads this on every attempt — including from a Device Owner
 * worker that must not need the key vault to be unlocked to answer "what time does the server
 * think it is".
 */
class UpdateClockAnchorStore(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val preferences =
        appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    /** Called from the sync path with the `server_time` the server just answered with. */
    @Synchronized
    fun record(serverEpochMillis: Long) {
        if (serverEpochMillis <= 0) return
        preferences
            .edit()
            .putInt(KEY_BOOT_COUNT, bootCount())
            .putLong(KEY_ELAPSED_MILLIS, SystemClock.elapsedRealtime())
            .putLong(KEY_SERVER_MILLIS, serverEpochMillis)
            .apply()
    }

    @Synchronized
    fun clock(): SelfUpdateReleaseGate.Clock =
        UpdateClockAnchor.project(
            anchor = stored(),
            bootCount = bootCount(),
            elapsedMillis = SystemClock.elapsedRealtime(),
            wallMillis = System.currentTimeMillis(),
        )

    private fun stored(): SyncAnchor? {
        val serverMillis = preferences.getLong(KEY_SERVER_MILLIS, 0L)
        if (serverMillis <= 0L) return null
        return SyncAnchor(
            bootCount = preferences.getInt(KEY_BOOT_COUNT, -1),
            elapsedMillis = preferences.getLong(KEY_ELAPSED_MILLIS, -1L),
            serverMillis = serverMillis,
        )
    }

    /**
     * Android's boot counter, or -1 when the settings provider will not answer.
     *
     * -1 never equals a stored value, so an unreadable counter reads as "different boot" and the
     * clock is unanchored — the same direction as every other failure here.
     */
    private fun bootCount(): Int =
        runCatching {
            Settings.Global.getInt(appContext.contentResolver, Settings.Global.BOOT_COUNT, -1)
        }.getOrDefault(-1)

    private companion object {
        const val PREFERENCES_NAME = "phone_diary_update_clock"
        const val KEY_BOOT_COUNT = "boot_count"
        const val KEY_ELAPSED_MILLIS = "elapsed_millis"
        const val KEY_SERVER_MILLIS = "server_millis"
    }
}
