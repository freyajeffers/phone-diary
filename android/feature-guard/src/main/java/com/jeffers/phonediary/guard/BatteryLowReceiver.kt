package com.jeffers.phonediary.guard

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * One more sync when the battery is about to give out.
 *
 * The sync itself is the app's, reached through [Syncs] the same way the block screen
 * reaches it: this module cannot depend on `:app`, which depends on this one.
 *
 * The broadcast is `ACTION_BATTERY_LOW`, registered in the manifest because the system
 * sends it explicitly. It is not `ACTION_BATTERY_CHANGED`: that one is sticky and cannot be
 * delivered to a manifest-registered receiver at all, which is the trap this comment exists
 * to stop someone re-introducing.
 */
class BatteryLowReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action != Intent.ACTION_BATTERY_LOW) return
        val context = context.applicationContext
        val now = System.currentTimeMillis()
        if (!BatteryLow.shouldSync(BatteryLow.lastGaspAt(context), now)) return
        // Claimed before the work starts: two broadcasts a second apart must not both run a
        // full sync, and a sync that fails is still a sync that was attempted.
        BatteryLow.markSynced(context, now)
        val percent = stickyPercent(context)
        runCatching {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                runCatching { Syncs.runNow(context) }
                    .onFailure { error -> Log.w(TAG, "last-gasp sync failed", error) }
            }
        }.onFailure { error -> Log.w(TAG, "could not start a last-gasp sync", error) }
        Log.i(TAG, "last-gasp sync at ${percent?.let { "$it%" } ?: "an unknown level"}")
    }

    /** The exact level, when the sticky broadcast will still answer. */
    private fun stickyPercent(context: Context): Int? =
        runCatching {
            val battery =
                context.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                    ?: return@runCatching null
            BatteryLow.percent(
                level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1),
                scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1),
            )
        }.getOrNull()

    companion object {
        private const val TAG = "PD_BATTERY"
    }
}
