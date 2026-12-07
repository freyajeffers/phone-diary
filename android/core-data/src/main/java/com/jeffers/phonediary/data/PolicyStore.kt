package com.jeffers.phonediary.data

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

@Serializable
data class StoredPolicy(
    val revision: Int,
    val keyId: String,
    val signingKeyPem: String,
    val canonical: String,
    val body: String,
    val appliedAtEpochMillis: Long,
)

class PolicyStore(
    private val file: File,
) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "policy.json"))

    private val json = Json { ignoreUnknownKeys = true }

    fun load(): StoredPolicy? =
        runCatching {
            AtomicFileStore.withLock(file) {
                AtomicFileStore.readTextLocked(file)?.let {
                    json.decodeFromString(StoredPolicy.serializer(), it)
                }
            }
        }.getOrNull()

    fun save(policy: StoredPolicy) {
        val encoded = json.encodeToString(StoredPolicy.serializer(), policy)
        AtomicFileStore.withLock(file) {
            AtomicFileStore.writeTextLocked(file, encoded)
            runCatching {
                file.setReadable(false, false)
                file.setReadable(true, true)
            }
        }
    }

    fun clear() {
        AtomicFileStore.delete(file)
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
}
