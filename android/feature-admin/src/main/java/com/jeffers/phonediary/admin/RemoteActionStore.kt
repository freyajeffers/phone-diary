package com.jeffers.phonediary.admin

import android.content.Context
import android.content.SharedPreferences

/**
 * Where the remote-action ledgers live (R9-CR-03, R10-ADV8-04).
 *
 * `DeviceOwnerRemoteActions` owns what the actions *mean*; this owns what they *remember*, and the
 * two are separated because the ledger shapes ([RemoteLockState], [RemoteWipeState]) are pure data
 * that the tests drive directly, while the persistence is the part that has to be synchronous.
 *
 * `commit()`, not `apply()`, on every write: a consumed command id that a crash forgets is a
 * replay window, and a wipe block that a crash forgets is the 72 hours the stop exists for.
 */
internal object RemoteActionStore {
    private const val PREFS = "pd_remote_actions"
    private const val KEY_LAST_LOCK_MS = "last_lock_ms"
    private const val KEY_LOCK_WINDOW_START_MS = "lock_window_start_ms"
    private const val KEY_LOCK_DAY_COUNT = "lock_day_count"
    private const val KEY_LOCK_CONSUMED = "lock_consumed"
    private const val KEY_PENDING_WIPE_AT_MS = "pending_wipe_at_ms"
    private const val KEY_PENDING_WIPE_CMD_ID = "pending_wipe_cmd_id"
    private const val KEY_WIPE_BLOCKED_UNTIL_MS = "wipe_blocked_until_ms"
    private const val KEY_WIPE_CONSUMED = "wipe_consumed"
    private const val KEY_WIPE_CANCELLED_CMD = "wipe_cancelled_command_id"
    private const val KEY_WIPE_CANCELLED_AT_MS = "wipe_cancelled_at_ms"
    private const val KEY_WIPE_EXECUTED_CMD = "wipe_executed_command_id"
    private const val KEY_WIPE_EXECUTED_AT_MS = "wipe_executed_at_ms"
    private const val KEY_WIPE_SCHEDULED_AT_MS = "wipe_scheduled_at_ms"
    private const val KEY_STOP_COMMAND_ID = "stop_command_id"
    private const val KEY_STOP_ACTIVATED_AT_MS = "stop_activated_at_ms"
    private const val KEY_STOP_EXPIRES_AT_MS = "stop_expires_at_ms"
    private const val KEY_STOP_CONSUMED = "stop_consumed"

    fun lockState(context: Context): RemoteLockState {
        val prefs = prefs(context)
        return RemoteLockState(
            lastLockMs = prefs.getLong(KEY_LAST_LOCK_MS, 0L),
            windowStartMs = prefs.getLong(KEY_LOCK_WINDOW_START_MS, 0L),
            dayCount = prefs.getInt(KEY_LOCK_DAY_COUNT, 0),
            consumed = prefs.getStringSet(KEY_LOCK_CONSUMED, emptySet()).orEmpty(),
        )
    }

    fun wipeState(context: Context): RemoteWipeState {
        val prefs = prefs(context)
        return RemoteWipeState(
            pendingCommandId = prefs.getString(KEY_PENDING_WIPE_CMD_ID, null),
            executeAtMs = prefs.getLong(KEY_PENDING_WIPE_AT_MS, 0L),
            blockedUntilMs = prefs.getLong(KEY_WIPE_BLOCKED_UNTIL_MS, 0L),
            consumed = prefs.getStringSet(KEY_WIPE_CONSUMED, emptySet()).orEmpty(),
            cancelledCommandId = prefs.getString(KEY_WIPE_CANCELLED_CMD, null),
            cancelledAtMs = prefs.getLong(KEY_WIPE_CANCELLED_AT_MS, 0L),
            executedCommandId = prefs.getString(KEY_WIPE_EXECUTED_CMD, null),
            executedAtMs = prefs.getLong(KEY_WIPE_EXECUTED_AT_MS, 0L),
            scheduledAtMs = prefs.getLong(KEY_WIPE_SCHEDULED_AT_MS, 0L),
        )
    }

    fun writeLockState(
        context: Context,
        state: RemoteLockState,
    ) {
        prefs(context)
            .edit()
            .putLong(KEY_LAST_LOCK_MS, state.lastLockMs)
            .putLong(KEY_LOCK_WINDOW_START_MS, state.windowStartMs)
            .putInt(KEY_LOCK_DAY_COUNT, state.dayCount)
            .putStringSet(KEY_LOCK_CONSUMED, state.consumed)
            .commit()
    }

    fun writeWipeState(
        context: Context,
        state: RemoteWipeState,
    ) {
        prefs(context)
            .edit()
            .putString(KEY_PENDING_WIPE_CMD_ID, state.pendingCommandId)
            .putLong(KEY_PENDING_WIPE_AT_MS, state.executeAtMs)
            .putLong(KEY_WIPE_BLOCKED_UNTIL_MS, state.blockedUntilMs)
            .putStringSet(KEY_WIPE_CONSUMED, state.consumed)
            .putString(KEY_WIPE_CANCELLED_CMD, state.cancelledCommandId)
            .putLong(KEY_WIPE_CANCELLED_AT_MS, state.cancelledAtMs)
            .putString(KEY_WIPE_EXECUTED_CMD, state.executedCommandId)
            .putLong(KEY_WIPE_EXECUTED_AT_MS, state.executedAtMs)
            .putLong(KEY_WIPE_SCHEDULED_AT_MS, state.scheduledAtMs)
            .commit()
    }

    fun stopState(context: Context): RemoteStopState {
        val prefs = prefs(context)
        return RemoteStopState(
            commandId = prefs.getString(KEY_STOP_COMMAND_ID, null),
            activatedAtMs = prefs.getLong(KEY_STOP_ACTIVATED_AT_MS, 0L),
            expiresAtMs = prefs.getLong(KEY_STOP_EXPIRES_AT_MS, 0L),
            consumed = prefs.getStringSet(KEY_STOP_CONSUMED, emptySet()).orEmpty(),
        )
    }

    fun writeStopState(
        context: Context,
        state: RemoteStopState,
    ) {
        prefs(context)
            .edit()
            .putString(KEY_STOP_COMMAND_ID, state.commandId)
            .putLong(KEY_STOP_ACTIVATED_AT_MS, state.activatedAtMs)
            .putLong(KEY_STOP_EXPIRES_AT_MS, state.expiresAtMs)
            .putStringSet(KEY_STOP_CONSUMED, state.consumed)
            .commit()
    }

    private fun prefs(context: Context): SharedPreferences {
        val application = context.applicationContext
        return application.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }
}
