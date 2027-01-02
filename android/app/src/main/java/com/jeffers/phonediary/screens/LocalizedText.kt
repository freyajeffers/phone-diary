package com.jeffers.phonediary.screens

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource

/** A string resource with optional format arguments, resolved inside Compose via [stringResource]. */
internal data class LocalizedText(
    @StringRes val resId: Int,
    val args: List<Any> = emptyList(),
) {
    @Composable
    fun resolve(): String =
        if (args.isEmpty()) {
            stringResource(resId)
        } else {
            stringResource(resId, *args.toTypedArray())
        }
}
