package com.jeffers.phonediary.data

import android.content.Context
import com.jeffers.phonediary.admin.DeviceOwnerPolicyController
import com.jeffers.phonediary.security.PolicyEnvelopeCheck
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.security.MessageDigest

/**
 * The policy this device currently believes, and the key it trusts.
 *
 * The pinned key id and PEM are stored alongside, which is what makes later
 * verification meaningful: a policy claiming a different key is refused even
 * if the server signed it correctly. Rotation therefore needs an app update or
 * an explicit re-pin — silent rotation is the attack pinning exists to stop.
 */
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
            val stored = load() ?: return com.jeffers.phonediary.guard.PauseScope.MANAGED
            Json
                .parseToJsonElement(stored.body)
                .jsonObject["rules"]
                ?.jsonObject
                ?.get("pause")
                ?.jsonObject
                ?.get("scope")
                ?.jsonPrimitive
                ?.contentOrNull
                ?: com.jeffers.phonediary.guard.PauseScope.MANAGED
        }.getOrDefault(com.jeffers.phonediary.guard.PauseScope.MANAGED)

    /** How often the guard captures and reports, as the policy states it. */
    fun capture(): com.jeffers.phonediary.guard.CapturePolicy =
        com.jeffers.phonediary.guard.CapturePolicy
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

object PolicyApplier {
    sealed interface Outcome {
        data class Applied(
            val revision: Int,
        ) : Outcome

        data class Rejected(
            val revision: Int,
            val reason: String,
        ) : Outcome

        data object UpToDate : Outcome

        data object NoPolicy : Outcome
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    internal fun requiredCategories(s: String): Set<String> = PolicyStore.requiredCategoriesFromBody(s)

    /**
     * Fetches the current revision, verifies it, and acknowledges the result.
     *
     * The acknowledgement is sent either way: a device that refuses a policy
     * must say so, otherwise the portal shows "published" for something the
     * phone never accepted.
     */
    fun apply(
        api: PolicyApi,
        store: PolicyStore,
        context: Context? = null,
        hardener: ((ManagedDevicePolicy, Set<String>) -> DeviceOwnerPolicyController.Outcome)? = null,
    ): Outcome {
        val fetched = api.fetchPolicy()
        val revision = fetched["revision"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
        if (revision == 0) return Outcome.NoPolicy

        val stored = store.load()
        if (stored != null && revision <= stored.revision) return Outcome.UpToDate

        val canonical = fetched["canonical"]?.jsonPrimitive?.contentOrNull
        val expectedSha = fetched["sha256"]?.jsonPrimitive?.contentOrNull
        val keyId = fetched["key_id"]?.jsonPrimitive?.contentOrNull
        val signingKey = fetched["signing_key"]?.jsonPrimitive?.contentOrNull
        val signature =
            fetched["envelope"]
                ?.jsonObject
                ?.get("signature")
                ?.jsonPrimitive
                ?.contentOrNull

        if (canonical == null || expectedSha == null || keyId == null || signingKey == null || signature == null) {
            api.ackPolicy(revision, "rejected", "incomplete_envelope")
            return Outcome.Rejected(revision, "incomplete_envelope")
        }

        // Pinning: the first policy this device sees establishes the key. A later
        // policy claiming a different key is refused rather than trusted,
        // however valid its signature looks.
        if (stored != null && stored.keyId != keyId) {
            api.ackPolicy(revision, "rejected", "key_changed")
            return Outcome.Rejected(revision, "key_changed")
        }

        return when (
            val check =
                PolicyEnvelopeCheck.verify(
                    publicKeyPem = signingKey,
                    canonical = canonical.toByteArray(),
                    signatureBase64 = signature,
                    expectedSha256Hex = expectedSha,
                    sha256 = ::sha256Hex,
                )
        ) {
            is PolicyEnvelopeCheck.Result.Valid -> {
                val managementOutcome =
                    hardener?.invoke(
                        ManagedDevicePolicy.fromBody(canonical),
                        requiredCategories(canonical),
                    ) ?: context?.let { deviceContext ->
                        com.jeffers.phonediary.admin.DeviceOwnerGuard.harden(
                            deviceContext,
                            ManagedDevicePolicy.fromBody(canonical),
                            requiredCategories(canonical),
                        )
                    }
                when (managementOutcome) {
                    is DeviceOwnerPolicyController.Outcome.Failed -> {
                        // A stable code the portal can translate into a sentence, with
                        // the platform's own detail after it for the log and for anyone
                        // reading the acknowledgement row. A bare exception message in
                        // `reason_code` is an identifier no parent can act on.
                        val reason = "hardening_failed: ${managementOutcome.reason}"
                        api.ackPolicy(revision, "rejected", reason)
                        Outcome.Rejected(revision, reason)
                    }

                    DeviceOwnerPolicyController.Outcome.NotOwner,
                    is DeviceOwnerPolicyController.Outcome.Applied,
                    null,
                    -> {
                        store.save(
                            StoredPolicy(
                                revision = revision,
                                keyId = keyId,
                                signingKeyPem = signingKey,
                                canonical = canonical,
                                body = canonical,
                                appliedAtEpochMillis = System.currentTimeMillis(),
                            ),
                        )
                        context?.let { deviceContext ->
                            runCatching {
                                com.jeffers.phonediary.admin.DeviceOwnerScheduleCoordinator
                                    .refresh(deviceContext)
                            }
                        }
                        api.ackPolicy(revision, "applied", null)
                        Outcome.Applied(revision)
                    }
                }
            }

            is PolicyEnvelopeCheck.Result.Invalid -> {
                api.ackPolicy(revision, "rejected", check.reason)
                Outcome.Rejected(revision, check.reason)
            }
        }
    }
}
