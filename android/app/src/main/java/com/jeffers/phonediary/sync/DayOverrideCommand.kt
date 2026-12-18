package com.jeffers.phonediary.sync

import android.content.Context
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.guard.ManualOverride
import com.jeffers.phonediary.guard.ProfileState
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * A parent's one-tap "snow day" or "sick day", applied on the phone that receives it.
 *
 * This lives beside [CommandApplier] rather than inside it because the applier already
 * sits at its own function budget, and because the decision is small and worth testing on
 * its own: the command carries a word, the phone decides which calendar day it applies to,
 * and the override is forgotten at midnight by [ProfileState] itself.
 */
internal object DayOverrideCommand {
    /**
     * Applies the override and acknowledges the command.
     *
     * @return null when the command was applied, or the reason it was rejected.
     */
    fun apply(
        api: PhoneDiaryApi,
        context: Context,
        id: String,
        command: JsonObject,
    ): String? {
        val payload = command["payload"] as? JsonObject
        val kind = ManualOverride.Kind.fromWire(payload?.get("day")?.jsonPrimitive?.contentOrNull)
        if (kind == null) {
            safeAckCommand(api, id, "rejected", "malformed_payload")
            return "day_override without a day"
        }
        // The phone dates its own override. A parent in another timezone, or a portal
        // session that has been open since yesterday, must not decide which calendar day
        // the child is having.
        ProfileState(context).pressOverride(kind)
        safeAckCommand(api, id, "applied", null)
        return null
    }
}
