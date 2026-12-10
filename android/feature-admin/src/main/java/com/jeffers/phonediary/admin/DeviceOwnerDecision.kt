package com.jeffers.phonediary.admin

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
}

/** Pure policy decisions shared by DPM integration and JVM tests. */
object DeviceOwnerDecision {
    const val AFFILIATION_ID = "phonediary-primary"

    fun restrictions(
        profile: HardeningProfile,
        lockDebugging: Boolean,
        lockFactoryReset: Boolean,
        updaterReady: Boolean,
        privateDnsEnabled: Boolean = false,
        vpnEnabled: Boolean = false,
        tetheringLocked: Boolean = false,
    ): Set<String> {
        val result = linkedSetOf(DeviceOwnerRestrictions.CONFIG_DATE_TIME)
        if (profile != HardeningProfile.DEV) {
            result += DeviceOwnerRestrictions.SAFE_BOOT
            result += DeviceOwnerRestrictions.ADD_USER
            if (updaterReady) result += DeviceOwnerRestrictions.INSTALL_UNKNOWN_SOURCES_GLOBALLY
        }
        if (profile == HardeningProfile.STRICT || lockDebugging) {
            result += DeviceOwnerRestrictions.DEBUGGING_FEATURES
        }
        if (profile == HardeningProfile.STRICT || lockFactoryReset) {
            result += DeviceOwnerRestrictions.FACTORY_RESET
        }
        if (privateDnsEnabled) result += DeviceOwnerRestrictions.CONFIG_PRIVATE_DNS
        if (vpnEnabled) result += DeviceOwnerRestrictions.CONFIG_VPN
        if (tetheringLocked) result += DeviceOwnerRestrictions.CONFIG_TETHERING
        return result
    }

    fun userControlDisabledPackages(phoneDiaryPackage: String): Set<String> = setOf(phoneDiaryPackage)
}
