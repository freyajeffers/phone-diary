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
                            "This phone locked its encrypted local diary because the hardware key " +
                                "that unlocks it is missing or was reset.",
                        detail =
                            "Phone Diary fails closed instead of starting an empty diary over " +
                                "encrypted records. Synced records already on your family's server " +
                                "remain safe. Pair this phone again to resume.",
                        actionLabel = "Pair this phone again",
                    )
            }
    }
}
