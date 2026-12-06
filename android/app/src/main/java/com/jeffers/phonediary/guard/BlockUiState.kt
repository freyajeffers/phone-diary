package com.jeffers.phonediary.guard

import java.time.ZoneId
import java.util.Locale

/**
 * What the guard told the screen about one block.
 *
 * The numbers arrive as the guard counted them (seconds) because that is what the policy
 * and the ledger speak; turning them into the sentences a child reads is [blockUiState]'s
 * job, and it is a separate value for that reason.
 */
data class BlockRequest(
    val packageName: String = "",
    val budgetSeconds: Int = 0,
    val usedSeconds: Int = 0,
    val grantedSeconds: Int = 0,
    val paused: Boolean = false,
    val pausedUntilMillis: Long = 0L,
)

/**
 * Everything the block screen shows, as one immutable value.
 *
 * The words are built here rather than inside the composable for the same reason the
 * parent-update notices are: this screen is the one the child quotes back to the parent
 * ("it said the limit was 1 minutes"), so the sentence has to be readable and testable
 * without an Android runtime. Bundling it also keeps the composable at three parameters,
 * which is what the v7 plan asks for — a screen that takes nine arguments is a screen
 * whose call site can silently pass the wrong one.
 */
data class BlockUiState(
    val title: String,
    val summary: String,
    val footnote: String,
    val canAsk: Boolean,
    val askState: String?,
)

/**
 * Builds the screen's value from what the guard knows.
 *
 * @param pausedUntilMillis the parent's pause deadline, in epoch milliseconds; it is only
 *   read when [BlockRequest.paused] is true, and 0 means "no deadline was carried".
 */
fun blockUiState(
    request: BlockRequest,
    appLabel: String,
    canAsk: Boolean,
    askState: String?,
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): BlockUiState {
    val budgetMinutes = request.budgetSeconds / 60
    val usedMinutes = wholeMinutes(request.usedSeconds)
    val pauseEndsAt =
        if (request.paused && request.pausedUntilMillis > 0L) {
            PauseDeadline.endTimeText(request.pausedUntilMillis, zone, locale)
        } else {
            null
        }
    return BlockUiState(
        title = "Time's up for $appLabel",
        summary =
            summaryText(
                budgetMinutes = budgetMinutes,
                usedMinutes = usedMinutes,
                grantedSeconds = request.grantedSeconds,
                paused = request.paused,
                pauseEndsAt = pauseEndsAt,
            ),
        footnote = footnoteText(paused = request.paused, pauseEndsAt = pauseEndsAt),
        canAsk = canAsk,
        askState = askState,
    )
}

private fun summaryText(
    budgetMinutes: Int,
    usedMinutes: Int,
    grantedSeconds: Int,
    paused: Boolean,
    pauseEndsAt: String?,
): String =
    when {
        // A pause has an end, and the child can see the clock. "For now" was the truth
        // when a pause could outlive its own deadline; it cannot, so say when.
        pauseEndsAt != null -> "A parent has paused this app until $pauseEndsAt."
        paused -> "A parent has paused this app for now."
        budgetMinutes > 0 && grantedSeconds > 0 ->
            // A grant raises the effective budget, so a parent who set one minute can see
            // "59 minutes" here. Say where the rest came from instead of letting the
            // number contradict the portal.
            "The limit for today was ${minutesText(budgetMinutes)}, " +
                "including ${minutesText(wholeMinutes(grantedSeconds))} a parent " +
                "added, and you have used ${minutesText(usedMinutes)}."
        budgetMinutes > 0 ->
            "The limit for today was ${minutesText(budgetMinutes)}, " +
                "and you have used ${minutesText(usedMinutes)}."
        else -> "This app is not available today."
    }

private fun footnoteText(
    paused: Boolean,
    pauseEndsAt: String?,
): String =
    when {
        pauseEndsAt != null -> "It comes back on its own at $pauseEndsAt. Emergency calls always work."
        paused -> "It will come back when they unpause it. Emergency calls always work."
        else -> "A parent can change this in the family portal. Emergency calls always work."
    }

/**
 * "1 minute" reads as English; "$n minutes" for one reads as a bug — and this screen is
 * the one the child quotes back to the parent ("it said the limit was 1 minutes").
 */
internal fun minutesText(minutes: Int): String = if (minutes == 1) "1 minute" else "$minutes minutes"

/**
 * Whole minutes from the seconds the guard reports. A partial minute is shown as one
 * rather than zero: "you have used 0 minutes" while the app is blocked is a
 * contradiction the child can see.
 */
internal fun wholeMinutes(seconds: Int): Int = if (seconds <= 0) 0 else maxOf(1, seconds / 60)
