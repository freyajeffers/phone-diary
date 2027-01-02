package com.jeffers.phonediary.data

import android.content.Context
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.db.PhoneDiaryDatabase
import com.jeffers.phonediary.db.toRow
import com.jeffers.phonediary.db.toStoredPolicy
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Serializable
data class StoredPolicy(
    val revision: Int,
    val keyId: String,
    val signingKeyPem: String,
    val canonical: String,
    val body: String,
    val appliedAtEpochMillis: Long,
    /**
     * The envelope the signature covered, base64, and the signature itself.
     *
     * Optional so every policy written before these fields existed still decodes: the audit
     * reports such a row as "not signed" rather than as broken, because a row that cannot
     * carry a signature is not a row whose signature failed.
     */
    val signedPayloadBase64: String? = null,
    val signatureBase64: String? = null,
    /** 1: the body text is signed. 2: the tagged envelope is. 0: not recorded. */
    val envelopeVersion: Int = 0,
)

/**
 * The signed policy in force.
 *
 * One row in the encrypted store, written in its own transaction, so a save either
 * happened or it did not — the JSON file it replaced was replaced atomically too, but a
 * torn read across two processes was one rename away from being possible. The parsers
 * below are unchanged: they still read the signed body rather than trusting a parsed
 * copy stored next to it, because the body is the thing the signature covers.
 */
class PolicyStore private constructor(
    private val database: PhoneDiaryDatabase?,
    private val appContext: Context?,
) {
    constructor(context: Context) : this(null, context.applicationContext)

    constructor(database: PhoneDiaryDatabase) : this(database, null)

    fun load(): StoredPolicy? = runCatching { requireDatabase().policy().load()?.toStoredPolicy() }.getOrNull()

    fun save(policy: StoredPolicy) {
        runCatching { requireDatabase().policy().put(policy.toRow()) }
    }

    /** Keep the verified policy that was in force before the next policy is committed. */
    fun snapshotLastKnownGood(policy: StoredPolicy) {
        runCatching {
            requireDatabase().meta().put(
                com.jeffers.phonediary.db.MetaRow(
                    LAST_KNOWN_GOOD,
                    Json.encodeToString(StoredPolicy.serializer(), policy),
                ),
            )
        }
    }

    fun lastKnownGood(): StoredPolicy? =
        runCatching {
            requireDatabase().meta().value(LAST_KNOWN_GOOD)?.let {
                Json.decodeFromString(StoredPolicy.serializer(), it)
            }
        }.getOrNull()

    /** Restore the old body while retaining the server revision that was acknowledged. */
    fun restoreLastKnownGood(): StoredPolicy? {
        val current = load() ?: return null
        val good = lastKnownGood() ?: return null
        val restored = good.copy(revision = current.revision, appliedAtEpochMillis = System.currentTimeMillis())
        save(restored)
        return restored
    }

    fun clear() {
        runCatching { requireDatabase().policy().clear() }
    }

    /**
     * Package -> daily budget in seconds. Parsed, never substring-matched: a
     * package name appearing elsewhere in the document must not look like a rule.
     * A rule without a budget is treated as unlimited rather than as zero, so a
     * malformed policy cannot silently lock a child out of everything.
     */
    fun rules(): Map<String, Int> =
        runCatching {
            val stored = load() ?: return emptyMap()
            val apps =
                Json
                    .parseToJsonElement(stored.body)
                    .jsonObject["rules"]
                    ?.jsonObject
                    ?.get("apps")
                    ?.jsonArray ?: return emptyMap()
            apps
                .mapNotNull { entry ->
                    val obj = entry as? JsonObject ?: return@mapNotNull null
                    val pkg = obj["package"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    val budget =
                        obj["daily_budget_seconds"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                            ?: Int.MAX_VALUE
                    pkg to budget
                }.toMap()
        }.getOrDefault(emptyMap())

    /**
     * The bedtime window the owner policy carries, or null when it has none.
     *
     * Read through [ManagedDevicePolicy] rather than a second JSON walk so a new field in
     * the signed policy has one parser; a malformed body answers null, which is the safe
     * direction — no window means no bedtime block, never a permanent one.
     */
    fun bedtimeWindow(): ManagedDevicePolicy.DailyWindow? =
        runCatching { load()?.let { ManagedDevicePolicy.fromBody(it.body).bedtime } }.getOrNull()

    /** Overall daily screen-time cap in seconds across non-exempt apps, or null when unset. */
    fun dailyCapSeconds(): Int? = dailyCapSecondsFromBody(load()?.body)

    /** Shared daily screen-time budgets keyed by canonical app category (`games`, `social`, ...). */
    fun categoryBudgets(): Map<String, Int> = categoryBudgetsFromBody(load()?.body)

    /** Weekday, weekend, and per-day Bedtime and Focus routines from `rules.schedules`. */
    fun schedules(): ManagedDevicePolicy.PolicySchedules =
        runCatching { load()?.let { ManagedDevicePolicy.fromBody(it.body).schedules } }
            .getOrNull()
            ?: ManagedDevicePolicy.PolicySchedules()

    /**
     * Categories the current policy requires collected.
     *
     * A requirement is not consent: the device still needs the child's agreement
     * and the platform's permission. What this does is decide whether a collector
     * runs at all, so a family that wants no notification history gets none
     * rather than a silent backlog.
     */
    fun requiredCategories(): Set<String> =
        requiredCategoriesFromBody(
            load()?.body,
        )

    companion object {
        private const val LAST_KNOWN_GOOD = "last_known_good_policy"

        fun requiredCategoriesFromBody(body: String?): Set<String> =
            runCatching {
                if (body == null) return emptySet()
                val required =
                    Json
                        .parseToJsonElement(body)
                        .jsonObject["rules"]
                        ?.jsonObject
                        ?.get("collection")
                        ?.jsonObject
                        ?.get("required")
                        ?.jsonArray
                        ?: return emptySet()
                required.mapNotNull { it.jsonPrimitive.contentOrNull }.toSet()
            }.getOrDefault(emptySet())

        fun dailyCapSecondsFromBody(body: String?): Int? =
            runCatching {
                if (body == null) return null
                val raw =
                    Json
                        .parseToJsonElement(body)
                        .jsonObject["rules"]
                        ?.jsonObject
                        ?.get("daily_cap_seconds")
                        ?.jsonPrimitive
                        ?.contentOrNull
                        ?.toIntOrNull()
                        ?: return null
                raw.takeIf { it in 0..SECONDS_PER_DAY }
            }.getOrNull()

        fun categoryBudgetsFromBody(body: String?): Map<String, Int> =
            runCatching {
                if (body == null) return emptyMap()
                val categories =
                    Json
                        .parseToJsonElement(body)
                        .jsonObject["rules"]
                        ?.jsonObject
                        ?.get("categories")
                        ?.jsonArray
                        ?: return emptyMap()
                categories
                    .mapNotNull { entry ->
                        val obj = entry as? JsonObject ?: return@mapNotNull null
                        val category =
                            obj["category"]
                                ?.jsonPrimitive
                                ?.contentOrNull
                                ?.trim()
                                ?.lowercase()
                                ?.takeIf { it in AppCategoryResolver.ALLOWED }
                                ?: return@mapNotNull null
                        val budget =
                            obj["daily_budget_seconds"]
                                ?.jsonPrimitive
                                ?.contentOrNull
                                ?.toIntOrNull()
                                ?.takeIf { it in 0..SECONDS_PER_DAY }
                                ?: return@mapNotNull null
                        category to budget
                    }.toMap()
            }.getOrDefault(emptyMap())

        private const val SECONDS_PER_DAY = 86_400
    }

    /**
     * What a pause covers, as the policy states it: "managed" (only apps with a
     * rule) or "all" (everything except the emergency allowlist).
     */
    fun pauseScope(): String =
        runCatching {
            val stored = load() ?: return PauseScope.MANAGED
            Json
                .parseToJsonElement(stored.body)
                .jsonObject["rules"]
                ?.jsonObject
                ?.get("pause")
                ?.jsonObject
                ?.get("scope")
                ?.jsonPrimitive
                ?.contentOrNull
                ?: PauseScope.MANAGED
        }.getOrDefault(PauseScope.MANAGED)

    /** How often the guard captures and reports, as the policy states it. */
    fun capture(): CapturePolicy =
        CapturePolicy
            .fromPolicyBody(load()?.body)

    /**
     * Packages with a rule, parsed rather than substring-matched: a package name
     * appearing anywhere in the document (a comment, an exception) must not
     * count as managed.
     */
    fun managedPackages(): Set<String> =
        runCatching {
            val stored = load() ?: return emptySet()
            val rules = Json.parseToJsonElement(stored.body).jsonObject["rules"] ?: return emptySet()
            val apps = rules.jsonObject["apps"]?.jsonArray ?: return emptySet()
            apps
                .mapNotNull { entry ->
                    (entry as? JsonObject)?.get("package")?.jsonPrimitive?.contentOrNull
                }.toSet()
        }.getOrDefault(emptySet())

    private fun requireDatabase(): PhoneDiaryDatabase =
        database ?: DiaryDatabase.get(checkNotNull(appContext) { "PolicyStore has neither a store nor a context" })
}
