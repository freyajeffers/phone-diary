package com.jeffers.phonediary.security

import android.content.Context
import android.util.Log

/**
 * The phone's own copy of the break-glass seed, and what it remembers about attempts.
 *
 * The seed is never stored in the clear: [DeviceKeyVault] wraps it with a non-exportable
 * Keystore key (StrongBox when the device has one), so a copy of this app's preferences
 * file is ciphertext. That is the same boundary the device's Ed25519 key already relies
 * on, and it is the only one worth claiming: the seed must be readable inside the app
 * sandbox while a child is staring at a block screen.
 *
 * `registered` means "the server has a sealed copy", not "we have a seed". Until the
 * upload succeeds the seed exists but nothing off-device can derive from it, so a parent
 * asking the portal for a code is told to try again rather than given digits that can
 * never match.
 */
class BreakGlassStore(
    context: Context,
) {
    private val prefs = context.getSharedPreferences("break_glass", Context.MODE_PRIVATE)

    /** True only when a seed exists *and* the server holds its sealed copy. */
    fun isRegistered(): Boolean = prefs.getBoolean(KEY_UPLOADED, false) && prefs.getString(KEY_SEED, null) != null

    /** The unwrapped seed, or null when there is none (or the Keystore key is gone). */
    fun seed(): ByteArray? {
        val wrapped = prefs.getString(KEY_SEED, null) ?: return null
        return runCatching {
            val opened = DeviceKeyVault.openTagged(wrapped, VaultDomains.BREAKGLASS_SEED)
            if (opened.legacy) {
                // Written before slots existed: rewrapped under this store's own label on the
                // first read, so the unlabelled form cannot be transplanted into another slot
                // from the next launch onwards (R12-A2-04).
                prefs
                    .edit()
                    .putString(KEY_SEED, DeviceKeyVault.seal(opened.plaintext, VaultDomains.BREAKGLASS_SEED))
                    .apply()
            }
            opened.plaintext
        }.onFailure { error -> Log.w(TAG, "break-glass seed cannot be unwrapped", error) }
            .getOrNull()
    }

    /**
     * The seed, generating and storing one on first use.
     *
     * Null means this phone cannot hold a seed at all — an unusable Keystore — and the
     * caller must say so instead of pretending break-glass is available.
     */
    fun ensureSeed(): ByteArray? {
        seed()?.let { return it }
        if (!DeviceKeyVault.isAvailable()) return null
        val fresh = BreakGlass.newSeed()
        val wrapped =
            runCatching { DeviceKeyVault.seal(fresh, VaultDomains.BREAKGLASS_SEED) }.getOrNull()
                ?: return null
        prefs
            .edit()
            .putString(KEY_SEED, wrapped)
            .putBoolean(KEY_UPLOADED, false)
            .apply()
        return fresh
    }

    /** The server accepted the seed; a parent can now be given a code for this phone. */
    fun markUploaded() {
        prefs
            .edit()
            .putBoolean(KEY_UPLOADED, true)
            .putLong(KEY_LAST_ATTEMPT, 0L)
            .apply()
    }

    /**
     * Whether another upload is worth trying.
     *
     * A failed attempt is retried on the next sync until an hour has passed, then hourly:
     * a database with no KEK answers every attempt with the same refusal, and a phone that
     * asks on every fifteen-minute sync forever is a battery leak with a stack trace.
     */
    fun shouldTry(nowMillis: Long): Boolean = nowMillis - prefs.getLong(KEY_LAST_ATTEMPT, 0L) >= RETRY_AFTER_MILLIS

    fun recordAttempt(nowMillis: Long) {
        prefs.edit().putLong(KEY_LAST_ATTEMPT, nowMillis).apply()
    }

    fun state(): BreakGlassState {
        val steps =
            BreakGlass.SCOPES
                .mapNotNull { scope ->
                    val step = prefs.getLong(stepKey(scope), -1L)
                    if (step >= 0) scope to step else null
                }.toMap()
        return BreakGlassState(
            lastStepByScope = steps,
            failures = prefs.getInt(KEY_FAILURES, 0),
            lockedUntilElapsedMillis = prefs.getLong(KEY_LOCKED_UNTIL, 0L),
            lockedBootCount = prefs.getLong(KEY_LOCKED_BOOT, BreakGlass.UNKNOWN_BOOT),
        )
    }

    /**
     * Writes a verdict's state, and answers whether the phone actually has it.
     *
     * `commit()`, not `apply()`, and the caller applies the action only after this returns
     * true. An accepted code spends a step; if the step were still in memory when the app
     * died, the same eight digits would open a second block after the restart — the replay
     * rule is only a rule if the record of it is durable *before* the effect (R12-CR-09).
     */
    fun saveState(state: BreakGlassState): Boolean {
        val editor = prefs.edit()
        for ((scope, step) in state.lastStepByScope) {
            editor.putLong(stepKey(scope), step)
        }
        val written =
            editor
                .putInt(KEY_FAILURES, state.failures)
                .putLong(KEY_LOCKED_UNTIL, state.lockedUntilElapsedMillis)
                .putLong(KEY_LOCKED_BOOT, state.lockedBootCount)
                .commit()
        if (!written) Log.w(TAG, "break-glass attempt could not be recorded")
        return written
    }

    /** Removes the seed and every attempt counter. Used when a phone is unpaired. */
    fun destroy() {
        prefs.edit().clear().apply()
    }

    private fun stepKey(scope: String) = "step_$scope"

    private companion object {
        const val TAG = "PD_BREAKGLASS"
        const val KEY_SEED = "seed_wrapped"
        const val KEY_UPLOADED = "seed_uploaded"
        const val KEY_LAST_ATTEMPT = "last_attempt_millis"
        const val KEY_FAILURES = "failures"
        const val KEY_LOCKED_UNTIL = "locked_until_elapsed"
        const val KEY_LOCKED_BOOT = "locked_boot_count"
        const val RETRY_AFTER_MILLIS = 60 * 60_000L
    }
}
