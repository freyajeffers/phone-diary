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
                        sentence =
                            "This phone's encrypted diary stays locked because its hardware " +
                                "Keystore key is missing or unreadable.",
                        detail =
                            "The app will not overwrite a locked diary. Sync still works, your " +
                                "family can still see the copy already on the server, and pairing " +
                                "this phone again will restore local storage.",
                        actionLabel = "Pair this phone again",
                    )
            }
    }
}
