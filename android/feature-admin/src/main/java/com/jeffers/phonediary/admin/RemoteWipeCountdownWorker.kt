package com.jeffers.phonediary.admin

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * The visible countdown a parent-ordered wipe runs before it happens (R10-ADV8-04).
 *
 * The audit's finding was that a wipe was instantaneous: the phone was gone the moment the
 * command landed, which is exactly what somebody who wants to destroy the evidence of what they
 * were doing would choose. Twenty-four hours of visible countdown changes who the control belongs
 * to — the person holding the phone can read that it is coming, and can stop it with the phone's
 * own lockscreen credential (see `WipeCancelActivity`).
 *
 * The worker is also the only place that calls the wipe. It re-reads the state each run, so a
 * countdown cancelled, or blocked by an emergency stop after it was scheduled, does not fire.
 */
class RemoteWipeCountdownWorker(
    context: Context,
    parameters: WorkerParameters,
) : Worker(context, parameters) {
    override fun doWork(): Result {
        val state = RemoteActionStore.wipeState(applicationContext)
        val commandId = state.pendingCommandId ?: return Result.success()
        if (RemoteActionGuard.wipeDue(state, System.currentTimeMillis())) {
            cancelNotification(applicationContext)
            DeviceOwnerRemoteActions.executeDueWipeIfNotCancelled(
                context = applicationContext,
                clearFrpBeforeWipe = true,
            )
            return Result.success()
        }
        // Still counting down: keep the notice on screen and check again at the deadline.
        postCountdown(applicationContext, state.executeAtMs)
        schedule(applicationContext, state.executeAtMs)
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "pd_remote_wipe_countdown"
        private const val CHANNEL_ID = "pd_wipe_countdown"
        private const val NOTIFICATION_ID = 41_004

        fun schedule(
            context: Context,
            executeAtMs: Long,
            nowMs: Long = System.currentTimeMillis(),
        ) {
            val delay = (executeAtMs - nowMs).coerceAtLeast(0L)
            val request =
                OneTimeWorkRequestBuilder<RemoteWipeCountdownWorker>()
                    .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                    .build()
            WorkManager
                .getInstance(context)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)
            postCountdown(context, executeAtMs)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
            cancelNotification(context)
        }

        private fun postCountdown(
            context: Context,
            executeAtMs: Long,
        ) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "Wipe countdown",
                        NotificationManager.IMPORTANCE_HIGH,
                    ),
                )
            }
            val cancelIntent =
                Intent(context, WipeCancelActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val cancelPending =
                PendingIntent.getActivity(
                    context,
                    NOTIFICATION_ID,
                    cancelIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            // The sentence the child reads while the countdown runs, with the deadline in it.
            val deadline = Instant.ofEpochMilli(executeAtMs)
            val notice =
                "A parent asked for this phone to be wiped. " +
                    "It happens at $deadline unless you stop it here."
            // A platform warning glyph rather than the app's own icon: this module does not depend
            // on `:core-ui` (the module graph keeps the admin layer free of the presentation
            // layer), and a drawn icon here would blur that boundary.
            val builder =
                Notification
                    .Builder(context, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_warning)
                    .setContentTitle("This phone will be erased")
                    .setContentText(notice)
                    .setOngoing(true)
                    .setAutoCancel(false)
                    .addAction(
                        Notification.Action
                            .Builder(null, "Stop the wipe", cancelPending)
                            .build(),
                    )
            runCatching { manager.notify(NOTIFICATION_ID, builder.build()) }
        }

        private fun cancelNotification(context: Context) {
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
    }
}
