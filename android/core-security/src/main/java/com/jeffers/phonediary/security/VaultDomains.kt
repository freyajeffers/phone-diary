package com.jeffers.phonediary.security

/**
 * One slot per secret, so a ciphertext only opens where it was written (R12-A2-04).
 *
 * The phone wraps every secret it keeps with a single hardware-backed Keystore key, because that
 * is the only key the platform will hold for it. A single key means a single ciphertext format,
 * and without a slot name a copy of one value decrypts in any other slot: the encrypted session
 * token pasted into the field that holds the device's signing key, the break-glass seed pasted
 * into the push endpoint. Each value is therefore bound to a label that is both the AEAD's
 * associated data and written into the value itself ([DeviceKeyVault.seal]), so a transplant is
 * visible before any key work happens.
 *
 * **What is here, and what is not.** The plan for this sweep names four stores: `device_state`,
 * `policy_cache`, `breakglass_seed` and `sync_cursor`. Two of those are not Keystore-wrapped
 * blobs in this build and cannot be: the policy cache is a row in the encrypted SQLCipher
 * database (`policy`, opened with the database key, not the wrapping key), and the sync cursor is
 * SQLite WAL state inside the same file. Listing them here would be a slot nobody writes. The two
 * that *are* wrapped and that the plan does not name — the push endpoint and the pending
 * cleanup — were found by walking every `DeviceKeyVault` call site, and leaving them unbound
 * would have left the transplant hole open in exactly the two places an attacker would try next.
 */
object VaultDomains {
    /** The device's Ed25519 private key, inside `device.json`. */
    const val DEVICE_PRIVATE_KEY: String = "device_state/private_key"

    /** The session's access token, inside `device.json`. */
    const val ACCESS_TOKEN: String = "device_state/access_token"

    /** The session's refresh token, inside `device.json`. */
    const val REFRESH_TOKEN: String = "device_state/refresh_token"

    /** The 32-byte key the encrypted diary database is opened with. */
    const val DATABASE_KEY: String = "database_key"

    /** The family's break-glass seed. */
    const val BREAKGLASS_SEED: String = "breakglass_seed"

    /** The provisioning token a zero-touch QR handed this phone. */
    const val ZEROTOUCH_TOKEN: String = "zerotouch_token"

    /** This phone's durable boot identity: the count, its readings and the high-water mark. */
    const val BOOT_IDENTITY: String = "boot_identity"

    /**
     * The trusted clock's anchor and floor.
     *
     * Sealed for integrity rather than secrecy: it decides whether wall time may be believed, so an
     * editable copy would be the power to erase the evidence of a clock change.
     */
    const val CLOCK_ANCHOR: String = "clock_anchor"

    /** The UnifiedPush endpoint URL. */
    const val PUSH_ENDPOINT: String = "push_endpoint"

    /** The identity-clear bookkeeping a push cleanup needs to finish after a reset. */
    const val PUSH_CLEANUP: String = "push_cleanup"

    /** Cached low-resolution WebP screenshots awaiting upload. */
    const val SCREEN_SCREENSHOT: String = "screen_screenshot"

    /**
     * Every slot, so a test can prove they are distinct.
     *
     * A duplicate here is the whole finding coming back: two stores would share a label, so a
     * value written by one would open in the other.
     */
    val ALL: List<String> =
        listOf(
            DEVICE_PRIVATE_KEY,
            ACCESS_TOKEN,
            REFRESH_TOKEN,
            DATABASE_KEY,
            BREAKGLASS_SEED,
            ZEROTOUCH_TOKEN,
            PUSH_ENDPOINT,
            PUSH_CLEANUP,
            BOOT_IDENTITY,
            CLOCK_ANCHOR,
            SCREEN_SCREENSHOT,
        )
}
