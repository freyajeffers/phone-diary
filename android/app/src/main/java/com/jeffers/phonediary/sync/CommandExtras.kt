package com.jeffers.phonediary.sync

import android.content.Context
import com.jeffers.phonediary.admin.LostMode
import com.jeffers.phonediary.apps.QuarantineController
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.OverrideStore
import com.jeffers.phonediary.data.OverrideWindow
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.PolicyStore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * The two commands that change what a phone allows *now* rather than what it enforces.
 *
 * They live outside [CommandApplier] because that object already spends its function
 * budget on the kinds that move time and money; a window for one app and a lost-phone
 * lock are a different trade, and keeping them here leaves both objects readable.
 */
object CommandExtras {
    /**
     * Lost Mode: lock the phone and leave a return instruction on its lock screen.
     *
     * Two commands in one kind — `enabled` true engages, false puts the everyday line back —
     * because a parent looking for a phone does not want to hunt for a second button to
     * undo it. The contact comes from the signed policy, never from the command payload: a
     * command is a live message, and the number a finder is told to call should be the one
     * the family published.
     */
    internal fun applyLostMode(
        api: PhoneDiaryApi,
        context: Context,
        id: String,
        command: JsonObject,
    ): CommandApplier.CommandResult {
        val payload = command["payload"] as? JsonObject
        val rawEnabled = payload?.get("enabled")?.jsonPrimitive?.contentOrNull
        val enabled = rawEnabled?.toBooleanStrictOrNull() ?: true
        val stored = PolicyStore(context).load()
        val policy = stored?.let { record -> ManagedDevicePolicy.fromBody(record.body) }
        val contact = policy?.iceContact
        if (enabled && !LostMode.engage(context, contact)) {
            safeAckCommand(api, id, "rejected", "not_device_owner")
            return CommandApplier.CommandResult(error = "lost_mode needs a Device Owner")
        }
        if (!enabled) LostMode.clear(context, contact)
        CaptureLog.forContext(context).record(
            if (enabled) "LOST_MODE_ENGAGED" else "LOST_MODE_CLEARED",
            if (enabled) "the lock screen says this phone is lost" else "the lock screen is back to normal",
        )
        safeAckCommand(api, id, "applied", null)
        return CommandApplier.CommandResult(applied = true)
    }

    /**
     * A parent's time-boxed yes for one app.
     *
     * The window is stored on the phone, so it survives a reboot and closes without a
     * network round trip; nothing is added to today's usage, which is what makes this
     * different from a bonus. The app is released from quarantine if it was being held,
     * because "you may use this for an hour" and "this is waiting for approval" cannot
     * both be true.
     */
    internal fun applyOverride(
        api: PhoneDiaryApi,
        context: Context,
        id: String,
        command: JsonObject,
    ): CommandApplier.CommandResult {
        val payload = command["payload"] as? JsonObject
        val packageName = payload?.get("package")?.jsonPrimitive?.contentOrNull
        val minutes =
            payload
                ?.get("minutes")
                ?.jsonPrimitive
                ?.contentOrNull
                ?.toIntOrNull()
        if (packageName == null || !PACKAGE_PATTERN.matches(packageName)) {
            safeAckCommand(api, id, "rejected", "malformed_payload")
            return CommandApplier.CommandResult(error = "override without a package")
        }
        val until = OverrideWindow.until(minutes)
        OverrideStore(context).allow(packageName, until)
        runCatching { QuarantineController.override(context, packageName) }
        CaptureLog
            .forContext(context)
            .record("OVERRIDE_ALLOWED", "$packageName ${OverrideWindow.describe(until)}")
        safeAckCommand(api, id, "applied", null)
        return CommandApplier.CommandResult(applied = true)
    }

    /** The package shape the server and the policy parser share. */
    private val PACKAGE_PATTERN = Regex("[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+)+")
}
