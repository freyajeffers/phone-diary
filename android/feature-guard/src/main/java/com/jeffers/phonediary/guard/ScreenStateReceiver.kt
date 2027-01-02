package com.jeffers.phonediary.guard

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.EventStore
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.limits.LimitsWatchdog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID

/**
 * Screen state, unlocking, and boot.
 *
 * These are the events that make a diary readable: "asleep at 23:10" explains the
 * silence after it, and a boot at 06:40 explains the gap before. Without them a
 * parent sees holes and has to guess whether the phone was off, asleep, or being
 * withheld.
 *
 * What is not captured: what was on the screen, or what was typed to unlock it.
 * Only the transitions, and only when the policy requires the `screen` category —
 * nothing is generated for data the policy does not ask for.
 */
class ScreenStateReceiver(
    private val onAction: (action: String) -> Unit = {},
) : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val action = intent.action
        val eventType =
            when (action) {
                Intent.ACTION_SCREEN_ON -> "SCREEN_ON"
                Intent.ACTION_SCREEN_OFF -> "SCREEN_OFF"
                Intent.ACTION_USER_PRESENT -> "UNLOCK"
                Intent.ACTION_BOOT_COMPLETED -> "BOOT"
                else -> return
            }
        val appContext = context.applicationContext
        val pending = runCatching { goAsync() }.getOrNull()
        SCOPE.launch {
            try {
                handleReceive(appContext, action, eventType)
            } finally {
                runCatching { pending?.finish() }
            }
        }
    }

    private fun handleReceive(
        appContext: Context,
        action: String,
        eventType: String,
    ) {
        if (action == Intent.ACTION_BOOT_COMPLETED) {
            runCatching { Updates.ensurePeriodic(appContext) }
                .onFailure { error -> Log.w("PD_UPDATE", "could not schedule owner update", error) }
        }
        if (action == Intent.ACTION_USER_PRESENT || action == Intent.ACTION_BOOT_COMPLETED) {
            runCatching { DeviceOwner.reconcile(appContext) }
                .onFailure { error -> Log.w("PD_DEVICE_OWNER", "could not reconcile device governance", error) }
        }
        val settings = PolicyStore(appContext)
        val required = settings.requiredCategories()

        // Unlock is the first reliable foreground boundary after a reboot or a
        // user disabling Accessibility in Settings. Reconcile before app usage
        // resumes so the paused state cannot remain stale for another sync cycle.
        if (action == Intent.ACTION_USER_PRESENT) {
            runCatching { LimitsWatchdog.refresh(appContext) }
                .onFailure { error -> Log.w("PD_LIMITS", "could not refresh after unlock", error) }
        }

        onAction(action)

        // Boot is device lifecycle rather than screen state; it is useful whenever
        // *anything* is being collected, because it explains every gap that starts
        // at a reboot.
        val gate =
            if (eventType == "BOOT") {
                required.isNotEmpty()
            } else {
                "screen" in required
            }
        Log.i("PD_SCREEN", "action=$action required=$required gate=$gate")
        if (!gate) return

        val now = Instant.now().toString()
        runCatching {
            Log.i("PD_SCREEN", "queuing $eventType")
            EventStore(appContext).append(
                DeviceEvent(
                    eventId = UUID.randomUUID().toString(),
                    eventType = eventType,
                    observedAt = now,
                    recordedAt = now,
                    payload =
                        buildJsonObject {
                            // Enough to group by, nothing to read.
                            put("source", "broadcast")
                        },
                ),
            )
        }
    }

    private companion object {
        val SCOPE = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
