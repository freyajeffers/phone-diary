package com.jeffers.phonediary.data

import com.jeffers.phonediary.security.PinnedParentKey

/**
 * The parent keys this phone will accept a co-signature from (W12-02C).
 *
 * A seam rather than a field, for the same reason [PinnedSigningKeys] is one: the store that
 * owns the facts is opened lazily and this object has to answer before any screen or sync has
 * had a chance to open it. [SplitCustodyStore.install] fills it in from `Application.onCreate`.
 *
 * A reader that throws answers "no keys". That reads as "no co-signature can verify", which is
 * the fail-closed direction: a phone whose store is unreadable must not accept a policy just
 * because it cannot check the second signature.
 */
object PinnedParentKeys {
    @Volatile
    private var reader: () -> List<PinnedParentKey> = { emptyList() }

    fun install(read: () -> List<PinnedParentKey>) {
        reader = read
    }

    /** Back to no keys; used by tests and by a reset that has wiped the store. */
    fun reset() {
        reader = { emptyList() }
    }

    fun all(): List<PinnedParentKey> = runCatching { reader() }.getOrDefault(emptyList())

    /** The pinned key with this id, or null — never a key the caller brought with it. */
    fun lookup(parentKeyId: String): PinnedParentKey? = all().firstOrNull { key -> key.parentKeyId == parentKeyId }
}
