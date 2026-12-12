package com.jeffers.phonediary.data

import java.util.concurrent.atomic.AtomicReference

/**
 * Whether this family has latched split custody (W12-02C owns the store that fills this in).
 *
 * The rule this exists for is R10-05's client half. Once a family latches split custody, a v1
 * policy is no longer acceptable: v1 signs the body alone, so its bytes carry no family, no
 * device and no revision, and a latched family's whole point is that a compromise of the
 * server cannot hand the phone a rule the parents did not co-sign. A v1 envelope cannot prove
 * who issued it, so accepting one after the latch would quietly undo the latch.
 *
 * Until the latch exists there is nothing to refuse, so the default reader says "not latched".
 * It is a seam rather than a constant because the alternative — reading a preference from
 * `:core-data` — would be a second home for a fact the vault owns, and two homes for one fact
 * drift. `W12-02C` installs the reader from the `DeviceKeyVault`-backed store, exactly as
 * `PinnedSigningKeys` is installed at startup.
 */
object CustodyLatch {
    private val reader = AtomicReference<() -> Boolean> { false }

    /**
     * Installs the store that knows. Called once, from `Application.onCreate`, before any
     * policy can be applied; a second call replaces the first so a test cannot leak into the
     * next one.
     */
    fun install(read: () -> Boolean) {
        reader.set(read)
    }

    /** Back to the unlatched default; used by tests. */
    fun reset() {
        reader.set { false }
    }

    /**
     * A reader that throws is read as latched: a policy path that cannot tell must not accept
     * the weaker envelope, and refusing a policy leaves the last good one in force — a phone
     * still enforcing yesterday's rules rather than none.
     */
    fun latched(): Boolean = runCatching { reader.get().invoke() }.getOrDefault(true)
}
