package com.jeffers.phonediary.db

/**
 * What the app can say about its encrypted store.
 *
 * [CORRUPTED_OR_WIPED] is the Keystore-wipe case: the wrapped key is gone or cannot be
 * unwrapped. The phone must not silently start a new, empty database in that state — the
 * old ciphertext would still be on disk, and a parent would see a phone that had simply
 * stopped recording with no error anywhere.
 */
enum class StorageState {
    READY,
    CORRUPTED_OR_WIPED,
}

/** The encrypted store cannot be opened for a reason that will not fix itself. */
class StorageUnavailableException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)
