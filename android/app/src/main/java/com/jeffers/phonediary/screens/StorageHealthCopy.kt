package com.jeffers.phonediary.screens

import com.jeffers.phonediary.db.StorageState

/** Plain-language recovery copy for a local encrypted-store failure. */
data class StorageHealthCopy(
    val title: String,
    val sentence: String,
    val detail: String,
    val actionLabel: String,
) {
    companion object {
        fun forState(state: StorageState): StorageHealthCopy? =
            when (state) {
                StorageState.READY -> null
                StorageState.CORRUPTED_OR_WIPED ->
                    StorageHealthCopy(
                        title = "Your diary needs attention",
                        sentence = "This phone can no longer read what it recorded.",
                        detail =
                            "Sync still works, and your family can still see the copy already on the server.",
                        actionLabel = "Pair this phone again",
                    )
            }
    }
}
