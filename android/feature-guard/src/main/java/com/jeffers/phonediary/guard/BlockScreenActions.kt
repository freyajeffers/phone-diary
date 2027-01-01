package com.jeffers.phonediary.guard

/**
 * The callbacks [BlockScreen] can invoke, bundled into one holder so the composable stays
 * within the four-parameter ceiling as controls are added.
 */
data class BlockScreenActions(
    val onSelectReason: (Int?) -> Unit = {},
    val onSelectMinutes: (Int) -> Unit = {},
    val onAsk: () -> Unit = {},
    val onCheckApproval: () -> Unit = {},
    val onClose: () -> Unit = {},
)
