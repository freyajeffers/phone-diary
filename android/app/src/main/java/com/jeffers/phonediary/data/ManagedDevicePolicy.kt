package com.jeffers.phonediary.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The signed `device_owner` portion of a policy.
 *
 * This is deliberately a closed, additive model. Unknown keys remain in the signed policy but
 * cannot cause a device-side action until a later app version understands them.
 */
data class ManagedDevicePolicy(
    val autoUpdate: Boolean = true,
    val hardeningProfile: HardeningProfile = HardeningProfile.STANDARD,
    val lockDebugging: Boolean = false,
    val lockFactoryReset: Boolean = false,
    val enforcementMode: EnforcementMode = EnforcementMode.OVERLAY,
    val restoreSystemApps: Boolean = true,
    val hiddenSystemApps: Set<String> = emptySet(),
    val focusLockTask: Boolean = false,
    val focusPackages: Set<String> = emptySet(),
    val privateDnsHost: String? = null,
    val vpnPackage: String? = null,
    val vpnLockdown: Boolean = false,
    val vpnAllowlist: Set<String> = emptySet(),
    val frpAccountIds: List<String> = emptyList(),
) {
    enum class HardeningProfile { DEV, STANDARD, STRICT }

    enum class EnforcementMode { OVERLAY, SUSPEND }

    companion object {
        private val packagePattern = Regex("[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+)+")

        fun fromBody(body: String): ManagedDevicePolicy =
            runCatching {
                fromElement(Json.parseToJsonElement(body))
            }.getOrDefault(ManagedDevicePolicy())

        fun fromElement(root: kotlinx.serialization.json.JsonElement): ManagedDevicePolicy {
            val rootObject = root as? JsonObject ?: return ManagedDevicePolicy()
            val owner =
                (rootObject["device_owner"] as? JsonObject)
                    ?: ((rootObject["rules"] as? JsonObject)?.get("device_owner") as? JsonObject)
                    ?: JsonObject(emptyMap())
            val systemApps = owner["system_apps"] as? JsonObject
            val focus = owner["focus_lock_task"]
            val focusObject = focus as? JsonObject
            val vpn = owner["always_on_vpn"] as? JsonObject

            return ManagedDevicePolicy(
                autoUpdate = owner.boolean("auto_update") ?: true,
                hardeningProfile =
                    owner
                        .string("hardening_profile")
                        ?.uppercase()
                        ?.let { value -> runCatching { HardeningProfile.valueOf(value) }.getOrNull() }
                        ?: HardeningProfile.STANDARD,
                lockDebugging = owner.boolean("lock_debugging") ?: false,
                lockFactoryReset = owner.boolean("lock_factory_reset") ?: false,
                enforcementMode =
                    owner
                        .string("enforcement_mode")
                        ?.uppercase()
                        ?.let { value -> runCatching { EnforcementMode.valueOf(value) }.getOrNull() }
                        ?: EnforcementMode.OVERLAY,
                restoreSystemApps = systemApps?.boolean("restore") ?: true,
                hiddenSystemApps =
                    systemApps
                        ?.strings("hidden")
                        ?.filter(::validPackage)
                        ?.toSet()
                        .orEmpty(),
                focusLockTask =
                    when {
                        focusObject != null -> focusObject.boolean("enabled") ?: false
                        focus is JsonPrimitive -> focus.booleanValue()
                        else -> false
                    },
                focusPackages =
                    focusObject
                        ?.strings("packages")
                        ?.filter(::validPackage)
                        ?.toSet()
                        .orEmpty(),
                privateDnsHost = owner.string("private_dns_host")?.takeIf { it.isNotBlank() },
                vpnPackage = vpn?.string("package")?.takeIf(::validPackage),
                vpnLockdown = vpn?.boolean("lockdown") ?: false,
                vpnAllowlist =
                    vpn
                        ?.strings("allowlist")
                        ?.filter(::validPackage)
                        ?.toSet()
                        .orEmpty(),
                frpAccountIds =
                    owner
                        .strings("frp_account_ids")
                        .map(String::trim)
                        .filter(String::isNotEmpty)
                        .distinct(),
            )
        }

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

        private fun JsonPrimitive.booleanValue(): Boolean = contentOrNull?.equals("true", ignoreCase = true) == true

        private fun JsonObject.strings(key: String): List<String> =
            ((this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull })
                .orEmpty()
    }
}
