package com.jeffers.phonediary.admin

import com.jeffers.phonediary.data.ManagedDevicePolicy

/**
 * The measured difference between the policy a family published and the settings the phone
 * is actually carrying.
 *
 * Why this has to exist: a Device Owner's restrictions survive ordinary reboots, but not
 * every OEM update. A vendor image that rewrites `no_debugging_features` or drops an
 * always-on VPN during an upgrade leaves the portal showing a policy the phone is not
 * enforcing, and nothing in the app could notice — the signed policy still parsed, the
 * restrictions were still "set" as far as our own records went, and a parent had no reason
 * to look.
 *
 * The comparison is deliberately one-directional. A restriction *missing* is drift; an
 * extra restriction we did not ask for may belong to another administrator or to the
 * platform, and removing it would be the app deciding it knows better than the phone. The
 * heal is a full, idempotent re-apply of the signed policy — the same code path a policy
 * change uses — so there is no second implementation to disagree with the first.
 */
data class DesiredDeviceState(
    val restrictions: Set<String>,
    val privateDnsHost: String,
    val vpnPackage: String,
    val accessibilityServiceRequired: Boolean,
)

data class ActualDeviceState(
    val restrictions: Set<String>,
    val privateDnsHost: String,
    val vpnPackage: String,
    val accessibilityServiceEnabled: Boolean,
)

object PolicyDrift {
    /** The state the signed policy asks for, from the same decisions the applier uses. */
    fun desired(
        policy: ManagedDevicePolicy,
        accessibilityServiceRequired: Boolean,
    ): DesiredDeviceState =
        DesiredDeviceState(
            restrictions =
                DeviceOwnerDecision.restrictions(
                    profile = policy.hardeningProfile,
                    lockDebugging = policy.lockDebugging,
                    lockFactoryReset = policy.lockFactoryReset,
                    updaterReady = policy.autoUpdate,
                    privateDnsEnabled = policy.privateDnsHost != null,
                    vpnEnabled = policy.vpnPackage != null,
                    tetheringLocked = policy.lockTethering,
                ) + WifiGuardrails.restrictions(policy.networkGuardrails),
            privateDnsHost = policy.privateDnsHost.orEmpty(),
            vpnPackage = policy.vpnPackage.orEmpty(),
            accessibilityServiceRequired = accessibilityServiceRequired,
        )

    /**
     * Every field that does not match, as stable names a receipt can list.
     *
     * `restriction:<name>` names the restriction itself rather than "restrictions differ",
     * because "the phone put its settings back" is a sentence a child can check against the
     * status screen, and the parent's copy names what was missing.
     */
    fun diff(
        desired: DesiredDeviceState,
        actual: ActualDeviceState,
    ): List<String> {
        val differences = mutableListOf<String>()
        desired.restrictions
            .filterNot(actual.restrictions::contains)
            .sorted()
            .forEach { differences += "restriction:$it" }
        if (desired.privateDnsHost != actual.privateDnsHost) differences += "private_dns"
        if (desired.vpnPackage != actual.vpnPackage) differences += "vpn"
        if (desired.accessibilityServiceRequired && !actual.accessibilityServiceEnabled) {
            differences += "accessibility_service"
        }
        return differences
    }
}
