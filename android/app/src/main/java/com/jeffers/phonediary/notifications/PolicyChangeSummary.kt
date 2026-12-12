package com.jeffers.phonediary.notifications

import com.jeffers.phonediary.data.ManagedDevicePolicy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * What changed between the policy the phone had and the one it just accepted, in a child's
 * words.
 *
 * A signed policy arrives as a JSON document. It used to be applied in silence: a parent
 * moved bedtime an hour, and the phone simply behaved differently that night with no
 * explanation anywhere. The portal says what the family decided; the phone should say so
 * too, once, calmly, in sentences that name times and app names rather than fields.
 *
 * The comparison is against the *stored* body, not against a previous parse, because the
 * stored body is what the phone was actually enforcing. Restating an unchanged rule is
 * worse than saying nothing — it reads as a change and sends a child looking for a
 * difference that is not there — so only real differences become sentences.
 *
 * The sentences themselves live in [PolicyChangeWording]; this object decides *whether*
 * there is something to say, and how much of it fits.
 */
object PolicyChangeSummary {
    /** How many sentences a notice carries before the rest are dropped as noise. */
    const val MAX_SENTENCES = 4

    /**
     * @param previousBody the signed body the phone held before, or null for a first policy
     * @param nextBody the signed body just applied
     * @param labelOf package -> the name a child uses, resolved by the caller (an Android
     *   PackageManager lookup needs a context; this function stays testable without one)
     */
    fun describe(
        previousBody: String?,
        nextBody: String,
        labelOf: (String) -> String = { it },
    ): List<String> {
        val next = ManagedDevicePolicy.fromBody(nextBody)
        val previous = previousBody?.let { ManagedDevicePolicy.fromBody(it) }
        if (previous == null) return firstPolicy(next)

        val sentences = mutableListOf<String>()
        PolicyChangeWording.bedtime(previous, next)?.let { sentences += it }
        PolicyChangeWording.focus(previous, next)?.let { sentences += it }
        sentences += PolicyChangeWording.switches(previous, next)
        sentences += budgetChanges(previousBody, nextBody, labelOf)
        return sentences.take(MAX_SENTENCES)
    }

    /** What a phone with no previous policy says: the rules arrived, plus the first bedtime. */
    internal fun firstPolicy(policy: ManagedDevicePolicy): List<String> {
        val sentences = mutableListOf("The family's rules are now on this phone.")
        policy.bedtime?.let { sentences += "Bedtime is ${PolicyChangeWording.window(it)}." }
        return sentences.take(MAX_SENTENCES)
    }

    /** Added, changed and removed daily limits, from the `rules.apps` list. */
    internal fun budgetChanges(
        previousBody: String,
        nextBody: String,
        labelOf: (String) -> String,
    ): List<String> {
        val before = budgets(previousBody)
        val after = budgets(nextBody)
        val changes = mutableListOf<String>()
        (before.keys + after.keys).sorted().forEach { packageName ->
            val old = before[packageName]
            val new = after[packageName]
            when {
                old == null && new != null -> changes += "${labelOf(packageName)} now has ${minutes(new)} a day."
                old != null && new == null -> changes += "${labelOf(packageName)} is no longer limited."
                old != null && new != null && old != new ->
                    changes += "${labelOf(packageName)} now has ${minutes(new)} a day."
            }
        }
        return changes
    }

    /** Package -> daily budget in seconds, from a signed body. */
    internal fun budgets(body: String): Map<String, Int> {
        val apps =
            runCatching {
                val rules = (Json.parseToJsonElement(body) as? JsonObject)?.get("rules") as? JsonObject
                rules?.get("apps") as? JsonArray
            }.getOrNull() ?: return emptyMap()
        val budgets = mutableMapOf<String, Int>()
        apps.forEach { entry ->
            val objectEntry = entry as? JsonObject ?: return@forEach
            val packageName = objectEntry["package"]?.jsonPrimitive?.contentOrNull ?: return@forEach
            val seconds = objectEntry["daily_budget_seconds"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            if (seconds != null) budgets[packageName] = seconds
        }
        return budgets
    }

    /** Whole minutes as a child would say them. */
    internal fun minutes(seconds: Int): String {
        val value = seconds / 60
        return if (value == 1) "1 minute" else "$value minutes"
    }
}
