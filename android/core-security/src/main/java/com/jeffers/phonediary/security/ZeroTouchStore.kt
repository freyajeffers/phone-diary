package com.jeffers.phonediary.security

import android.content.Context
import android.util.Log

/**
 * The provisioning token a zero-touch QR handed this phone before it had an account.
 *
 * The token is the only secret in a parent's QR code: whoever photographs that square can
 * pair one phone into the family, once. It therefore lives here under the same rule as the
 * break-glass seed — [DeviceKeyVault] wraps it with a non-exportable Keystore key, so a
 * copy of the preferences file is ciphertext, and `stage` says no rather than writing a
 * token in the clear when the Keystore cannot hold a key.
 *
 * `stage` rather than `save`: this is a hand-off, not a setting. A successful pairing
 * clears it, and a token that is never spent expires on the server after fifteen minutes;
 * [pending] returning something older than that is how the worker discovers it is late
 * without having to trust its own clock.
 */
class ZeroTouchStore(
    context: Context,
) {
    private val prefs = context.getSharedPreferences("zero_touch", Context.MODE_PRIVATE)

    /** True when a QR has already handed this phone a token to spend. */
    fun hasPending(): Boolean = prefs.getString(KEY_PAYLOAD, null) != null

    /**
     * The staged bundle, unwrapped, or null when there is none (or the Keystore key is
     * gone — a restore to a different device, a key that was invalidated).
     */
    fun pending(): String? {
        val wrapped = prefs.getString(KEY_PAYLOAD, null) ?: return null
        return runCatching {
            val opened = DeviceKeyVault.openTagged(wrapped, VaultDomains.ZEROTOUCH_TOKEN)
            if (opened.legacy) {
                // Written before slots existed: rewrapped under this store's own label, so the
                // staging token cannot be transplanted into another slot afterwards (R12-A2-04).
                prefs
                    .edit()
                    .putString(KEY_PAYLOAD, DeviceKeyVault.seal(opened.plaintext, VaultDomains.ZEROTOUCH_TOKEN))
                    .apply()
            }
            opened.plaintext
        }.onFailure { error -> Log.w(TAG, "staged provisioning token cannot be unwrapped", error) }
            .getOrNull()
            ?.toString(Charsets.UTF_8)
    }

    /**
     * Stores the bundle for the worker. False means this phone cannot hold it — the
     * caller must say so instead of finishing setup as if pairing were queued.
     *
     * `commit`, not `apply`: this is the step that decides whether a factory-reset handset
     * has a token at all, and it runs on the setup wizard's main thread in a process the
     * platform may replace the instant the wizard finishes. A queued write that dies with
     * the process leaves a phone that reported "staged" and pairs into nothing, which the
     * child sees as a wizard that completed and an app that never asks for anything.
     */
    fun stage(payload: String): Boolean {
        if (!DeviceKeyVault.isAvailable()) return false
        val wrapped =
            runCatching {
                DeviceKeyVault.seal(payload.toByteArray(Charsets.UTF_8), VaultDomains.ZEROTOUCH_TOKEN)
            }.getOrNull() ?: return false
        return prefs
            .edit()
            .putString(KEY_PAYLOAD, wrapped)
            .putLong(KEY_STAGED_AT, System.currentTimeMillis())
            .commit()
    }

    /** When the token arrived, in wall-clock millis. Zero when there is none. */
    fun stagedAtMillis(): Long = prefs.getLong(KEY_STAGED_AT, 0L)

    /** How many times the worker has tried to spend it. Diagnostics, not a gate. */
    fun attempts(): Int = prefs.getInt(KEY_ATTEMPTS, 0)

    fun recordAttempt() {
        prefs.edit().putInt(KEY_ATTEMPTS, attempts() + 1).commit()
    }

    /** The token is spent, dead, or was never there: nothing left to hand on. */
    fun clear() {
        // Also synchronous: a cleared token that comes back after a restart is a second
        // redemption of a one-use secret.
        prefs.edit().clear().commit()
    }

    private companion object {
        const val TAG = "PD_ZEROTOUCH"
        const val KEY_PAYLOAD = "bundle_wrapped"
        const val KEY_STAGED_AT = "staged_at_millis"
        const val KEY_ATTEMPTS = "attempts"
    }
}
