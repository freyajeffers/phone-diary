package com.jeffers.phonediary.screens

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.jeffers.phonediary.db.StorageState
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.PdStatusBanner
import com.jeffers.phonediary.ui.PrimaryAction
import com.jeffers.phonediary.ui.minimumTouchTarget

/** Explains the loss of local readability without exposing a storage or Keystore error. */
@Composable
fun StorageHealthCard(
    state: StorageState,
    onRepair: (() -> Unit)?,
) {
    val copy = StorageHealthCopy.forState(state) ?: return
    PdStatusBanner(
        tone = PdBadgeTone.Bad,
        title = copy.title,
        sentence = "${copy.sentence} ${copy.detail}",
        action =
            onRepair?.let { repair ->
                {
                    PrimaryAction(
                        label = copy.actionLabel,
                        modifier = Modifier.minimumTouchTarget(),
                        onClick = { repair() },
                    )
                }
            },
    )
}
