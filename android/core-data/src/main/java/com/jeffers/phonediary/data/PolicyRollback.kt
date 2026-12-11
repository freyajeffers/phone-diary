package com.jeffers.phonediary.data

/** Pure consecutive-failure window used by the policy rollback guard. */
object PolicyFailureWindow {
    const val MAX_FAILURES = 3
    const val WINDOW_MILLIS = 10 * 60 * 1000L

    data class State(
        val failures: List<Long> = emptyList(),
    )

    fun record(
        state: State,
        atMillis: Long,
    ): Pair<State, Boolean> {
        val recent = state.failures.filter { atMillis >= it && atMillis - it <= WINDOW_MILLIS }
        val next = recent + atMillis
        return State(next.takeLast(MAX_FAILURES)) to (next.size >= MAX_FAILURES)
    }

    fun success(): State = State()
}

/** Shared preference persistence for the pure [PolicyFailureWindow]. */
class PolicyFailureTracker(
    private val context: android.content.Context,
) {
    private val prefs = context.getSharedPreferences("policy_rollback", 0)

    fun recordFailure(atMillis: Long = System.currentTimeMillis()): Boolean {
        val state =
            PolicyFailureWindow.State(
                prefs
                    .getStringSet("failures", emptySet())
                    .orEmpty()
                    .mapNotNull { it.toLongOrNull() }
                    .sorted(),
            )
        val (next, rollback) = PolicyFailureWindow.record(state, atMillis)
        prefs.edit().putStringSet("failures", next.failures.map(Long::toString).toSet()).apply()
        return rollback
    }

    fun recordSuccess() {
        prefs.edit().remove("failures").apply()
    }
}
