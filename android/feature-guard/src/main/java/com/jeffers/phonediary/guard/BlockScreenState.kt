package com.jeffers.phonediary.guard

import java.time.ZoneId
import java.util.Locale

/**
 * What the guard told the screen about one block.
 *
 * The numbers arrive as the guard counted them (seconds) because that is what the policy
 * and the ledger speak; turning them into the sentences a child reads is [BlockScreenState]'s
 * job. [cause] and [windowEndMillis] are the guard's own classification rather than
 * something the screen infers: the screen cannot tell a pause from a spent budget from a
 * zero-limit rule once only the numbers arrive.
 */
data class BlockRequest(
    val packageName: String = "",
    val budgetSeconds: Int = 0,
    val usedSeconds: Int = 0,
    val grantedSeconds: Int = 0,
    val cause: BlockCause = BlockCause.DAILY_LIMIT,
    val windowEndMillis: Long = 0L,
)

/**
 * Everything the block screen shows, as one immutable value.
 *
 * The words are built here rather than inside the composable for the same reason the
 * parent-update notices are: this screen is the one the child quotes back to the parent
 * ("it said the limit was 1 minutes"), so the sentence has to be readable and testable
 * without an Android runtime. Bundling it also keeps the composable at four parameters —
 * the v7 plan's ceiling — because a screen that takes nine arguments is a screen whose call
 * site can silently pass the wrong one.
 *
 * [forBlock] is the whole reset: a second block arrives on this reused activity through
 * `onNewIntent`, and one call replaces the guard's facts, the cause, the app's name, the
 * chosen chip and the ask's progress together. The previous split kept the counters and the
 * answer in separate fields, and the field-by-field reset forgot one.
 */
data class BlockScreenState(
    val packageName: String = "",
    val appLabel: String = "",
    val cause: BlockCause = BlockCause.DAILY_LIMIT,
    val budgetSeconds: Int = 0,
    val usedSeconds: Int = 0,
    val grantedSeconds: Int = 0,
    val windowEndMillis: Long = 0L,
    val enrolled: Boolean = false,
    val request: BlockRequestUiState = BlockRequestUiState(),
) {
    val budgetMinutes: Int get() = budgetSeconds / 60

    val usedMinutes: Int get() = wholeMinutes(usedSeconds)

    /**
     * Whether this phone may ask at all: paired, looking at a real app, and blocked by the
     * one cause a request can change. A blank package is not a block — asking would name no
     * app to the family, and the server would refuse it as a validation failure the child
     * could not act on.
     */
    val canAsk: Boolean get() = enrolled && packageName.isNotBlank() && cause.allowsTimeRequest

    /** How much of the daily limit is gone, clamped for the bar. */
    val progressFraction: Float
        get() =
            if (budgetSeconds <= 0) {
                1f
            } else {
                (usedSeconds.toFloat() / budgetSeconds.toFloat()).coerceIn(0f, 1f)
            }

    /** The end of the window that is holding the app, for the causes that have one. */
    fun windowEndText(
        zone: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
    ): String? =
        when (cause) {
            BlockCause.PARENT_PAUSE, BlockCause.BEDTIME_DOWNTIME, BlockCause.FOCUS_ROUTINE ->
                if (windowEndMillis > 0L) PauseDeadline.endTimeText(windowEndMillis, zone, locale) else null
            BlockCause.DAILY_LIMIT,
            BlockCause.DAILY_CAP,
            BlockCause.CATEGORY_LIMIT,
            BlockCause.ALWAYS_BLOCKED,
            -> null
        }

    /**
     * The same screen, reset for a new block.
     *
     * Only the guard's facts for the block that is arriving survive: the chip, the sentence
     * under the button and the status belong to the block that is gone, and a child should
     * never see the previous app's answer on this app's screen.
     */
    fun forBlock(
        request: BlockRequest,
        appLabel: String,
        enrolled: Boolean,
    ): BlockScreenState =
        BlockScreenState(
            packageName = request.packageName,
            appLabel = appLabel,
            cause = request.cause,
            budgetSeconds = request.budgetSeconds,
            usedSeconds = request.usedSeconds,
            grantedSeconds = request.grantedSeconds,
            windowEndMillis = request.windowEndMillis,
            enrolled = enrolled,
        )

    fun withReason(reason: Int?): BlockScreenState = copy(request = request.withReason(reason))

    fun withStatus(status: AskStatus): BlockScreenState = copy(request = request.withStatus(status))
}

/** The screen's headline: cause-specific, and honest about which block this is. */
fun headlineFor(state: BlockScreenState): String =
    when (state.cause) {
        BlockCause.DAILY_LIMIT -> "Time's up for ${state.appLabel}"
        BlockCause.DAILY_CAP -> "Daily screen-time limit reached"
        BlockCause.CATEGORY_LIMIT -> "Category limit reached for ${state.appLabel}"
        BlockCause.BEDTIME_DOWNTIME -> "${state.appLabel} is paused for bedtime"
        BlockCause.FOCUS_ROUTINE -> "${state.appLabel} is paused for focus"
        BlockCause.PARENT_PAUSE -> "${state.appLabel} is paused for now"
        BlockCause.ALWAYS_BLOCKED -> "${state.appLabel} isn't available"
    }

/** What happened, in the plain language the child can repeat to a parent. */
fun bodyCopyFor(
    state: BlockScreenState,
    windowEndText: String?,
): String =
    when (state.cause) {
        BlockCause.DAILY_LIMIT ->
            if (state.grantedSeconds > 0) {
                "The limit for today was ${minutesText(state.budgetMinutes)}, " +
                    "including ${minutesText(wholeMinutes(state.grantedSeconds))} a parent " +
                    "added, and you have used ${minutesText(state.usedMinutes)}."
            } else {
                "The limit for today was ${minutesText(state.budgetMinutes)}, " +
                    "and you have used ${minutesText(state.usedMinutes)}."
            }
        BlockCause.DAILY_CAP ->
            "Today's overall screen-time cap was ${minutesText(state.budgetMinutes)}, " +
                "and you have used ${minutesText(state.usedMinutes)} across your apps."
        BlockCause.CATEGORY_LIMIT ->
            "The shared category limit for today was ${minutesText(state.budgetMinutes)}, " +
                "and you have used ${minutesText(state.usedMinutes)}."
        BlockCause.BEDTIME_DOWNTIME ->
            if (windowEndText != null) {
                "Quiet hours are active right now, so ${state.appLabel} will open again at $windowEndText."
            } else {
                "Quiet hours are active right now, so ${state.appLabel} isn't available until morning."
            }
        BlockCause.FOCUS_ROUTINE ->
            if (windowEndText != null) {
                "A focus routine is active right now, so ${state.appLabel} will open again at $windowEndText."
            } else {
                "A focus routine is active right now, so ${state.appLabel} isn't available until it ends."
            }
        BlockCause.PARENT_PAUSE ->
            if (windowEndText != null) {
                "A parent has paused this app until $windowEndText."
            } else {
                "A parent has paused this app for now."
            }
        BlockCause.ALWAYS_BLOCKED ->
            "This app is set to always blocked in your family plan, so it can't be opened on this phone."
    }

/** The promise that holds under every cause, including the ones a parent set by hand. */
fun footerCopyFor(cause: BlockCause): String =
    when (cause) {
        BlockCause.DAILY_LIMIT -> "A parent can change this in the family portal. Emergency calls always work."
        BlockCause.DAILY_CAP ->
            "A parent can change the daily cap in the family portal. Emergency calls always work."
        BlockCause.CATEGORY_LIMIT ->
            "A parent can change category limits in the family portal. Emergency calls always work."
        BlockCause.BEDTIME_DOWNTIME ->
            "A parent can adjust bedtime in the family portal. Emergency calls always work."
        BlockCause.FOCUS_ROUTINE ->
            "A parent can adjust focus routines in the family portal. Emergency calls always work."
        BlockCause.PARENT_PAUSE ->
            "It comes back on its own when the pause ends. Emergency calls always work."
        BlockCause.ALWAYS_BLOCKED ->
            "A parent can change app rules in the family portal. Emergency calls always work."
    }

/**
 * "1 minute" reads as English; "$n minutes" for one reads as a bug — and this screen is
 * the one the child quotes back to the parent ("it said the limit was 1 minutes").
 */
fun minutesText(minutes: Int): String = if (minutes == 1) "1 minute" else "$minutes minutes"

/**
 * Whole minutes from the seconds the guard reports. A partial minute is shown as one
 * rather than zero: "you have used 0 minutes" while the app is blocked is a
 * contradiction the child can see.
 */
fun wholeMinutes(seconds: Int): Int = if (seconds <= 0) 0 else maxOf(1, seconds / 60)
