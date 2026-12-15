package com.jeffers.phonediary.data

import android.content.Context

/** User-visible outcome of the most recent repository/update operation. */
enum class UpdateStatusOutcome {
    NEVER_CHECKED,
    NO_UPDATE,
    AVAILABLE,
    AWAITING_PARENT,

    /**
     * A latched household has not pinned this build yet (KB-W12-02D).
     *
     * Its own outcome rather than another spelling of [AWAITING_PARENT], because the two ask
     * the parent for different things: `AWAITING_PARENT` is "approve this curated app", and
     * this is "pin the phone's own next build". The status screen, the receipt and the portal
     * all say which one a phone is waiting on.
     */
    AWAITING_PARENT_PIN,
    SUBMITTED,
    USER_ACTION_REQUIRED,
    INSTALLED,
    FAILED,
    HALTED,
}

data class UpdateStatusState(
    val checkedAtEpochMillis: Long = 0L,
    val outcome: UpdateStatusOutcome = UpdateStatusOutcome.NEVER_CHECKED,
    val versionCode: Int = 0,
    /** A bounded exception class/result label, never a provider response or raw message. */
    val detail: String = "",
)

/** Pure transitions for the transparency/status projection of the updater. */
object UpdateStatusLedger {
    private val safeDetailPattern = Regex("[A-Za-z][A-Za-z0-9_.-]{0,63}")

    fun recordCheck(
        state: UpdateStatusState,
        checkedAtEpochMillis: Long,
        availableVersionCode: Int?,
    ): UpdateStatusState =
        state.copy(
            checkedAtEpochMillis = checkedAtEpochMillis,
            outcome =
                if (availableVersionCode != null && availableVersionCode > 0) {
                    UpdateStatusOutcome.AVAILABLE
                } else {
                    UpdateStatusOutcome.NO_UPDATE
                },
            versionCode = availableVersionCode ?: 0,
            detail = "",
        )

    fun recordOutcome(
        state: UpdateStatusState,
        checkedAtEpochMillis: Long,
        outcome: UpdateStatusOutcome,
        candidateVersionCode: Int = state.versionCode,
        detail: String = "",
    ): UpdateStatusState =
        state.copy(
            checkedAtEpochMillis = checkedAtEpochMillis,
            outcome = outcome,
            versionCode = candidateVersionCode.takeIf { it > 0 } ?: state.versionCode,
            detail = safeDetail(detail),
        )

    /**
     * A bounded label for a status line, never a provider response or a raw message.
     *
     * An outcome that carries no detail keeps none. Recording `SUBMITTED` or "waiting for a
     * parent" builds the state with the default empty detail, and the status screen appends
     * whatever is here in parentheses — so turning "nothing to say" into the word `failure`
     * printed "(failure)" beside a perfectly healthy outcome.
     */
    fun safeDetail(value: String): String {
        val trimmed = value.trim()
        return when {
            trimmed.isEmpty() -> ""
            safeDetailPattern.matches(trimmed) -> trimmed
            else -> "failure"
        }
    }
}

/** SharedPreferences adapter; stores status metadata only, never APK bytes or credentials. */
class UpdateStatusStore(
    context: Context,
) {
    private val preferences =
        context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun state(): UpdateStatusState =
        UpdateStatusState(
            checkedAtEpochMillis = preferences.getLong(KEY_CHECKED_AT, 0L),
            outcome =
                preferences
                    .getString(KEY_OUTCOME, UpdateStatusOutcome.NEVER_CHECKED.name)
                    ?.let { runCatching { UpdateStatusOutcome.valueOf(it) }.getOrNull() }
                    ?: UpdateStatusOutcome.NEVER_CHECKED,
            versionCode = preferences.getInt(KEY_VERSION_CODE, 0),
            detail = preferences.getString(KEY_DETAIL, "").orEmpty(),
        )

    @Synchronized
    fun recordCheck(
        checkedAtEpochMillis: Long,
        availableVersionCode: Int?,
    ) {
        persist(UpdateStatusLedger.recordCheck(state(), checkedAtEpochMillis, availableVersionCode))
    }

    @Synchronized
    fun recordOutcome(
        checkedAtEpochMillis: Long,
        outcome: UpdateStatusOutcome,
        candidateVersionCode: Int = state().versionCode,
        detail: String = "",
    ) {
        persist(
            UpdateStatusLedger.recordOutcome(
                state(),
                checkedAtEpochMillis,
                outcome,
                candidateVersionCode,
                detail,
            ),
        )
    }

    private fun persist(value: UpdateStatusState) {
        preferences
            .edit()
            .putLong(KEY_CHECKED_AT, value.checkedAtEpochMillis)
            .putString(KEY_OUTCOME, value.outcome.name)
            .putInt(KEY_VERSION_CODE, value.versionCode)
            .putString(KEY_DETAIL, value.detail)
            .apply()
    }

    private companion object {
        const val PREFERENCES_NAME = "phone_diary_update_status"
        const val KEY_CHECKED_AT = "checked_at_epoch_millis"
        const val KEY_OUTCOME = "outcome"
        const val KEY_VERSION_CODE = "version_code"
        const val KEY_DETAIL = "detail"
    }
}
