package com.jeffers.phonediary.admin

import android.os.Build
import com.jeffers.phonediary.data.ManagedDevicePolicy.HardeningProfile

/** Android user restrictions controlled by the managed-device policy. */
object DeviceOwnerRestrictions {
    const val CONFIG_DATE_TIME = "no_config_date_time"
    const val SAFE_BOOT = "no_safe_boot"
    const val ADD_USER = "no_add_user"
    const val INSTALL_UNKNOWN_SOURCES_GLOBALLY = "no_install_unknown_sources_globally"
    const val DEBUGGING_FEATURES = "no_debugging_features"
    const val FACTORY_RESET = "no_factory_reset"
    const val CONFIG_PRIVATE_DNS = "no_config_private_dns"
    const val CONFIG_VPN = "no_config_vpn"
    const val CONFIG_TETHERING = "no_config_tethering"
    const val ADD_WIFI_CONFIG = "no_add_wifi_config"
    const val AIRPLANE_MODE = "no_airplane_mode"
    const val DATA_ROAMING = "no_data_roaming"
    const val CONFIG_MOBILE_NETWORKS = "no_config_mobile_networks"
    const val CONFIG_LOCATION = "no_config_location"

    /** Credential storage: stops a child adding a corporate certificate to read traffic. */
    const val CONFIG_CREDENTIALS = "no_config_credentials"

    /** Secondary profiles are a second copy of the phone with no guard in it (ADV-1). */
    const val USER_SWITCH = "no_user_switch"

    /** Work-profile style containers, where blocking apps by package does not reach. */
    const val ADD_MANAGED_PROFILE = "no_add_managed_profile"

    /**
     * Private Space (Android 15). Public as `UserManager.DISALLOW_ADD_PRIVATE_PROFILE`.
     */
    const val ADD_PRIVATE_PROFILE = "no_add_private_profile"

    /**
     * Clone profiles (Android 14). Deliberately a literal rather than
     * `UserManager.DISALLOW_ADD_CLONE_PROFILE`: that constant is `@hide` and does not exist in
     * the public SDK this app compiles against, while the restriction string is what the
     * platform stores and enforces.
     */
    const val ADD_CLONE_PROFILE = "no_add_clone_profile"
}

/**
 * Pure policy decisions shared by DPM integration and JVM tests.
 *
 * Everything here is gated on the API level it is *running* on, not the one it was compiled
 * against: a restriction string a device does not know is not enforced, and a read-back that
 * demanded it would fail the whole policy on that phone. [sdkInt] defaults to the platform
 * value; tests pass it explicitly.
 */
object DeviceOwnerDecision {
    const val AFFILIATION_ID = "phonediary-primary"

    /** `DISALLOW_ADD_PRIVATE_PROFILE` arrived in Android 15. */
    const val API_PRIVATE_PROFILE = Build.VERSION_CODES.VANILLA_ICE_CREAM

    /**
     * Clone profiles arrived in Android 14 (API 34).
     *
     * Written as a number rather than as `Build.VERSION_CODES.UPSIDE_DOWN_CAKE` on purpose.
     * `UserControlSupportTest` fails if that constant appears anywhere in this module: six
     * files once gated `setUserControlDisabledPackages()` on it and quietly skipped the call on
     * Android 13 (R12-A1-01). Keeping that ban absolute and unconditional is worth one literal.
     */
    const val API_CLONE_PROFILE = 34

    /** Restrictions that must never depend on optional policy toggles in managed profiles. */
    private val mandatoryManagedRestrictions =
        setOf(
            DeviceOwnerRestrictions.DEBUGGING_FEATURES,
            DeviceOwnerRestrictions.INSTALL_UNKNOWN_SOURCES_GLOBALLY,
        )

    /** Every restriction this build can ask a phone for, at its newest API. */
    fun allRestrictions(): Set<String> =
        setOf(
            DeviceOwnerRestrictions.CONFIG_DATE_TIME,
            DeviceOwnerRestrictions.SAFE_BOOT,
            DeviceOwnerRestrictions.ADD_USER,
            DeviceOwnerRestrictions.ADD_MANAGED_PROFILE,
            DeviceOwnerRestrictions.INSTALL_UNKNOWN_SOURCES_GLOBALLY,
            DeviceOwnerRestrictions.DEBUGGING_FEATURES,
            DeviceOwnerRestrictions.FACTORY_RESET,
            DeviceOwnerRestrictions.CONFIG_PRIVATE_DNS,
            DeviceOwnerRestrictions.CONFIG_VPN,
            DeviceOwnerRestrictions.CONFIG_TETHERING,
            DeviceOwnerRestrictions.ADD_WIFI_CONFIG,
            DeviceOwnerRestrictions.AIRPLANE_MODE,
            DeviceOwnerRestrictions.DATA_ROAMING,
            DeviceOwnerRestrictions.CONFIG_MOBILE_NETWORKS,
            DeviceOwnerRestrictions.CONFIG_LOCATION,
            DeviceOwnerRestrictions.CONFIG_CREDENTIALS,
            DeviceOwnerRestrictions.USER_SWITCH,
            DeviceOwnerRestrictions.ADD_CLONE_PROFILE,
            DeviceOwnerRestrictions.ADD_PRIVATE_PROFILE,
        )

    /**
     * The restrictions a managed phone carries for a hardening profile.
     *
     * `STANDARD` and `STRICT` are both *managed*: the difference between them is how much
     * extra is taken away, never whether the phone can be worked around. That is why
     * `DISALLOW_DEBUGGING_FEATURES` and `DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY` are
     * unconditional in both — they used to hang off `lockDebugging` and `autoUpdate`, so a
     * family that turned automatic updates off silently re-opened wireless ADB and sideloading
     * (R10-ADV1-04).
     */
    fun restrictions(
        profile: HardeningProfile,
        lockDebugging: Boolean,
        lockFactoryReset: Boolean,
        privateDnsEnabled: Boolean = false,
        vpnEnabled: Boolean = false,
        tetheringLocked: Boolean = false,
        locationRequired: Boolean = false,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Set<String> {
        val result = linkedSetOf(DeviceOwnerRestrictions.CONFIG_DATE_TIME)
        if (profile != HardeningProfile.DEV) {
            result += DeviceOwnerRestrictions.SAFE_BOOT
            result += DeviceOwnerRestrictions.ADD_USER
            result += mandatoryManagedRestrictions
            // One phone, one guard. A clone or a second user is the same apps with none of
            // this policy applied to them, so both are refused at every supported level and
            // the newer names are added only where the platform knows them.
            result += DeviceOwnerRestrictions.USER_SWITCH
            result += DeviceOwnerRestrictions.ADD_MANAGED_PROFILE
            result += secondaryProfileRestrictions(sdkInt)
        }
        if (profile == HardeningProfile.STRICT || lockDebugging) {
            result += DeviceOwnerRestrictions.DEBUGGING_FEATURES
        }
        if (profile == HardeningProfile.STRICT || lockFactoryReset) {
            result += DeviceOwnerRestrictions.FACTORY_RESET
        }
        if (profile != HardeningProfile.DEV) {
            // A certificate installed into the phone's credential store decrypts every
            // connection this app makes (R10-NET-01).
            result += DeviceOwnerRestrictions.CONFIG_CREDENTIALS
        }
        if (privateDnsEnabled) result += DeviceOwnerRestrictions.CONFIG_PRIVATE_DNS
        if (vpnEnabled) result += DeviceOwnerRestrictions.CONFIG_VPN
        if (tetheringLocked) result += DeviceOwnerRestrictions.CONFIG_TETHERING
        // Location settings, refused only where the guard needs them (R5-05). The audit found
        // the mirror-image gap: a STRICT profile that requires location left
        // `DISALLOW_CONFIG_LOCATION` unset, so the child could switch the sensor off and the
        // diary's location line would simply stop — a policy that looks enforced from the
        // parent's side and is off from the phone's. Where the policy does need location, the
        // restriction is withheld instead: taking the settings screen away from a phone whose
        // only fix is *in* those settings is how a guard becomes unfixable by its owner.
        if (profile == HardeningProfile.STRICT && !locationRequired) {
            result += DeviceOwnerRestrictions.CONFIG_LOCATION
        }
        return result
    }

    /**
     * The profile restrictions this API level understands.
     *
     * Public so `DeviceOwnerPolicyController` can name exactly what it expects back from the
     * platform instead of hoping a string it cannot check was honoured.
     */
    fun secondaryProfileRestrictions(sdkInt: Int): Set<String> =
        buildSet {
            if (sdkInt >= API_CLONE_PROFILE) add(DeviceOwnerRestrictions.ADD_CLONE_PROFILE)
            if (sdkInt >= API_PRIVATE_PROFILE) add(DeviceOwnerRestrictions.ADD_PRIVATE_PROFILE)
        }

    fun userControlDisabledPackages(phoneDiaryPackage: String): Set<String> = setOf(phoneDiaryPackage)

    /**
     * Whether this policy actually asks the phone to place itself (R5-05).
     *
     * The three categories are the same names `applyPermissionGrants` reads, and they are read
     * in one place so a restriction that depends on the answer cannot disagree with the
     * permission it is protecting. `location_background` implies the foreground grant: a phone
     * asked only for background location still has to render the diary's map.
     */
    fun requiresLocation(requiredCategories: Set<String>): Boolean =
        requiredCategories.any {
            it == "location" || it == "location_precise" || it == "location_background"
        }
}
