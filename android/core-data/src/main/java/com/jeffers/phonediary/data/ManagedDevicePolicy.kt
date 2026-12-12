package com.jeffers.phonediary.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.time.LocalTime

/**
 * The signed `device_owner` portion of a policy.
 *
 * This is deliberately a closed, additive model. Unknown keys remain in the signed policy but
 * cannot cause a device-side action until a later app version understands them.
 */
data class ManagedDevicePolicy(
    val autoUpdate: Boolean = true,
    val updateRepositoryUrl: String? = null,
    val curatedUpdatePackages: Set<String> = emptySet(),
    val packageReleaseGates: Map<String, ReleaseGate> = emptyMap(),
    val hardeningProfile: HardeningProfile = HardeningProfile.STANDARD,
    val lockDebugging: Boolean = false,
    val lockFactoryReset: Boolean = false,
    val lockTethering: Boolean = false,
    val enforcementMode: EnforcementMode = EnforcementMode.OVERLAY,
    val restoreSystemApps: Boolean = true,
    val allowedSystemApps: Set<String> = emptySet(),
    val hiddenSystemApps: Set<String> = emptySet(),
    val focusLockTask: Boolean = false,
    val focusPackages: Set<String> = emptySet(),
    val bedtime: DailyWindow? = null,
    val focusSchedule: DailyWindow? = null,
    val privateDnsHost: String? = null,
    val vpnPackage: String? = null,
    val vpnLockdown: Boolean = false,
    val vpnAllowlist: Set<String> = emptySet(),
    val frpAccountIds: List<String> = emptyList(),
    val browserPolicy: ManagedDevicePolicyGuardrails.BrowserPolicy? = null,
    val networkGuardrails: ManagedDevicePolicyGuardrails.NetworkGuardrails? = null,
    val osUpdate: ManagedDevicePolicyGuardrails.OsUpdatePolicy? = null,
    val calendar: SchoolCalendar? = null,
    val locationProfiles: LocationProfiles = LocationProfiles(),
    val studyPresets: List<StudyPreset> = emptyList(),
) {
    enum class HardeningProfile { DEV, STANDARD, STRICT }

    enum class EnforcementMode {
        OVERLAY,
        SUSPEND,
        HYBRID,
    }

    data class DailyWindow(
        val start: LocalTime,
        val end: LocalTime,
    )

    /**
     * One parent-approved binary: this package, this version code, these bytes (R9-UP-03).
     *
     * A curated package is installed by the phone on a parent's behalf, so "the repository
     * signed it" is not the same statement as "the parent approved it": whoever maintains the
     * release key can publish a new build without the family ever agreeing to it. A gate is
     * the approval — a hash the parent pinned, carried inside the signed policy.
     */
    data class ReleaseGate(
        val packageName: String,
        val versionCode: Int,
        /** Every hash the parent approved for this package at this version. */
        val apkSha256s: Set<String>,
        val expiresAt: String? = null,
    )

    companion object {
        private val packagePattern = Regex("[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+)+")

        fun fromBody(body: String): ManagedDevicePolicy =
            runCatching {
                fromElement(Json.parseToJsonElement(body))
            }.getOrDefault(ManagedDevicePolicy())

        fun fromElement(root: kotlinx.serialization.json.JsonElement): ManagedDevicePolicy {
            val rootObject = root as? JsonObject ?: return ManagedDevicePolicy()
            val owner = ownerFrom(rootObject)
            val systemApps = owner["system_apps"] as? JsonObject
            val focus = owner["focus_lock_task"]
            val focusObject = focus as? JsonObject
            val vpn = owner["always_on_vpn"] as? JsonObject
            val update = owner["auto_update"] as? JsonObject
            val autoUpdate =
                if (update != null) {
                    update.boolean("enabled") ?: true
                } else {
                    owner.boolean("auto_update") ?: true
                }
            val hiddenSystemApps = systemApps?.packageSet("hidden", "hide").orEmpty()
            val allowed = systemApps?.strings("allow").orEmpty()
            val allowedSystemApps = allowed.filter(String::isNotBlank).toSet()
            val focusPackages = focusObject?.packageSet("packages", "allow_packages").orEmpty()
            val vpnAllowlist = vpn?.packageSet("allowlist", "exempt").orEmpty()
            val guardrails = ManagedDevicePolicyGuardrails.of(owner)

            return ManagedDevicePolicy(
                autoUpdate = autoUpdate,
                updateRepositoryUrl = update?.string("repo_url")?.takeIf(String::isNotBlank),
                curatedUpdatePackages =
                    update
                        ?.strings("curated_pkgs")
                        ?.filter(::validPackage)
                        ?.toSet()
                        .orEmpty(),
                packageReleaseGates = PackageReleaseGates.parse(update),
                hardeningProfile =
                    owner
                        .string("hardening_profile")
                        ?.uppercase()
                        ?.let { value -> runCatching { HardeningProfile.valueOf(value) }.getOrNull() }
                        ?: HardeningProfile.STANDARD,
                lockDebugging = owner.boolean("lock_debugging") ?: false,
                lockFactoryReset = owner.boolean("lock_factory_reset") ?: false,
                lockTethering = owner.boolean("lock_tethering") ?: false,
                enforcementMode =
                    owner
                        .string("enforcement_mode")
                        ?.uppercase()
                        ?.let { value -> runCatching { EnforcementMode.valueOf(value) }.getOrNull() }
                        ?: EnforcementMode.OVERLAY,
                restoreSystemApps = systemApps?.boolean("restore") ?: true,
                allowedSystemApps = allowedSystemApps,
                hiddenSystemApps = hiddenSystemApps,
                focusLockTask =
                    when {
                        focusObject != null -> focusObject.boolean("enabled") ?: false
                        focus is JsonPrimitive -> focus.booleanValue()
                        else -> false
                    },
                focusPackages = focusPackages,
                bedtime = owner.dailyWindow("bedtime"),
                focusSchedule = focusObject?.dailyWindow("schedule"),
                privateDnsHost = owner.string("private_dns_host")?.takeIf { it.isNotBlank() },
                vpnPackage = vpn?.string("package")?.takeIf(::validPackage),
                vpnLockdown = vpn?.boolean("lockdown") ?: false,
                vpnAllowlist = vpnAllowlist,
                frpAccountIds =
                    owner
                        .strings("frp_account_ids")
                        .map(String::trim)
                        .filter(String::isNotEmpty)
                        .distinct(),
                browserPolicy = guardrails.browser,
                networkGuardrails = guardrails.network,
                osUpdate = guardrails.update,
            )
        }

        /**
         * A package list under a key, or its older alias when that key is absent.
         *
         * The aliases exist because two waves of the policy document spelled these fields
         * differently (`hidden`/`hide`, `packages`/`allow_packages`, `allowlist`/`exempt`).
         * Both spellings are still accepted, the newer one wins, and every entry keeps the
         * package shape — an unreadable name is dropped rather than passed to Android.
         */
        private fun JsonObject.packageSet(
            key: String,
            alias: String,
        ): Set<String> = strings(key).ifEmpty { strings(alias) }.filter(::validPackage).toSet()

        private fun ownerFrom(rootObject: JsonObject): JsonObject =
            (rootObject["device_owner"] as? JsonObject)
                ?: ((rootObject["rules"] as? JsonObject)?.get("device_owner") as? JsonObject)
                ?: JsonObject(emptyMap())

        /** The same package shape Supabase validates; shared so the two cannot drift. */
        internal fun validPackage(value: String): Boolean = packagePattern.matches(value)

        private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

        private fun JsonObject.boolean(key: String): Boolean? =
            string(key)?.let { value ->
                when (value.lowercase()) {
                    "true" -> true
                    "false" -> false
                    else -> null
                }
            }

        private fun JsonObject.dailyWindow(key: String): DailyWindow? {
            val window = this[key] as? JsonObject ?: return null
            val start = window.string("start")?.let { runCatching { LocalTime.parse(it) }.getOrNull() }
            val end = window.string("end")?.let { runCatching { LocalTime.parse(it) }.getOrNull() }
            return if (start != null && end != null && start != end) DailyWindow(start, end) else null
        }

        private fun JsonPrimitive.booleanValue(): Boolean = contentOrNull?.equals("true", ignoreCase = true) == true

        private fun JsonObject.strings(key: String): List<String> =
            ((this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull })
                .orEmpty()
    }
}
