package com.jeffers.phonediary.security

import android.content.ContentResolver
import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import android.util.Log

/**
 * One boot, as this phone recorded it.
 *
 * [count] is this phone's own boot number, not the platform's: it starts at one and moves forward
 * once per recorded boot. [lastElapsed] is the monotonic reading taken in that boot and [lastPlatform]
 * is `Settings.Global.BOOT_COUNT` at the same moment, or [BootCount.UNKNOWN].
 *
 * [tampered] is the phone saying that the stored record did not verify, or claimed a count below one
 * it had already recorded. It is not an exception: a boot identity that cannot be trusted is still
 * an identity, and the callers that must refuse (a lockout, a graduation date) refuse on it.
 */
data class BootIdentity(
    val count: Long,
    val lastElapsed: Long,
    val lastPlatform: Long,
    val tampered: Boolean = false,
) {
    fun encode(): String = "$count|$lastElapsed|$lastPlatform"

    companion object {
        /**
         * Reads an encoded identity, or null when the text is not one.
         *
         * A count below one is refused rather than normalised: the first boot is one, so a zero can
         * only come from an edit, and treating it as "no record" is how an edited record gets the
         * fresh-install path instead of the tamper path.
         */
        fun parse(text: String?): BootIdentity? {
            val parts = text?.split('|') ?: return null
            if (parts.size != 3) return null
            val count = parts[0].toLongOrNull() ?: return null
            val elapsed = parts[1].toLongOrNull() ?: return null
            val platform = parts[2].toLongOrNull() ?: return null
            if (count < 1L || elapsed < 0L) return null
            return BootIdentity(count, elapsed, platform)
        }
    }
}

/**
 * Which boot this is, persisted so a deadline can be filed under it.
 *
 * `elapsedRealtime` is monotonic inside one boot but restarts at zero on every reboot, so a deadline
 * measured against it is a statement about one boot and about nothing after it.
 * `Settings.Global.BOOT_COUNT` names the boot, but a settings read can fail, and it is a *platform*
 * count: it says nothing about whether this phone's own record was edited while the phone was off.
 *
 * So this object keeps its own count, in device-protected storage, and moves it from evidence:
 *
 *  - **once per boot**: a changed platform count, or a monotonic reading smaller than the stored
 *    one, is a reboot. The reading that proved it is persisted with the new count, so a second call
 *    in the same boot sees no change and does not count again;
 *  - **never backwards**: a count below the stored high-water mark is impossible without an edit or
 *    a restored old file, so it is treated as tampering instead of being believed;
 *  - **and never silently**: an edited record, a lost wrapping key and an impossible regression all
 *    produce an identity with [BootIdentity.tampered] set, counting forward from the last value this
 *    phone can still vouch for.
 *
 * **What the record is, and is not.** It is sealed by [DeviceKeyVault] under
 * [VaultDomains.BOOT_IDENTITY], so an edit is a value that does not open rather than a new boot
 * number. What that buys is exactly what the Keystore boundary already buys elsewhere: a copy of the
 * preferences file off the phone is ciphertext. It does not stop someone running code inside the
 * app's sandbox, and nothing here claims it does.
 *
 * **Device-protected storage** because the guard, the block screen and the accessibility service read
 * this count while the phone may be locked, before any user unlock, and credential-encrypted storage
 * is not readable there. The file holds a boot number and two readings, never a secret, and the app's
 * data-extraction rules keep it out of backup like the rest of the app's data.
 *
 * [UNKNOWN] is not a fallback that guesses. A caller that cannot read the count must treat it as an
 * identity matching nothing, because the alternative is the defect R12-CR-07 names: a lockout armed
 * on a long-running boot, compared against a few seconds of uptime after a restart, and a parent's
 * code refused for as long as the previous boot had lasted.
 */
object BootCount {
    const val UNKNOWN = -1L

    /** The preference file name, shared by every reader of the count. */
    const val PREFERENCES_NAME = "pd_boot_identity"

    private const val TAG = "PD_BOOTCOUNT"

    /** The preference key of the encoded [BootIdentity]. */
    const val KEY_RECORD = "record"

    /** The preference key of the highest count this phone ever recorded. */
    const val KEY_HIGH_WATER = "high_water"

    /** How far the monotonic reading must move before a same-boot refresh is written. */
    private const val REFRESH_AFTER_MILLIS = 60_000L

    /**
     * Where the count is kept.
     *
     * An interface rather than a `SharedPreferences` for the same reason [TrustedClock] takes its
     * readings as lambdas: the increment and tamper rules are the part worth testing, and a JVM test
     * has no Android and no Keystore.
     */
    interface Store {
        /** The text stored under [key], or null when there is nothing there. */
        fun read(key: String): String?

        /** True when [key] holds something that does not open: an edit, or a lost key. */
        fun unreadable(key: String): Boolean

        /**
         * Writes [value] under [key].
         *
         * [durable] is true for the boot count itself: a count that exists only in memory is exactly
         * the record a reboot loses, and the next boot would count from the one before it. A refresh
         * of the last monotonic reading may be asynchronous, because losing it costs only the weaker
         * of the two reboot signals.
         */
        fun write(
            key: String,
            value: String,
            durable: Boolean = true,
        )
    }

    /**
     * The production store: device-protected preferences, every value sealed by the vault.
     *
     * A sealing failure (no Keystore on this device, or a key that was wiped) makes [write] a no-op
     * rather than a crash. The next read then finds nothing, which is the fresh-install answer, and a
     * phone in that state has already lost every other secret it holds.
     */
    fun store(context: Context): Store =
        SealedPreferencesStore(
            context
                .createDeviceProtectedStorageContext()
                .getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
        )

    /** A [Store] over any preferences, sealed with the app's wrapping key. */
    class SealedPreferencesStore(
        private val preferences: SharedPreferences,
    ) : Store {
        override fun read(key: String): String? = preferences.getString(key, null)?.let(::open)

        override fun unreadable(key: String): Boolean {
            val stored = preferences.getString(key, null) ?: return false
            return open(stored) == null
        }

        override fun write(
            key: String,
            value: String,
            durable: Boolean,
        ) {
            val sealed = runCatching { seal(value) }.getOrNull() ?: return
            val editor = preferences.edit().putString(key, sealed)
            if (durable) editor.commit() else editor.apply()
        }

        private fun seal(value: String): String {
            val bytes = value.toByteArray(Charsets.UTF_8)
            return DeviceKeyVault.seal(bytes, VaultDomains.BOOT_IDENTITY)
        }

        private fun open(stored: String): String? =
            runCatching {
                String(DeviceKeyVault.openTagged(stored, VaultDomains.BOOT_IDENTITY).plaintext, Charsets.UTF_8)
            }.getOrNull()
    }

    /** The platform's boot count, or [UNKNOWN] when the settings provider will not answer. */
    fun platformCount(context: Context): Long = platformCount(context.contentResolver)

    private fun platformCount(resolver: ContentResolver): Long =
        runCatching {
            Settings.Global.getInt(resolver, Settings.Global.BOOT_COUNT, -1)
        }.getOrDefault(-1)
            .toLong()
            .takeIf { it >= 0L }
            ?: UNKNOWN

    /**
     * A per-process memo of the identity, so the capture path does not open the vault per event.
     *
     * A hit requires the monotonic reading to have moved forward and the platform count to be
     * unchanged: a reading that went backwards is a reboot, and a changed count is one too. Callers
     * that need an isolated answer (a test, or a tool) pass a fresh cache rather than sharing this
     * process's.
     */
    class Cache {
        private var identity: BootIdentity? = null
        private var elapsed: Long = UNKNOWN
        private var platform: Long = UNKNOWN

        @Synchronized
        fun get(
            elapsedNow: Long,
            platformNow: Long,
            compute: () -> BootIdentity,
        ): BootIdentity {
            val hit = identity
            if (hit != null && elapsedNow >= elapsed && platformNow == platform) return hit
            val fresh = compute()
            identity = fresh
            elapsed = elapsedNow
            platform = platformNow
            return fresh
        }
    }

    private val processCache = Cache()

    /**
     * The current boot, from this phone's own durable record.
     */
    fun current(
        context: Context,
        elapsed: () -> Long = { SystemClock.elapsedRealtime() },
        platform: () -> Long = { platformCount(context) },
        cache: Cache = processCache,
    ): BootIdentity {
        val elapsedNow = elapsed()
        val platformNow = platform()
        return cache.get(elapsedNow, platformNow) { identify(store(context), elapsedNow, platformNow) }
    }

    /** The current boot's count alone, or [UNKNOWN] when the record cannot be read at all. */
    fun read(context: Context): Long = runCatching { current(context).count }.getOrDefault(UNKNOWN)

    /**
     * The one decision: given what is stored and what the platform says, which boot is this, and does
     * anything about it look edited?
     *
     * Pure apart from the [Store] it is handed, so every case below is a unit test: a first boot, an
     * ordinary reboot, a repeated call in one boot, a reboot the settings provider cannot report (the
     * monotonic reading went backwards), an edited record, a count that went backwards, and a
     * platform count that went backwards.
     */
    fun identify(
        store: Store,
        elapsedNow: Long,
        platformNow: Long,
    ): BootIdentity {
        val stored = BootIdentity.parse(store.read(KEY_RECORD))
        val unreadable = store.unreadable(KEY_RECORD) || store.unreadable(KEY_HIGH_WATER)
        val highWater = store.read(KEY_HIGH_WATER)?.toLongOrNull() ?: UNKNOWN

        if (distrusted(stored, highWater, platformNow, unreadable)) {
            val known = maxOf(stored?.count ?: 0L, highWater, 0L)
            val count = if (platformNow >= 0L) maxOf(platformNow + 1, known + 1) else known + 1
            Log.w(
                TAG,
                "boot identity does not verify (stored=${stored?.count ?: UNKNOWN}, highWater=$highWater, " +
                    "unreadable=$unreadable, platform=$platformNow); counting forward from $count",
            )
            return persist(store, BootIdentity(count, elapsedNow, platformNow, tampered = true))
        }

        if (stored == null) {
            // Nothing here yet. The platform count is the best name for this boot; a phone that will
            // not say gets one, the first boot this record has seen.
            val count = if (platformNow >= 0L) platformNow + 1 else 1L
            return persist(store, BootIdentity(count, elapsedNow, platformNow))
        }

        if (isNewBoot(stored, elapsedNow, platformNow)) {
            return persist(store, BootIdentity(stored.count + 1, elapsedNow, platformNow))
        }

        // Same boot as last time. Refresh the reading so a later restart is measured from a recent
        // one, but only when it has moved by a minute: this runs on every event capture, and a write
        // per event would be a cost with no benefit. The refresh is asynchronous because the count is
        // what must be durable, not the reading.
        val same =
            BootIdentity(
                count = stored.count,
                lastElapsed = maxOf(stored.lastElapsed, elapsedNow),
                lastPlatform = if (platformNow >= 0L) platformNow else stored.lastPlatform,
            )
        if (kotlin.math.abs(elapsedNow - stored.lastElapsed) > REFRESH_AFTER_MILLIS) {
            store.write(KEY_RECORD, same.encode(), durable = false)
        }
        return same
    }

    /**
     * Whether the stored record must be disbelieved.
     *
     * Four independent reasons, and none of them is believed. A value that does not open was edited
     * (or its key is gone); a count below the high-water mark was edited or restored from an older
     * copy; a record that is gone while the mark survives was deleted; and a platform count that went
     * backwards is something the platform never does on its own.
     */
    private fun distrusted(
        stored: BootIdentity?,
        highWater: Long,
        platformNow: Long,
        unreadable: Boolean,
    ): Boolean {
        val regressed = stored != null && highWater >= 0L && stored.count < highWater
        val platformRegressed =
            stored != null && platformNow >= 0L && stored.lastPlatform >= 0L && platformNow < stored.lastPlatform
        val missingButKnown = stored == null && (unreadable || highWater >= 0L)
        return missingButKnown || unreadable || regressed || platformRegressed
    }

    /**
     * Whether this is a reboot rather than the same boot read again.
     *
     * Either signal alone is enough, and either alone has a blind spot the other covers: the platform
     * count names the boot exactly but the settings provider can refuse to answer, and a monotonic
     * reading that went backwards is a reboot the phone cannot miss but can be taken too early
     * after (a reading in the first seconds of a new boot can still exceed the stored one).
     */
    private fun isNewBoot(
        stored: BootIdentity,
        elapsedNow: Long,
        platformNow: Long,
    ): Boolean {
        val platformChanged = platformNow >= 0L && stored.lastPlatform >= 0L && platformNow != stored.lastPlatform
        return platformChanged || elapsedNow < stored.lastElapsed
    }

    private fun persist(
        store: Store,
        identity: BootIdentity,
    ): BootIdentity {
        store.write(KEY_RECORD, identity.encode())
        val highWater = store.read(KEY_HIGH_WATER)?.toLongOrNull() ?: UNKNOWN
        if (identity.count > highWater) store.write(KEY_HIGH_WATER, identity.count.toString())
        return identity
    }
}
