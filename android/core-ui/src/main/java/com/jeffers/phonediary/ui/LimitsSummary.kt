package com.jeffers.phonediary.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo

/** One app with a daily budget, and how much of it is gone. */
data class LimitRow(
    val packageName: String,
    val label: String,
    val budgetSeconds: Int,
    val usedSeconds: Int,
    /** False when the app was uninstalled: the rule survives, the app does not. */
    val isInstalled: Boolean = true,
    /**
     * Minutes a parent granted for this app today, in seconds.
     *
     * Display only: [budgetSeconds] already holds whatever `Allowance` decided the grant
     * was worth, and a second copy of the arithmetic here would be a second answer. This
     * is the grant itself, so the row can say why the budget is larger than the rule the
     * child remembers.
     */
    val bonusSeconds: Int = 0,
) {
    val remainingSeconds: Int get() = (budgetSeconds - usedSeconds).coerceAtLeast(0)
    val isSpent: Boolean get() = remainingSeconds == 0

    /**
     * The share of the budget that has been used, from 0f to 1f.
     *
     * This is deliberately defensive because the row may be built from a malformed or
     * partially migrated policy. A non-positive or non-finite limit has no meaningful
     * fraction, and an over-budget counter must not hand Compose a value outside its
     * progress contract.
     */
    val usedFraction: Float
        get() = LimitsSummary.progressFraction(usedSeconds.toFloat(), budgetSeconds.toFloat())

    /**
     * The share of the budget still left, from 1f (nothing used) down to 0f (spent or over).
     *
     * This remains the ratio [LimitsSummary.sentence] spells out: 20 of 30 minutes left
     * is two thirds of the remaining-time fact, while [usedFraction] drives the consumed
     * progress indicator.
     */
    val remainingFraction: Float
        get() = LimitsSummary.progressFraction(remainingSeconds.toFloat(), budgetSeconds.toFloat())
}

/**
 * How much of a budget is left, in the four states the child's screen can name.
 *
 * The bar already says this as a length and the sentence says it as minutes; the badge is the
 * third channel, and the one that survives a glance at a phone held at arm's length, a
 * greyscale screenshot, and a screen reader. Four states rather than a colour ramp, because
 * a child cannot compare two shades of one tint to answer "how bad is this" — and because
 * `spent` and `removed` are different facts with different next steps: one is about time,
 * the other about an app that is no longer on the phone at all.
 *
 * Each state owns its own word and its own tone, so a badge cannot be drawn as sage and read
 * as a failure. The words live in `strings.xml` with the rest of this section's copy and
 * reach the screen through [labelRes]; the tone is the kit's own vocabulary
 * ([PdBadgeTone]), which carries a silhouette and a glyph as well as a colour, so the state
 * survives colour blindness and a black-and-white print.
 */
enum class LimitUrgency(
    val tone: PdBadgeTone,
    val labelRes: Int,
) {
    /** Most of the budget is still there. */
    OK(PdBadgeTone.Ok, R.string.limits_urgency_ok),

    /** A fifth or less is left: enough to notice, not enough to forget about. */
    LOW(PdBadgeTone.Warn, R.string.limits_urgency_low),

    /** Today's budget is gone. */
    SPENT(PdBadgeTone.Bad, R.string.limits_urgency_spent),

    /** The app was uninstalled: the rule survives, and is history rather than a limit. */
    REMOVED(PdBadgeTone.Neutral, R.string.limits_urgency_removed),
}

/**
 * Structured representation of a limit row's status sentence so pure JVM logic stays decoupled
 * from Android string resource lookup.
 */
sealed interface LimitSentence {
    data object Removed : LimitSentence

    data object Spent : LimitSentence

    data class Remaining(
        val remainingMinutes: Int,
        val budgetMinutes: Int,
    ) : LimitSentence
}

/**
 * The child's side of a rule.
 *
 * §22.12 left one question open: does the child see the rules applied to them? The
 * answer taken here is yes — for limits, not only for recording. A budget that appears
 * for the first time as a wall is a trap; this app's promise is that the child can see
 * what is done to them, and "you had 60 minutes and used them" is the same promise as
 * "this is what was recorded".
 *
 * The policy is the same one the guard enforces, read from the same store, so the screen
 * cannot claim a limit the phone is not applying. Kept pure because the arithmetic is
 * where a wrong number becomes a lie: rounding, an exhausted budget, and an unlimited
 * rule all have exactly one correct answer, and all three are testable without a device.
 */
object LimitsSummary {
    /**
     * `PolicyStore.rules()` stores a rule with no budget as `Int.MAX_VALUE`, so that a
     * malformed policy cannot lock a child out of everything. Such a rule is not a
     * limit and must not be shown as one (it would read as "35791394 min left").
     */
    const val UNLIMITED: Int = Int.MAX_VALUE

    /**
     * The share of a budget at or below which a row says it is running low.
     *
     * A fifth, not a minute count: 6 minutes of 30 and 18 of 90 are the same warning, and a
     * fixed number would let a 90-minute budget go unremarked until it was nearly gone. It is
     * a threshold rather than a ramp because the badge has four states and no intermediate
     * shades — and it is inclusive, so exactly a fifth left already says so instead of
     * waiting until it is under.
     */
    const val LOW_WATER: Float = 0.2f

    fun rows(
        rules: Map<String, Int>,
        usedSeconds: (String) -> Int,
        label: (String) -> String,
        installed: (String) -> Boolean = { true },
        // Seconds, like `rules()`: a grant adds minutes and can set a floor above the
        // policy's limit (see Allowance). Showing the raw limit told a child "30 of 30 min
        // left" while the guard was blocking her at 118 minutes.
        budgetSeconds: (String) -> Int = { pkg -> rules[pkg] ?: 0 },
        // Only so the row can say a grant happened: the budget above already contains
        // it, and the arithmetic stays in Allowance where the guard reads it.
        bonusSeconds: (String) -> Int = { 0 },
    ): List<LimitRow> =
        rules
            .filterValues { it > 0 && it != UNLIMITED }
            .map { (pkg, _) ->
                LimitRow(
                    packageName = pkg,
                    label = label(pkg),
                    budgetSeconds = budgetSeconds(pkg),
                    usedSeconds = usedSeconds(pkg),
                    isInstalled = installed(pkg),
                    bonusSeconds = bonusSeconds(pkg).coerceAtLeast(0),
                )
            }
            // Apps still on the phone first, tightest of those at the top: the app about to
            // close is the one worth knowing about. A rule for a removed app is history.
            .sortedWith(compareBy({ !it.isInstalled }, { it.remainingSeconds }, { it.label }))

    /**
     * Structured status for a limit row so callers can localize the sentence with Android string
     * resources while JVM unit tests assert the arithmetic directly.
     */
    fun describe(row: LimitRow): LimitSentence =
        when {
            !row.isInstalled -> LimitSentence.Removed
            row.isSpent -> LimitSentence.Spent
            else ->
                LimitSentence.Remaining(
                    remainingMinutes = minutes(row.remainingSeconds),
                    budgetMinutes = minutes(row.budgetSeconds),
                )
        }

    /**
     * "20 of 30 min left" — the subtraction already done, so it cannot be misread.
     *
     * A removed app gets no quota: "20 of 30 min left" beside an app that is not there
     * invites the question of what the remaining time applies to. The rule is real, so
     * it is still listed — and says so plainly.
     */
    fun sentence(row: LimitRow): String =
        when (val state = describe(row)) {
            LimitSentence.Removed -> "This limit no longer applies — the app was removed"
            LimitSentence.Spent -> "No time left today"
            is LimitSentence.Remaining -> "${state.remainingMinutes} of ${state.budgetMinutes} min left today"
        }

    /**
     * Which of the four states a row is in.
     *
     * The order of the branches is the decision. A removed app is out of the question before
     * anything else: its rule survives in the stored policy, but "used up" would be a claim
     * about an app that is not on the phone, and the sentence beside the badge already says
     * the limit no longer applies. Then a spent budget, which is the one state where there is
     * nothing left to ask about. Then the warning band, on the share that is left rather than
     * the seconds, so the same warning means the same thing on a 30-minute budget and a
     * 90-minute one.
     *
     * A row with no budget at all — a caller that could not work one out — is spent rather
     * than OK. Nothing is left by the numbers, and a calm badge over an empty bar would be
     * the one combination that reads as permission.
     */
    fun urgency(row: LimitRow): LimitUrgency =
        when {
            !row.isInstalled -> LimitUrgency.REMOVED
            row.isSpent -> LimitUrgency.SPENT
            row.remainingFraction <= LOW_WATER -> LimitUrgency.LOW
            else -> LimitUrgency.OK
        }

    /**
     * Clamp a raw usage/limit ratio to the progress indicator's contract.
     *
     * `Float.coerceIn` alone preserves NaN, so finiteness is checked first. Keeping this
     * pure makes the malformed-input cases testable without a Compose renderer.
     */
    fun progressFraction(
        used: Float,
        limit: Float,
    ): Float =
        if (!used.isFinite() || !limit.isFinite() || limit <= 0f) {
            0f
        } else {
            (used / limit).coerceIn(0f, 1f)
        }

    /**
     * The normalized value a screen reader announces for the row's progress bar.
     *
     * The range is intentionally 0..1: it is the same normalized fraction the Material 3
     * indicator draws, while the merged row's content description carries the concrete
     * used/limit numbers. This avoids a second, seconds-based range that could disagree with
     * the component's own progress semantics.
     */
    fun progress(row: LimitRow): ProgressBarRangeInfo = ProgressBarRangeInfo(row.usedFraction, 0f..1f)

    /**
     * Round up. With 30 seconds left, "1 min left" is true and "0 min left" is not —
     * and a child who reads "0 min left" while the app still opens learns not to
     * believe the screen.
     */
    fun minutes(seconds: Int): Int = (seconds + 59) / 60
}

/** Localized limit status sentence for Compose UI callers. */
@Composable
fun limitSentenceText(row: LimitRow): String =
    when (val state = LimitsSummary.describe(row)) {
        LimitSentence.Removed -> stringResource(R.string.limits_sentence_removed)
        LimitSentence.Spent -> stringResource(R.string.limits_sentence_spent)
        is LimitSentence.Remaining ->
            stringResource(
                R.string.limits_sentence_remaining,
                state.remainingMinutes,
                state.budgetMinutes,
            )
    }
