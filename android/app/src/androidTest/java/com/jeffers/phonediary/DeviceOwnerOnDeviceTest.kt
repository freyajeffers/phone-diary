package com.jeffers.phonediary

import android.app.admin.DevicePolicyManager
import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.jeffers.phonediary.admin.DeviceOwnerGuard
import com.jeffers.phonediary.admin.DeviceOwnerManagedState
import com.jeffers.phonediary.admin.DeviceOwnerNetworkStateRestorer
import com.jeffers.phonediary.admin.DeviceOwnerPackageController
import com.jeffers.phonediary.admin.DeviceOwnerPolicyController
import com.jeffers.phonediary.admin.DeviceOwnerRestrictions
import com.jeffers.phonediary.admin.DeviceOwnerStateLedger
import com.jeffers.phonediary.admin.DeviceOwnerStateRestorer
import com.jeffers.phonediary.admin.DeviceOwnerSystemAppRestorer
import com.jeffers.phonediary.admin.DeviceOwnerUnenroller
import com.jeffers.phonediary.admin.PhoneDiaryAdmin
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.data.StoredPolicy
import com.jeffers.phonediary.network.AlwaysOnVpnCoordinator
import com.jeffers.phonediary.network.PrivateDnsManager
import com.jeffers.phonediary.network.VpnSigner
import com.jeffers.phonediary.security.Ed25519
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * Disposable Waydroid coverage for the real Device Owner lifecycle.
 *
 * This test is opt-in because the final assertion intentionally clears Device Owner after all
 * restoration checks have completed. Invoke it only on a disposable test image with:
 * `-e device_owner_e2e true`.
 *
 * The fixture models the parent portal's signed authorization path. It never creates, stores, or
 * accepts a child-entered local credential.
 */
@RunWith(AndroidJUnit4::class)
class DeviceOwnerOnDeviceTest {
    @Test
    fun managedPolicyAppliesAndParentPortalOffboardsWithoutLeavingControls() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(
            "pass -e device_owner_e2e true on a disposable Device Owner image",
            arguments.getString("device_owner_e2e") == "true",
        )

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val vpnPackage = instrumentation.context.packageName
        assumeTrue("Phone Diary must be the active Device Owner", DeviceOwnerGuard.isOwner(context))
        val manager = context.getSystemService(DevicePolicyManager::class.java)
        assertNotNull("DevicePolicyManager is unavailable", manager)
        val dpm = manager ?: return
        val admin = PhoneDiaryAdmin.component(context)
        val disposablePackage = "com.android.calculator2"
        val deviceStore = DeviceStore(context)
        val policyStore = PolicyStore(context)
        val existingEnrollment = deviceStore.load()
        val existingPolicy = policyStore.load()
        if (
            existingEnrollment?.deviceId == FIXTURE_DEVICE_ID &&
            existingPolicy?.keyId == FIXTURE_POLICY_KEY_ID
        ) {
            val existingState = DeviceOwnerStateLedger.read(context)
            if (existingState.restrictionsCaptured) {
                val cleanupErrors = mutableListOf<String>()
                cleanupErrors += DeviceOwnerStateRestorer.restoreRestrictions(context)
                cleanupErrors += DeviceOwnerSystemAppRestorer.restoreSystemAppsResult(context).errors
                cleanupErrors += DeviceOwnerStateRestorer.restorePackages(context)
                cleanupErrors += DeviceOwnerStateRestorer.restorePolicySettings(context)
                if (!DeviceOwnerStateRestorer.restoreLockTaskPackages(context)) {
                    cleanupErrors += "restore_lock_task"
                }
                cleanupErrors += DeviceOwnerNetworkStateRestorer.restoreNetwork(context)
                assertTrue("failed fixture cleanup: $cleanupErrors", cleanupErrors.isEmpty())
            }
            deviceStore.clear()
            policyStore.clear()
            DeviceOwnerStateLedger.clear(context)
        }

        assumeTrue(
            "the disposable package must be installed",
            runCatching {
                context.packageManager.getApplicationInfo(
                    disposablePackage,
                    PackageManager.ApplicationInfoFlags.of(0),
                )
            }.isSuccess,
        )
        assumeTrue(
            "the test APK must expose its VPN fixture",
            runCatching {
                context.packageManager.getServiceInfo(
                    android.content.ComponentName(vpnPackage, TestVpnService::class.java.name),
                    PackageManager.ComponentInfoFlags.of(0),
                )
            }.isSuccess,
        )
        assumeTrue(
            "the disposable image must not already contain an enrollment or pinned policy",
            deviceStore.load() == null && policyStore.load() == null,
        )

        // The image is disposable; remove only state left by failed opt-in harness attempts.
        DeviceOwnerStateLedger.clear(context)

        val keyPair = Ed25519.keyPairGenerator().generateKeyPair()
        val deviceId = FIXTURE_DEVICE_ID
        val deviceKeyFingerprint = "waydroid-e2e-device"
        val policyKeyId = FIXTURE_POLICY_KEY_ID
        val signingKeyPem = publicKeyPem(keyPair.public)
        deviceStore.save(
            Enrollment(
                deviceId = deviceId,
                familyId = "d0d0d0d0-0000-0000-0000-000000000001",
                familyName = "Waydroid fixture",
                deviceName = "Waydroid fixture",
                keyFingerprint = deviceKeyFingerprint,
                publicKeyPem = signingKeyPem,
                wrappedPrivateKey = "",
                accessToken = "fixture",
                refreshToken = null,
                expiresAtEpochSeconds = 0,
            ),
        )
        policyStore.save(
            StoredPolicy(
                revision = 7,
                keyId = policyKeyId,
                signingKeyPem = signingKeyPem,
                canonical = "{}",
                body = "{}",
                appliedAtEpochMillis = System.currentTimeMillis(),
            ),
        )

        try {
            assertTrue("parent portal binding was not recognized", DeviceOwnerUnenroller.hasRemoteOffboardingBinding(context))

            val policy =
                ManagedDevicePolicy(
                    hardeningProfile = ManagedDevicePolicy.HardeningProfile.STRICT,
                    lockDebugging = true,
                    lockFactoryReset = true,
                    lockTethering = true,
                    focusLockTask = true,
                    focusPackages = setOf(context.packageName),
                    hiddenSystemApps = setOf(disposablePackage),
                    // Waydroid omits no_config_private_dns from DPM read-back; exercise the manager below.
                    privateDnsHost = null,
                    frpAccountIds = emptyList(),
                )
            val outcome = DeviceOwnerPolicyController.apply(context, policy)
            val applied = outcome as? DeviceOwnerPolicyController.Outcome.Applied
            val failureMessage =
                "Device Owner policy application failed: $outcome; " +
                    "capture=${captureSummary(DeviceOwnerStateLedger.read(context))}; " +
                    "restrictions=${probe { dpm.getUserRestrictions(admin).keySet() }}"
            assertNotNull(failureMessage, applied)
            assertTrue(
                "reapplying the same Device Owner policy was not idempotent",
                DeviceOwnerPolicyController.apply(context, policy) is DeviceOwnerPolicyController.Outcome.Applied,
            )

            val expectedRestrictions =
                setOf(
                    DeviceOwnerRestrictions.CONFIG_DATE_TIME,
                    DeviceOwnerRestrictions.SAFE_BOOT,
                    DeviceOwnerRestrictions.ADD_USER,
                    DeviceOwnerRestrictions.INSTALL_UNKNOWN_SOURCES_GLOBALLY,
                    DeviceOwnerRestrictions.DEBUGGING_FEATURES,
                    DeviceOwnerRestrictions.FACTORY_RESET,
                    DeviceOwnerRestrictions.CONFIG_TETHERING,
                )
            val restrictions = dpm.getUserRestrictions(admin).keySet()
            assertTrue("managed restrictions were not applied", restrictions.containsAll(expectedRestrictions))
            assertTrue("self uninstall protection was not applied", dpm.isUninstallBlocked(admin, context.packageName))
            assertTrue("automatic time was not applied", dpm.getAutoTimeEnabled(admin))
            assertTrue("automatic time zone was not applied", dpm.getAutoTimeZoneEnabled(admin))
            assertTrue("focus allowlist was not applied", dpm.getLockTaskPackages(admin).contains(context.packageName))
            assertTrue("system package hiding was not applied", dpm.isApplicationHidden(admin, disposablePackage))
            val capturedState = DeviceOwnerStateLedger.read(context)
            assertTrue("FRP baseline was not captured", capturedState.frpCaptured)
            if (capturedState.frpSupported) {
                val frpPolicy =
                    dpm.getFactoryResetProtectionPolicy(admin)
                assertTrue("FRP baseline should be readable when supported", frpPolicy != null)
                val frpOutcome =
                    DeviceOwnerPolicyController.apply(
                        context,
                        policy.copy(frpAccountIds = listOf(FIXTURE_FRP_ACCOUNT)),
                    )
                assertTrue(
                    "FRP policy application failed: $frpOutcome",
                    frpOutcome is DeviceOwnerPolicyController.Outcome.Applied,
                )
                val appliedFrp = dpm.getFactoryResetProtectionPolicy(admin)
                assertTrue("FRP policy was not enabled", appliedFrp?.isFactoryResetProtectionEnabled == true)
                assertEquals(FIXTURE_FRP_ACCOUNT, appliedFrp?.factoryResetProtectionAccounts?.single())
            } else {
                assertFalse("unsupported FRP should be marked unsupported", capturedState.frpSupported)
                assertEquals(
                    DeviceOwnerPolicyController.Outcome.Failed("frp_unsupported"),
                    DeviceOwnerPolicyController.apply(
                        context,
                        policy.copy(frpAccountIds = listOf(FIXTURE_FRP_ACCOUNT)),
                    ),
                )
            }
            assertTrue("private DNS manager could not apply", PrivateDnsManager.apply(context, "dns.google"))
            assertTrue("private DNS policy was not applied", dpm.getGlobalPrivateDnsHost(admin) == "dns.google")
            // The pin is this build's own signer: the test installs a VPN service inside the
            // app under test, so the certificate that has to match is the one that signed
            // this APK. An unpinned or mis-pinned VPN must be refused (R12-AN-03).
            val ownSigner = VpnSigner.signerDigests(context, vpnPackage).singleOrNull()
            assertNotNull("the test APK must have exactly one signer", ownSigner)
            val allowlist = setOf(context.packageName)
            assertFalse(
                "an unpinned VPN must not be locked down",
                AlwaysOnVpnCoordinator.apply(
                    context,
                    vpnPackage,
                    lockdown = true,
                    configuredAllowlist = allowlist,
                    expectedSignerSha256 = null,
                ),
            )
            assertFalse(
                "a VPN signed by a key the policy did not name must not be locked down",
                AlwaysOnVpnCoordinator.apply(
                    context,
                    vpnPackage,
                    lockdown = true,
                    configuredAllowlist = allowlist,
                    expectedSignerSha256 = "0".repeat(64),
                ),
            )
            assertTrue(
                "always-on VPN manager could not apply",
                AlwaysOnVpnCoordinator.apply(
                    context,
                    vpnPackage,
                    lockdown = true,
                    configuredAllowlist = allowlist,
                    expectedSignerSha256 = ownSigner,
                ),
            )
            assertEquals(vpnPackage, dpm.getAlwaysOnVpnPackage(admin))
            assertTrue("VPN lockdown was not applied", dpm.isAlwaysOnVpnLockdownEnabled(admin))
            assertEquals(
                AlwaysOnVpnCoordinator.effectiveLockdownAllowlist(setOf(context.packageName), lockdown = true),
                dpm.getAlwaysOnVpnLockdownWhitelist(admin),
            )

            val suspended =
                DeviceOwnerPackageController.suspend(
                    context = context,
                    candidates = setOf(disposablePackage),
                    launcherPackage = null,
                    dialerPackages = emptySet(),
                    imePackages = emptySet(),
                    emergencyPackages = emptySet(),
                    reason = "Waydroid Device Owner lifecycle test",
                )
            assertTrue("package suspension was not applied", disposablePackage in suspended)
            assertTrue("package suspension read-back failed", context.packageManager.isPackageSuspended(disposablePackage))

            val invalid =
                DeviceOwnerUnenroller.unenrollRemote(
                    context,
                    remoteCommand(
                        keyPair.private,
                        deviceId = "22222222-2222-2222-2222-222222222222",
                        deviceKeyFingerprint = deviceKeyFingerprint,
                        policyRevision = 7,
                        policyKeyId = policyKeyId,
                    ),
                )
            assertFalse("retargeted parent authorization was accepted", invalid.authorized)
            assertTrue("retargeted authorization changed owner state", DeviceOwnerGuard.isOwner(context))

            val report =
                DeviceOwnerUnenroller.unenrollRemote(
                    context,
                    remoteCommand(
                        keyPair.private,
                        deviceId = deviceId,
                        deviceKeyFingerprint = deviceKeyFingerprint,
                        policyRevision = 7,
                        policyKeyId = policyKeyId,
                    ),
                )
            assertTrue("parent authorization was rejected: ${report.errors}", report.authorized)
            assertTrue("Device Owner was not cleared: ${report.errors}", report.ownerCleared)
            assertTrue("offboarding restoration reported errors: ${report.errors}", report.errors.isEmpty())
            assertFalse("Device Owner remained after successful offboarding", dpm.isDeviceOwnerApp(context.packageName))
            assertFalse(
                "suspended package remained after offboarding",
                context.packageManager.isPackageSuspended(disposablePackage),
            )
            assertTrue(
                "hidden package was not restored",
                context.packageManager
                    .getApplicationInfo(
                        disposablePackage,
                        PackageManager.ApplicationInfoFlags.of(0),
                    ).enabled,
            )
        } finally {
            if (!DeviceOwnerGuard.isOwner(context)) {
                deviceStore.clear()
                policyStore.clear()
                DeviceOwnerStateLedger.clear(context)
            }
        }
    }

    private fun remoteCommand(
        privateKey: PrivateKey,
        deviceId: String,
        deviceKeyFingerprint: String,
        policyRevision: Int,
        policyKeyId: String,
    ): JsonObject {
        val commandId = UUID.randomUUID().toString()
        val expiresAt = Instant.now().plusSeconds(600).toString()
        val kind = "unenroll_device_owner"
        val canonical =
            """{"command_id":"$commandId","kind":"$kind","expires_at":"$expiresAt","device_id":"$deviceId","device_key_fingerprint":"$deviceKeyFingerprint","policy_revision":$policyRevision,"policy_key_id":"$policyKeyId"}"""
        val canonicalBytes = canonical.toByteArray()
        val signature =
            Ed25519.signature().run {
                initSign(privateKey)
                update(canonicalBytes)
                sign()
            }
        val authorization =
            JsonObject(
                mapOf(
                    "key_id" to JsonPrimitive(policyKeyId),
                    "canonical" to JsonPrimitive(canonical),
                    "signature" to JsonPrimitive(Base64.getEncoder().encodeToString(signature)),
                    "sha256" to JsonPrimitive(sha256Hex(canonicalBytes)),
                ),
            )
        return JsonObject(
            mapOf(
                "command_id" to JsonPrimitive(commandId),
                "device_id" to JsonPrimitive(deviceId),
                "kind" to JsonPrimitive(kind),
                "expires_at" to JsonPrimitive(expiresAt),
                "payload" to JsonObject(mapOf("authorization" to authorization)),
            ),
        )
    }

    private fun publicKeyPem(publicKey: PublicKey): String {
        val body = Base64.getEncoder().encodeToString(publicKey.encoded)
        return "-----BEGIN PUBLIC KEY-----\n$body\n-----END PUBLIC KEY-----\n"
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun <T> probe(read: () -> T): String =
        runCatching { read().toString() }
            .fold(
                onSuccess = { "ok:$it" },
                onFailure = { "error:${it.javaClass.simpleName}" },
            )

    private fun captureSummary(state: DeviceOwnerManagedState): String =
        "restrictions=${state.restrictionsCaptured}," +
            "userControl=${state.userControlCaptured}," +
            "lockTask=${state.lockTaskCaptured}," +
            "lockTaskFeatures=${state.lockTaskFeaturesCaptured}," +
            "autoTime=${state.autoTimeCaptured}," +
            "autoTimeZone=${state.autoTimeZoneCaptured}," +
            "privateDns=${state.privateDnsCaptured}," +
            "vpn=${state.vpnCaptured}," +
            "frp=${state.frpCaptured}," +
            "systemApps=${state.systemAppsCaptured}," +
            "packages=${state.packageBaselinesCaptured}"

    private companion object {
        const val FIXTURE_DEVICE_ID = "94949494-9494-9494-9494-949494949494"
        const val FIXTURE_POLICY_KEY_ID = "waydroid-e2e-policy"
        const val FIXTURE_FRP_ACCOUNT = "waydroid-parent@example.invalid"
    }
}
