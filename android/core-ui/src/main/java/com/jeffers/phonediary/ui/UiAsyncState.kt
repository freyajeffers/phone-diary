package com.jeffers.phonediary.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

/**
 * Shared state machine for asynchronous cards and sections.
 *
 * Separating [Loading], [Empty], [Error], and [Content] prevents screens from flashing an empty
 * message while a fetch is still in flight or leaving a failed load without a recovery path.
 */
sealed interface UiAsyncState<out T> {
    data object Loading : UiAsyncState<Nothing>

    data class Content<T>(
        val data: T,
    ) : UiAsyncState<T>

    data object Empty : UiAsyncState<Nothing>

    data class Error(
        val message: String,
        val tone: PdBadgeTone = PdBadgeTone.Bad,
    ) : UiAsyncState<Nothing>

    val isLoading: Boolean
        get() = this is Loading

    fun dataOrNull(): T? = (this as? Content)?.data
}

/**
 * Renders [state] using the design system's shared loading, empty, error, and content patterns.
 *
 * - [UiAsyncState.Loading] draws a static [CalmSkeleton] that honours reduced-motion preferences.
 * - [UiAsyncState.Error] draws a tone-matched [PdCalloutBox] with live-region announcement and an
 *   optional 48dp Retry control when [onRetry] is provided.
 * - [UiAsyncState.Empty] renders [emptyContent] only after a successful empty load.
 * - [UiAsyncState.Content] renders [content] with the loaded value.
 */
@Composable
fun <T> AsyncStateContainer(
    state: UiAsyncState<T>,
    modifier: Modifier = Modifier,
    loadingLabel: String? = null,
    skeletonLines: Int = 3,
    retryLabel: String = stringResource(R.string.async_action_retry),
    onRetry: (() -> Unit)? = null,
    emptyContent: @Composable () -> Unit = {},
    errorContent: (@Composable (UiAsyncState.Error) -> Unit)? = null,
    content: @Composable (T) -> Unit,
) {
    when (state) {
        is UiAsyncState.Loading ->
            CalmSkeleton(
                modifier = modifier.fillMaxWidth(),
                lines = skeletonLines,
                label = loadingLabel,
            )
        is UiAsyncState.Empty -> emptyContent()
        is UiAsyncState.Error ->
            if (errorContent != null) {
                errorContent(state)
            } else {
                Column(
                    modifier = modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm),
                ) {
                    PdCalloutBox(
                        sentence = state.message,
                        tone = state.tone,
                        announce = true,
                    )
                    if (onRetry != null) {
                        PdSecondaryButton(
                            label = retryLabel,
                            onClick = onRetry,
                        )
                    }
                }
            }
        is UiAsyncState.Content -> content(state.data)
    }
}
