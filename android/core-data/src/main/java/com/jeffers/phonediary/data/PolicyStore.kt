package com.jeffers.phonediary.data

import android.content.Context
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.db.PhoneDiaryDatabase
import com.jeffers.phonediary.db.toRow
import com.jeffers.phonediary.db.toStoredPolicy
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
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
 * In-memory snapshot of the current [StoredPolicy] and its parsed projections.
 *
 * Never persisted to disk: the signed body in SQLCipher remains the sole persisted source of
 * truth, and this snapshot is invalidated synchronously on every policy write, clear, or
 * database close/wipe.
 */
data class PolicySnapshot(
    val stored: StoredPolicy?,
    val rules: Map<String, Int>,
    val bedtimeWindow: ManagedDevicePolicy.DailyWindow?,
    val requiredCategories: Set<String>,
    val pauseScope: String,
    val capture: CapturePolicy,
    val managedPackages: Set<String>,
    val managedPolicy: ManagedDevicePolicy?,
)

/**
 * The signed policy in force.
 *
 * One row in the encrypted store, written in its own transaction, so a save either
 * happened or it did not — the JSON file it replaced was replaced atomically too, but a
 * torn read across two processes was one rename away from being possible. The parsers
 * below still read the signed body rather than trusting a parsed copy stored on disk,
 * because the body is the thing the signature covers; an in-memory snapshot avoids
 * repeating SQLCipher reads and JSON parses between policy writes.
 */
class PolicyStore private constructor(
    private val database: PhoneDiaryDatabase?,
    private val appContext: Context?,
) {
    constructor(context: Context) : this(null, context.applicationContext)

    constructor(database: PhoneDiaryDatabase) : this(database, null)

    /** Returns the cached in-memory snapshot for this database, loading and parsing once on miss. */
    fun snapshot(): PolicySnapshot {
        val db = runCatching { requireDatabase() }.getOrNull() ?: return EMPTY_SNAPSHOT
        cachedSnapshot?.let { entry ->
            if (entry.database === db && db.isOpen) return entry.snapshot
        }
        val startGen = cacheGeneration
        val stored =
            runCatching { db.policy().load()?.toStoredPolicy() }
                .getOrElse { return EMPTY_SNAPSHOT }
        val built = buildSnapshot(stored)
        synchronized(cacheLock) {
            if (cacheGeneration == startGen && db.isOpen) {
                cachedSnapshot = CachedSnapshot(db, built)
            }
        }
        return built
    }

    fun load(): StoredPolicy? = snapshot().stored

    fun save(policy: StoredPolicy) {
        try {
            runCatching { requireDatabase().policy().put(policy.toRow()) }
        } finally {
            invalidateCache()
        }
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
        try {
            runCatching { requireDatabase().policy().clear() }
        } finally {
            invalidateCache()
        }
    }

    /**
     * Package -> daily budget in seconds. Parsed, never substring-matched: a
     * package name appearing elsewhere in the document must not look like a rule.
     * A rule without a budget is treated as unlimited rather than as zero, so a
     * malformed policy cannot silently lock a child out of everything.
     */
    fun rules(): Map<String, Int> = snapshot().rules

    /**
     * The bedtime window the owner policy carries, or null when it has none.
     *
     * Read through [ManagedDevicePolicy] rather than a second JSON walk so a new field in
     * the signed policy has one parser; a malformed body answers null, which is the safe
     * direction — no window means no bedtime block, never a permanent one.
     */
    fun bedtimeWindow(): ManagedDevicePolicy.DailyWindow? = snapshot().bedtimeWindow

    /**
     * Categories the current policy requires collected.
     *
     * A requirement is not consent: the device still needs the child's agreement
     * and the platform's permission. What this does is decide whether a collector
     * runs at all, so a family that wants no notification history gets none
     * rather than a silent backlog.
     */
    fun requiredCategories(): Set<String> = snapshot().requiredCategories

    /**
     * What a pause covers, as the policy states it: "managed" (only apps with a
     * rule) or "all" (everything except the emergency allowlist).
     */
    fun pauseScope(): String = snapshot().pauseScope

    /** How often the guard captures and reports, as the policy states it. */
    fun capture(): CapturePolicy = snapshot().capture

    /**
     * Packages with a rule, parsed rather than substring-matched: a package name
     * appearing anywhere in the document (a comment, an exception) must not
     * count as managed.
     */
    fun managedPackages(): Set<String> = snapshot().managedPackages

    private fun requireDatabase(): PhoneDiaryDatabase =
        database ?: DiaryDatabase.get(checkNotNull(appContext) { "PolicyStore has neither a store nor a context" })

    private class CachedSnapshot(
        val database: PhoneDiaryDatabase,
        val snapshot: PolicySnapshot,
    )

    companion object {
        private const val LAST_KNOWN_GOOD = "last_known_good_policy"

        private val cacheLock = Any()

        @Volatile
        private var cachedSnapshot: CachedSnapshot? = null

        @Volatile
        private var cacheGeneration: Long = 0L

        private val EMPTY_SNAPSHOT =
            PolicySnapshot(
                stored = null,
                rules = emptyMap(),
                bedtimeWindow = null,
                requiredCategories = emptySet(),
                pauseScope = PauseScope.MANAGED,
                capture = CapturePolicy.DEFAULT,
                managedPackages = emptySet(),
                managedPolicy = null,
            )

        internal fun invalidateCache() {
            synchronized(cacheLock) {
                cacheGeneration++
                cachedSnapshot = null
            }
        }

        fun requiredCategoriesFromBody(body: String?): Set<String> =
            runCatching {
                if (body == null) return emptySet()
                requiredCategoriesFromElement(Json.parseToJsonElement(body))
            }.getOrDefault(emptySet())

        private fun buildSnapshot(stored: StoredPolicy?): PolicySnapshot {
            if (stored == null) return EMPTY_SNAPSHOT
            val root = runCatching { Json.parseToJsonElement(stored.body) }.getOrNull()
            val rules = parseRules(root)
            val managedPolicy =
                runCatching {
                    root?.let { ManagedDevicePolicy.fromElement(it) } ?: ManagedDevicePolicy()
                }.getOrDefault(ManagedDevicePolicy())
            return PolicySnapshot(
                stored = stored,
                rules = rules,
                bedtimeWindow = managedPolicy.bedtime,
                requiredCategories = requiredCategoriesFromElement(root),
                pauseScope = parsePauseScope(root),
                capture = CapturePolicy.fromElement(root),
                managedPackages = rules.keys.toSet(),
                managedPolicy = managedPolicy,
            )
        }

        private fun parseRules(root: JsonElement?): Map<String, Int> =
            runCatching {
                val apps =
                    root
                        ?.jsonObject
                        ?.get("rules")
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

        private fun requiredCategoriesFromElement(root: JsonElement?): Set<String> =
            runCatching {
                val required =
                    root
                        ?.jsonObject
                        ?.get("rules")
                        ?.jsonObject
                        ?.get("collection")
                        ?.jsonObject
                        ?.get("required")
                        ?.jsonArray
                        ?: return emptySet()
                required.mapNotNull { it.jsonPrimitive.contentOrNull }.toSet()
            }.getOrDefault(emptySet())

        private fun parsePauseScope(root: JsonElement?): String =
            runCatching {
                root
                    ?.jsonObject
                    ?.get("rules")
                    ?.jsonObject
                    ?.get("pause")
                    ?.jsonObject
                    ?.get("scope")
                    ?.jsonPrimitive
                    ?.contentOrNull
                    ?: PauseScope.MANAGED
            }.getOrDefault(PauseScope.MANAGED)
    }
}
