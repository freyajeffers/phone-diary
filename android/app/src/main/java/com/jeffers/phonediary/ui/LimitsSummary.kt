package com.jeffers.phonediary.ui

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
     * The bar's share, from 1f (nothing used) down to 0f (spent or over).
     *
     * Deliberately the same ratio [LimitsSummary.sentence] spells out: 20 of 30 minutes
     * left is two thirds of a bar. A bar that measured *use* would sit at one third
     * beside a sentence that says two, and a child reads both at once.
     */
    val remainingFraction: Float
        get() = if (budgetSeconds <= 0) 0f else remainingSeconds.toFloat() / budgetSeconds.toFloat()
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
     * "20 of 30 min left" — the subtraction already done, so it cannot be misread.
     *
     * A removed app gets no quota: "20 of 30 min left" beside an app that is not there
     * invites the question of what the remaining time applies to. The rule is real, so
     * it is still listed — and says so plainly.
     */
    fun sentence(row: LimitRow): String =
        when {
            !row.isInstalled -> "This limit no longer applies — the app was removed"
            row.isSpent -> "No time left today"
            else -> "${minutes(row.remainingSeconds)} of ${minutes(row.budgetSeconds)} min left today"
        }

    /**
     * The value a screen reader announces for the row's bar.
     *
     * The range is the whole of today's budget and the value is what is *left*, so the
     * announcement carries the sentence's ratio rather than its complement. `steps` stays
     * zero, which leaves the bar continuous and has TalkBack say a percentage; the minutes
     * a child needs arrive in [sentence], which is part of the same merged node.
     *
     * A row with no budget — a caller that could not work one out — gets a one-second
     * range rather than an empty one, so the value is still inside it.
     */
    fun progress(row: LimitRow): ProgressBarRangeInfo =
        ProgressBarRangeInfo(
            current = row.remainingSeconds.toFloat(),
            range = 0f..row.budgetSeconds.coerceAtLeast(1).toFloat(),
        )

    /**
     * Round up. With 30 seconds left, "1 min left" is true and "0 min left" is not —
     * and a child who reads "0 min left" while the app still opens learns not to
     * believe the screen.
     */
    fun minutes(seconds: Int): Int = (seconds + 59) / 60
}
