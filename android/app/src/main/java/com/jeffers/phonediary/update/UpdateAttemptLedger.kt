package com.jeffers.phonediary.update

import android.content.Context

/** Durable state for the two-commit same-version update crash-loop guard. */
data class UpdateAttemptState(
    val versionCode: Int = 0,
    val failedCommits: Int = 0,
    val halted: Boolean = false,
)

/** Pure transition rules so the safety limit is testable without Android. */
object UpdateAttemptLedger {
    const val MAX_FAILED_COMMITS = 2

    fun canAttempt(
        state: UpdateAttemptState,
        candidateVersionCode: Int,
    ): Boolean =
        candidateVersionCode > 0 &&
            (candidateVersionCode != state.versionCode || (!state.halted && state.failedCommits < MAX_FAILED_COMMITS))

    fun recordSubmitted(
        state: UpdateAttemptState,
        candidateVersionCode: Int,
    ): UpdateAttemptState =
        if (candidateVersionCode <= 0 || candidateVersionCode == state.versionCode) {
            state
        } else {
            UpdateAttemptState(versionCode = candidateVersionCode)
        }

    fun recordFailure(
        state: UpdateAttemptState,
        candidateVersionCode: Int,
    ): UpdateAttemptState {
        if (candidateVersionCode <= 0) return state
        val sameCandidate = candidateVersionCode == state.versionCode
        val failures = if (sameCandidate) state.failedCommits + 1 else 1
        return UpdateAttemptState(
            versionCode = candidateVersionCode,
            failedCommits = failures,
            halted = failures >= MAX_FAILED_COMMITS,
        )
    }

    fun recordSuccess(
        state: UpdateAttemptState,
        candidateVersionCode: Int,
    ): UpdateAttemptState =
        if (candidateVersionCode > 0 && candidateVersionCode == state.versionCode) {
            UpdateAttemptState()
        } else {
            state
        }
}

/** SharedPreferences adapter for UpdateAttemptLedger; never stores APK bytes or credentials. */
class UpdateAttemptStore(
    context: Context,
    scope: String = "",
) {
    private val preferences =
        context.applicationContext.getSharedPreferences(preferenceName(scope), Context.MODE_PRIVATE)

    @Synchronized
    fun state(): UpdateAttemptState =
        UpdateAttemptState(
            versionCode = preferences.getInt(KEY_VERSION_CODE, 0),
            failedCommits = preferences.getInt(KEY_FAILED_COMMITS, 0),
            halted = preferences.getBoolean(KEY_HALTED, false),
        )

    @Synchronized
    fun canAttempt(candidateVersionCode: Int): Boolean = UpdateAttemptLedger.canAttempt(state(), candidateVersionCode)

    @Synchronized
    fun recordSubmitted(candidateVersionCode: Int) {
        persist(UpdateAttemptLedger.recordSubmitted(state(), candidateVersionCode))
    }

    @Synchronized
    fun recordFailure(candidateVersionCode: Int) {
        persist(UpdateAttemptLedger.recordFailure(state(), candidateVersionCode))
    }

    @Synchronized
    fun recordSuccess(candidateVersionCode: Int) {
        persist(UpdateAttemptLedger.recordSuccess(state(), candidateVersionCode))
    }

    private fun persist(value: UpdateAttemptState) {
        preferences
            .edit()
            .putInt(KEY_VERSION_CODE, value.versionCode)
            .putInt(KEY_FAILED_COMMITS, value.failedCommits)
            .putBoolean(KEY_HALTED, value.halted)
            .apply()
    }

    internal companion object {
        const val PREFERENCES_NAME = "phone_diary_update_attempts"
        const val KEY_VERSION_CODE = "candidate_version_code"
        const val KEY_FAILED_COMMITS = "failed_commits"
        const val KEY_HALTED = "halted"

        fun preferenceName(scope: String): String =
            scope.trim().takeIf(String::isNotEmpty)?.let { "$PREFERENCES_NAME:$it" } ?: PREFERENCES_NAME

        /**
         * The one ledger a curated package's attempts live in.
         *
         * Named here rather than written out at each call site because the submit path and
         * the result receiver have to agree: a result recorded in a different store is a
         * failure the next attempt never learns about, which is the loop R12-AN-06 names.
         */
        fun curatedScope(packageName: String): String = "curated:$packageName"
    }
}
