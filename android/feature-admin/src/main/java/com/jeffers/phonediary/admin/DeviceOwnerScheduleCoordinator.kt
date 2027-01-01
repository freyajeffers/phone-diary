package com.jeffers.phonediary.admin

import android.app.Activity
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.FocusReleaseStore
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.guard.DayPlan
import com.jeffers.phonediary.guard.DeviceOwnerRuntimePolicy
import com.jeffers.phonediary.guard.PauseStore
import com.jeffers.phonediary.guard.ProfileState
import com.jeffers.phonediary.guard.ScheduleEvaluator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Owns the offline schedule boundary for bedtime and Focus Mode.
 *
 * The policy is already signed and stored locally, so an alarm never needs the network. A
 * boundary wakes the owner, reconciles native app suspension, schedules the following boundary,
 * and asks the Activity to enter or leave Lock Task. The Activity is the only legal place to call
 * startLockTask/stopLockTask; the receiver never fakes that API from a background context.
 */
@Suppress("TooManyFunctions")
object DeviceOwnerScheduleCoordinator {
    private const val PREFS = "device_owner_schedule"
    private const val FOCUS_REQUESTED = "focus_requested"
    private const val ACTION_BOUNDARY = "com.jeffers.phonediary.action.DEVICE_OWNER_SCHEDULE_BOUNDARY"
    private const val REQUEST_CODE = 7812

    fun schedule(
        context: Context,
        policy: ManagedDevicePolicy? = loadPolicy(context),
    ) {
        if (!DeviceOwnerGuard.isOwner(context) || policy == null) {
            cancel(context)
            return
        }
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        val boundary =
            nextBoundary(context, policy) ?: run {
                cancel(context)
                return
            }
        val pending = pendingIntent(context)
        val triggerAtMillis = boundary.toInstant().toEpochMilli()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && alarm.canScheduleExactAlarms()) {
            alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pending)
        } else {
            // Device Owner images may not expose the exact-alarm special access. The fallback
            // still wakes in Doze and is followed by a catch-up on unlock.
            alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pending)
        }
    }

    fun refresh(context: Context) {
        if (!DeviceOwnerGuard.isOwner(context)) {
            cancel(context)
            return
        }
        val policy =
            loadPolicy(context) ?: run {
                cancel(context)
                return
            }
        schedule(context, policy)
        DeviceOwnerPackageController.reconcile(context)
        StudySessionController.reconcile(context, policy)
        // Bedtime boundaries wake us here, which is what opens the camera when the night
        // ends — no network, no second alarm, no chance of the two disagreeing.
        CameraPause.sync(context, policy)
        requestFocusActivityIfNeeded(context, policy)
    }

    fun onBoundary(context: Context) {
        refresh(context)
    }

    fun cancel(context: Context) {
        context.getSystemService(AlarmManager::class.java)?.cancel(pendingIntent(context))
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(FOCUS_REQUESTED)
            .apply()
    }

    /**
     * Called from MainActivity only; Lock Task is an Activity lifecycle operation.
     *
     * The action is derived from the stored policy and nothing else. It used to be overridable
     * by an intent extra naming a focus command, which meant any app, notification or web page
     * able to start this Activity could take the phone out of Lock Task during bedtime — the
     * lock was only as strong as the hardest intent to forge, and forging an intent is not hard
     * (R9-AN-02). A boundary that needs the phone to leave focus says so by changing what
     * [focusNow] answers, never by handing the Activity a word.
     */
    fun applyToActivity(activity: Activity) {
        val action = computeFocusAction(activity, isInLockTaskMode(activity))
        applyFocusAction(activity, action)
    }

    /**
     * Computes the desired Lock Task transition from local policy. Safe to call on a background
     * dispatcher; pass the result to [applyFocusAction] on the main thread.
     */
    fun computeFocusAction(
        context: Context,
        inLockTask: Boolean,
    ): DeviceOwnerRuntimePolicy.FocusAction {
        if (!DeviceOwnerGuard.isOwner(context)) return DeviceOwnerRuntimePolicy.FocusAction.NONE
        val policy = loadPolicy(context) ?: return DeviceOwnerRuntimePolicy.FocusAction.NONE
        val enabled = focusNow(context, policy, now(context))
        return DeviceOwnerRuntimePolicy.focusAction(
            isOwner = true,
            enabled = enabled,
            inLockTask = inLockTask,
        )
    }

    /** Applies a precomputed Lock Task transition on the Activity's main thread. */
    fun applyFocusAction(
        activity: Activity,
        action: DeviceOwnerRuntimePolicy.FocusAction,
    ) {
        when (action) {
            DeviceOwnerRuntimePolicy.FocusAction.ENTER -> {
                activity.startLockTask()
                markFocusRequested(activity, true)
            }
            DeviceOwnerRuntimePolicy.FocusAction.EXIT -> {
                activity.stopLockTask()
                markFocusRequested(activity, false)
            }
            DeviceOwnerRuntimePolicy.FocusAction.NONE -> Unit
        }
    }

    fun isInLockTaskMode(activity: Activity): Boolean = activity.isInLockTaskModeCompat()

    fun nextBoundary(
        context: Context,
        policy: ManagedDevicePolicy,
    ): ZonedDateTime? {
        val now = now(context)
        val windows =
            listOfNotNull(policy.bedtime, policy.focusSchedule, planFor(context, policy, now).focusWindow)
                .distinct()
                .map { window -> ScheduleEvaluator.nextBoundary(now, window.start, window.end) }
        // A study session ends at its own published time, which is not a repeating window
        // the base schedule knows about.
        return (windows + listOfNotNull(StudySessionController.endBoundary(context, policy)))
            .filter { boundary -> boundary.isAfter(now) }
            .minOrNull()
    }

    private fun requestFocusActivityIfNeeded(
        context: Context,
        policy: ManagedDevicePolicy,
    ) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val shouldBeActive = focusNow(context, policy, now(context))
        val wasRequested = prefs.getBoolean(FOCUS_REQUESTED, false)
        if (!shouldBeActive && !wasRequested) return
        // The launcher intent, resolved rather than named: this module sits below the
        // screen it would otherwise have to import, and the app has exactly one LAUNCHER
        // activity. A build that somehow has none has no screen to hand the command to.
        //
        // No extra travels with it: the Activity recomputes the answer from the same policy
        // this method just read, so the intent carries nothing a caller could forge.
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
        val intent =
            launch
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val started = attemptFocusActivityStart { context.startActivity(intent) }
        if (started) {
            markFocusRequested(context, shouldBeActive)
        } else {
            CaptureLog.forContext(context).record(
                "DO_FOCUS_ACTIVITY_REQUEST_FAILED",
                "Android rejected the background Focus Mode activity handoff; the next boundary will retry",
            )
        }
    }

    private fun markFocusRequested(
        context: Context,
        requested: Boolean,
    ) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(FOCUS_REQUESTED, requested)
            .apply()
    }

    private fun loadPolicy(context: Context): ManagedDevicePolicy? =
        PolicyStore(context).load()?.let { ManagedDevicePolicy.fromBody(it.body) }

    private fun now(context: Context): ZonedDateTime =
        ZonedDateTime.ofInstant(
            Instant.ofEpochMilli(PauseStore(context).clock().nowMillis()),
            ZoneId.systemDefault(),
        )

    private fun pendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            Intent(context, DeviceOwnerScheduleReceiver::class.java).setAction(ACTION_BOUNDARY),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
}

/**
 * Today's plan, with the two facts the policy cannot carry: the place the phone is in and
 * any override a parent pressed.
 */
private fun planFor(
    context: Context,
    policy: ManagedDevicePolicy,
    now: ZonedDateTime,
): DayPlan {
    val state = ProfileState(context)
    return DayPlan.resolve(now, policy, state.placeIn(policy), state.override(now.toLocalDate()))
}

/** Whether Focus Mode applies now, calendar exceptions and place profiles included. */
private fun focusNow(
    context: Context,
    policy: ManagedDevicePolicy,
    now: ZonedDateTime,
): Boolean {
    // A break-glass release outranks the schedule for its window. It is a parent saying
    // "not now", and without this check the flag was written and read by nobody: the
    // schedule kept re-entering Lock Task on the next boundary, so an `exit_focus` code
    // released nothing at all (R12-A1-07).
    if (FocusReleaseStore(context).active(PauseStore(context).clock().nowMillis())) return false
    val state = ProfileState(context)
    return DeviceOwnerRuntimePolicy.focusIsActive(now, policy, state.placeIn(policy), state.override(now.toLocalDate()))
}

fun attemptFocusActivityStart(start: () -> Unit): Boolean = runCatching { start() }.isSuccess

private fun Activity.isInLockTaskModeCompat(): Boolean {
    val manager = getSystemService(android.app.ActivityManager::class.java)
    return manager != null && manager.lockTaskModeState != android.app.ActivityManager.LOCK_TASK_MODE_NONE
}

class DeviceOwnerScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action == "com.jeffers.phonediary.action.DEVICE_OWNER_SCHEDULE_BOUNDARY") {
            val appContext = context.applicationContext
            val pending = runCatching { goAsync() }.getOrNull()
            RECEIVER_SCOPE.launch {
                try {
                    DeviceOwnerScheduleCoordinator.onBoundary(appContext)
                } finally {
                    runCatching { pending?.finish() }
                }
            }
        }
    }

    companion object {
        private val RECEIVER_SCOPE = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
