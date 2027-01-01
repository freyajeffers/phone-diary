package com.jeffers.phonediary.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.time.DayOfWeek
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
    /**
     * The archive a latched household approved for this phone's own updater (KB-W12-02D).
     *
     * Null is a real state with two readings, and the installer tells them apart: a household
     * in single custody has simply not pinned anything, and keeps updating on the repository's
     * signature alone; a latched household with no pin installs nothing until a parent approves
     * a build. Keeping the reading in one place ([SelfUpdatePin]) is what stops the policy and
     * the updater disagreeing about which case a phone is in.
     */
    val selfUpdatePin: SelfUpdatePin? = null,
    val hardeningProfile: HardeningProfile = HardeningProfile.STANDARD,
    val lockDebugging: Boolean = false,
    val lockFactoryReset: Boolean = false,
    val lockTethering: Boolean = false,
    /**
     * How a managed phone enforces a block: by drawing over the app, or by suspending it.
     *
     * The default is [EnforcementMode.SUSPEND] because an overlay is a window the child can
     * dismiss from the recents screen, a second display or a picture-in-picture window, while
     * a suspended package cannot be started at all. `OVERLAY` stays available for a family on
     * a phone that is not the owner, where suspension is not possible (R10-ADV1-02).
     */
    val enforcementMode: EnforcementMode = EnforcementMode.SUSPEND,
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
    /**
     * The SHA-256 of the certificate the always-on VPN package has to be signed by.
     *
     * Kept as the policy wrote it (any of the shapes a tool prints a digest in); the
     * comparison normalises both sides, so a colon cannot decide whether a phone activates
     * its VPN (R12-AN-03).
     */
    val vpnSignerSha256: String? = null,
    val frpAccountIds: List<String> = emptyList(),
    val browserPolicy: ManagedDevicePolicyGuardrails.BrowserPolicy? = null,
    val networkGuardrails: ManagedDevicePolicyGuardrails.NetworkGuardrails? = null,
    val osUpdate: ManagedDevicePolicyGuardrails.OsUpdatePolicy? = null,
    val calendar: SchoolCalendar? = null,
    val locationProfiles: LocationProfiles = LocationProfiles(),
    val studyPresets: List<StudyPreset> = emptyList(),
    val quarantine: QuarantinePolicy = QuarantinePolicy(),
    /**
     * Whether the camera is switched off for the whole of [bedtime].
     *
     * Its own switch rather than a second window, because two schedules that can disagree
     * about when night starts is how a child ends up with a working camera at 2am on a
     * phone whose rules said otherwise. Absent means on-with-no-bedtime, i.e. nothing.
     */
    val cameraDuringBedtime: Boolean = false,
    /** Who to call if the phone is found; shown on the lock screen by the Device Owner. */
    val iceContact: String? = null,
    /**
     * Weekday, weekend, and per-day Bedtime and Focus routines from `rules.schedules`.
     *
     * Available to both unmanaged Accessibility-only phones and managed Device Owner phones;
     * when absent, [effectiveBedtimeWindows] and [effectiveFocusRoutines] fall back to the
     * legacy single-window [bedtime] and [focusSchedule] fields.
     */
    val schedules: PolicySchedules = PolicySchedules(),
) {
    /** Bedtime windows active for [dayOfWeek], falling back to legacy single-window [bedtime]. */
    fun effectiveBedtimeWindows(dayOfWeek: DayOfWeek): List<DailyWindow> =
        schedules.bedtime?.windowsFor(dayOfWeek) ?: listOfNotNull(bedtime)

    /** Enabled Focus routines with windows on [dayOfWeek], falling back to legacy [focusSchedule]. */
    fun effectiveFocusRoutines(dayOfWeek: DayOfWeek): List<FocusRoutine> {
        if (schedules.focus.isNotEmpty()) {
            return schedules.focus.filter { it.enabled && it.schedule.windowsFor(dayOfWeek).isNotEmpty() }
        }
        if (!focusLockTask) return emptyList()
        val legacyWindow = focusSchedule ?: return emptyList()
        return listOf(
            FocusRoutine(
                name = "Focus",
                enabled = true,
                allowPackages = focusPackages,
                schedule =
                    WeeklySchedule(
                        weekdays = listOf(legacyWindow),
                        weekends = listOf(legacyWindow),
                    ),
            ),
        )
    }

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

    data class WeeklySchedule(
        val weekdays: List<DailyWindow> = emptyList(),
        val weekends: List<DailyWindow> = emptyList(),
        val byDay: Map<DayOfWeek, List<DailyWindow>> = emptyMap(),
    ) {
        fun windowsFor(dayOfWeek: DayOfWeek): List<DailyWindow> {
            byDay[dayOfWeek]?.let { return it }
            return when (dayOfWeek) {
                DayOfWeek.SATURDAY, DayOfWeek.SUNDAY -> weekends
                else -> weekdays
            }
        }

        fun isEmpty(): Boolean = weekdays.isEmpty() && weekends.isEmpty() && byDay.isEmpty()
    }

    data class FocusRoutine(
        val name: String,
        val enabled: Boolean = true,
        val allowPackages: Set<String> = emptySet(),
        val schedule: WeeklySchedule = WeeklySchedule(),
    )

    data class PolicySchedules(
        val bedtime: WeeklySchedule? = null,
        val focus: List<FocusRoutine> = emptyList(),
    ) {
        fun isEmpty(): Boolean = (bedtime == null || bedtime.isEmpty()) && focus.isEmpty()
    }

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

    /**
     * New-app quarantine: apps that arrive after provisioning wait for a parent.
     *
     * `enabled` defaults to true, because the whole point is a phone that does not let a
     * friend's sideloaded game run unsupervised the moment it is installed. A family that
     * would rather approve nothing turns it off explicitly; an older policy that has never
     * heard of the block keeps the behaviour, which is the safe direction for a new
     * restriction to fail.
     *
     * `approved` is the parent's list of packages she has said yes to. It exists separately
     * from the budget rules because approval and a limit are different decisions: a parent
     * may approve an app she does not want to limit, and a limit she wrote for an app that
     * was on the phone at provisioning day must not read as "never quarantined".
     */
    data class QuarantinePolicy(
        val enabled: Boolean = true,
        val approved: Set<String> = emptySet(),
    )

    companion object {
        private val packagePattern = Regex("[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+)+")

        /** Long enough for a name and a number, short enough for a lock screen. */
        const val MAX_ICE_CONTACT_LENGTH = 80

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
                selfUpdatePin = SelfUpdateReleaseGates.parse(update),
                hardeningProfile =
                    owner
                        .string("hardening_profile")
                        ?.uppercase()
                        ?.let { value -> runCatching { HardeningProfile.valueOf(value) }.getOrNull() }
                        ?: HardeningProfile.STANDARD,
                lockDebugging = owner.boolean("lock_debugging") ?: false,
                lockFactoryReset = owner.boolean("lock_factory_reset") ?: false,
                lockTethering = owner.boolean("lock_tethering") ?: false,
                // Missing or unreadable is not "the weaker mode": a signed policy that says
                // nothing about enforcement has to leave the phone on the default the audit asks
                // for, and a phone that is not the Device Owner cannot suspend anyway —
                // `DeviceOwnerRuntimePolicy.enforcement` answers OVERLAY there on its own
                // (R10-ADV1-02).
                enforcementMode =
                    owner
                        .string("enforcement_mode")
                        ?.uppercase()
                        ?.let { value -> runCatching { EnforcementMode.valueOf(value) }.getOrNull() }
                        ?: EnforcementMode.SUSPEND,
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
                vpnSignerSha256 = vpn?.string("signer_sha256")?.takeIf { it.isNotBlank() },
                frpAccountIds =
                    owner
                        .strings("frp_account_ids")
                        .map(String::trim)
                        .filter(String::isNotEmpty)
                        .distinct(),
                browserPolicy = guardrails.browser,
                networkGuardrails = guardrails.network,
                osUpdate = guardrails.update,
                quarantine = quarantineFrom(owner["quarantine"]),
                // The camera switch is one boolean inside an object. A block that is present
                // but unreadable reads as off rather than as on: unlike quarantine (where
                // the safe direction is to keep holding unknown apps), switching a camera
                // off on the strength of a typo would be a restriction nobody asked for.
                // The SQL validator refuses the same document at publish time, so this can
                // only be reached by an older publisher.
                cameraDuringBedtime =
                    (owner["camera"] as? JsonObject)?.boolean("disabled_during_bedtime") ?: false,
                iceContact =
                    owner
                        .string("ice_contact")
                        ?.trim()
                        ?.takeIf(String::isNotEmpty)
                        ?.take(MAX_ICE_CONTACT_LENGTH),
                schedules = schedulesFrom(rootObject),
            )
        }

        /**
         * The quarantine block, read leniently in the only direction that is safe.
         *
         * A present, malformed block is not a silent "off": an object with an unreadable
         * `enabled` keeps the default (on), because the failure mode of treating a typo as
         * "off" is a phone that stops quarantining without anyone noticing. `approved` is a
         * package list like every other in this document — an unreadable name is dropped
         * rather than handed to Android.
         */
        internal fun quarantineFrom(element: kotlinx.serialization.json.JsonElement?): QuarantinePolicy {
            val block = element as? JsonObject ?: return QuarantinePolicy()
            val approved = block.packageSet("approved", "allow").filter(String::isNotBlank).toSet()
            return QuarantinePolicy(
                enabled = block.boolean("enabled") ?: true,
                approved = approved,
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

        private fun JsonObject.dailyWindow(key: String): DailyWindow? = parseDailyWindow(this[key])

        private fun parseDailyWindow(element: kotlinx.serialization.json.JsonElement?): DailyWindow? {
            val window = element as? JsonObject ?: return null
            val start = window.string("start")?.let { runCatching { LocalTime.parse(it) }.getOrNull() }
            val end = window.string("end")?.let { runCatching { LocalTime.parse(it) }.getOrNull() }
            return if (start != null && end != null && start != end) DailyWindow(start, end) else null
        }

        private fun parseWindowList(element: kotlinx.serialization.json.JsonElement?): List<DailyWindow> =
            (element as? JsonArray)?.mapNotNull(::parseDailyWindow).orEmpty()

        private fun parseWeeklySchedule(obj: JsonObject): WeeklySchedule {
            val byDay = linkedMapOf<DayOfWeek, List<DailyWindow>>()
            DAY_KEY_MAP.forEach { (key, dayOfWeek) ->
                if (obj.containsKey(key)) {
                    byDay[dayOfWeek] = parseWindowList(obj[key])
                }
            }
            return WeeklySchedule(
                weekdays = parseWindowList(obj["weekdays"]),
                weekends = parseWindowList(obj["weekends"]),
                byDay = byDay,
            )
        }

        internal fun schedulesFrom(rootObject: JsonObject): PolicySchedules {
            val rules = rootObject["rules"] as? JsonObject ?: return PolicySchedules()
            val schedulesObj = rules["schedules"] as? JsonObject ?: return PolicySchedules()
            val bedtime = (schedulesObj["bedtime"] as? JsonObject)?.let(::parseWeeklySchedule)
            val focus =
                (schedulesObj["focus"] as? JsonArray)
                    ?.mapNotNull { entry ->
                        val obj = entry as? JsonObject ?: return@mapNotNull null
                        val name = obj.string("name")?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
                        val enabled = obj.boolean("enabled") ?: true
                        val allow = obj.packageSet("allow_packages", "packages")
                        FocusRoutine(
                            name = name,
                            enabled = enabled,
                            allowPackages = allow,
                            schedule = parseWeeklySchedule(obj),
                        )
                    }.orEmpty()
            return PolicySchedules(bedtime = bedtime, focus = focus)
        }

        private val DAY_KEY_MAP: Map<String, DayOfWeek> =
            mapOf(
                "mon" to DayOfWeek.MONDAY,
                "tue" to DayOfWeek.TUESDAY,
                "wed" to DayOfWeek.WEDNESDAY,
                "thu" to DayOfWeek.THURSDAY,
                "fri" to DayOfWeek.FRIDAY,
                "sat" to DayOfWeek.SATURDAY,
                "sun" to DayOfWeek.SUNDAY,
            )

        private fun JsonPrimitive.booleanValue(): Boolean = contentOrNull?.equals("true", ignoreCase = true) == true

        private fun JsonObject.strings(key: String): List<String> =
            ((this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull })
                .orEmpty()
    }
}
