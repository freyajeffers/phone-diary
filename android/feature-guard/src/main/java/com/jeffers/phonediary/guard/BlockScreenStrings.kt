package com.jeffers.phonediary.guard

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.jeffers.phonediary.guard.R as GuardR

@Composable
internal fun localizedHeadlineFor(state: BlockScreenState): String =
    when (state.cause) {
        BlockCause.DAILY_LIMIT -> stringResource(GuardR.string.block_headline_daily_limit, state.appLabel)
        BlockCause.BEDTIME_DOWNTIME -> stringResource(GuardR.string.block_headline_bedtime_downtime, state.appLabel)
        BlockCause.PARENT_PAUSE -> stringResource(GuardR.string.block_headline_parent_pause, state.appLabel)
        BlockCause.ALWAYS_BLOCKED -> stringResource(GuardR.string.block_headline_always_blocked, state.appLabel)
    }

@Composable
internal fun localizedBodyCopyFor(
    state: BlockScreenState,
    windowEndText: String?,
): String =
    when (state.cause) {
        BlockCause.DAILY_LIMIT -> {
            val budget = pluralStringResource(GuardR.plurals.block_minutes, state.budgetMinutes, state.budgetMinutes)
            val used = pluralStringResource(GuardR.plurals.block_minutes, state.usedMinutes, state.usedMinutes)
            if (state.grantedSeconds > 0) {
                val grantedMin = wholeMinutes(state.grantedSeconds)
                val granted = pluralStringResource(GuardR.plurals.block_minutes, grantedMin, grantedMin)
                stringResource(GuardR.string.block_body_daily_limit_with_grant, budget, granted, used)
            } else {
                stringResource(GuardR.string.block_body_daily_limit, budget, used)
            }
        }
        BlockCause.BEDTIME_DOWNTIME ->
            if (windowEndText != null) {
                stringResource(GuardR.string.block_body_bedtime_until, state.appLabel, windowEndText)
            } else {
                stringResource(GuardR.string.block_body_bedtime_morning, state.appLabel)
            }
        BlockCause.PARENT_PAUSE ->
            if (windowEndText != null) {
                stringResource(GuardR.string.block_body_pause_until, windowEndText)
            } else {
                stringResource(GuardR.string.block_body_pause_now)
            }
        BlockCause.ALWAYS_BLOCKED -> stringResource(GuardR.string.block_body_always_blocked)
    }

@Composable
internal fun localizedFooterCopyFor(cause: BlockCause): String =
    when (cause) {
        BlockCause.DAILY_LIMIT -> stringResource(GuardR.string.block_footer_daily_limit)
        BlockCause.BEDTIME_DOWNTIME -> stringResource(GuardR.string.block_footer_bedtime_downtime)
        BlockCause.PARENT_PAUSE -> stringResource(GuardR.string.block_footer_parent_pause)
        BlockCause.ALWAYS_BLOCKED -> stringResource(GuardR.string.block_footer_always_blocked)
    }

@Composable
internal fun localizedPrimaryButtonLabel(status: AskStatus): String =
    when (status) {
        AskStatus.Idle -> stringResource(GuardR.string.block_ask_button_idle, BLOCK_REQUEST_MINUTES)
        is AskStatus.Sending -> stringResource(GuardR.string.block_ask_button_sending)
        is AskStatus.Sent -> stringResource(GuardR.string.block_ask_button_sent)
        is AskStatus.Approved -> stringResource(GuardR.string.block_ask_button_approved)
        is AskStatus.Denied -> stringResource(GuardR.string.block_ask_button_denied)
        is AskStatus.OfflineError -> stringResource(GuardR.string.block_ask_button_retry)
    }

@Composable
internal fun localizedStatusPrefix(status: AskStatus): String =
    when (status) {
        AskStatus.Idle -> ""
        is AskStatus.Sending -> stringResource(GuardR.string.block_status_sending)
        is AskStatus.Sent -> stringResource(GuardR.string.block_status_sent)
        is AskStatus.Approved -> stringResource(GuardR.string.block_status_approved)
        is AskStatus.Denied -> stringResource(GuardR.string.block_status_denied)
        is AskStatus.OfflineError ->
            if (status.isOffline) {
                stringResource(GuardR.string.block_status_offline)
            } else {
                stringResource(GuardR.string.block_status_not_sent)
            }
    }
