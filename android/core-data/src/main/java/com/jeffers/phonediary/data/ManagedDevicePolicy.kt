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
            val hiddenSystemApps =
                systemApps
                    ?.strings("hidden")
                    ?.ifEmpty { systemApps.strings("hide") }
                    ?.filter(::validPackage)
                    ?.toSet()
                    .orEmpty()
            val allowedSystemApps =
                systemApps
                    ?.strings("allow")
                    ?.filter(String::isNotBlank)
                    ?.toSet()
                    .orEmpty()
            val focusPackages =
                focusObject
                    ?.strings("packages")
                    ?.ifEmpty { focusObject.strings("allow_packages") }
                    ?.filter(::validPackage)
                    ?.toSet()
                    .orEmpty()
            val vpnAllowlist =
                vpn
                    ?.strings("allowlist")
                    ?.ifEmpty { vpn.strings("exempt") }
                    ?.filter(::validPackage)
                    ?.toSet()
                    .orEmpty()

            return ManagedDevicePolicy(
                autoUpdate = autoUpdate,
                updateRepositoryUrl = update?.string("repo_url")?.takeIf(String::isNotBlank),
                curatedUpdatePackages =
                    update
                        ?.strings("curated_pkgs")
                        ?.filter(::validPackage)
                        ?.toSet()
                        .orEmpty(),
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
                frpAccountIds = accounts(owner),
                calendar = SchoolCalendar.fromElement(owner["calendar"]),
                locationProfiles = LocationProfiles.fromElement(owner["location_profiles"]),
                studyPresets = StudyPreset.fromElement(owner["study_presets"]),
            )
        }

        private fun accounts(owner: JsonObject): List<String> =
            owner
                .strings("frp_account_ids")
                .map(String::trim)
                .filter(String::isNotEmpty)
                .distinct()

        private fun ownerFrom(rootObject: JsonObject): JsonObject =
            (rootObject["device_owner"] as? JsonObject)
                ?: ((rootObject["rules"] as? JsonObject)?.get("device_owner") as? JsonObject)
                ?: JsonObject(emptyMap())

        private fun validPackage(value: String): Boolean = packagePattern.matches(value)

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
