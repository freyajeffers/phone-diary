package com.jeffers.phonediary.device

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.UserManager
import androidx.compose.ui.unit.dp
import com.jeffers.phonediary.ui.PdWindowSizeClass
import com.jeffers.phonediary.ui.pdWindowSizeClass

/**
 * What this *kind* of device is, as opposed to what this phone can collect.
 *
 * [CapabilityReporter] answers "did the child grant location"; this answers "is there a
 * SIM at all". The two are reported separately because they are fixed differently: a
 * permission is a switch the child can find in Settings, while a tablet with no telephony
 * hardware has no switch to find and a parent who sees a silent SMS row would be hunting a
 * setting that does not exist.
 *
 * Everything here is a claim by the phone about itself, bounded and non-identifying:
 * a form factor, whether a SIM exists, whether there is a hinge, how many people can sign
 * in, and what backs the Keystore. None of it names a person or a device.
 *
 * The classification is split from the reading so the decision can be tested without a
 * device: [describe] takes primitives, [read] asks Android for them. That split is the
 * whole reason this file compiles on the JVM.
 */
data class DeviceCapabilities(
    val formFactor: FormFactor,
    val telephony: Telephony,
    val foldable: Boolean,
    val freeformWindows: Boolean,
    val multiUser: MultiUserPosture,
    val attestation: AttestationPosture,
    /** The window this app is drawing in, not the panel: split screen is a smaller window. */
    val windowWidthDp: Int,
) {
    /**
     * The width bucket the *window* is in, in the same vocabulary the Compose frame uses.
     *
     * Shared on purpose: two spellings of "expanded" — one for the UI and one for the
     * server — is how a portal ends up describing a layout the phone is not drawing.
     */
    val windowSizeClass: PdWindowSizeClass = pdWindowSizeClass(windowWidthDp.dp)

    /** The wire shape. Every value comes from a closed vocabulary, so the portal can render it. */
    fun asInfo(): Map<String, String> =
        buildMap {
            put("form_factor", formFactor.wireValue)
            put("window_size_class", windowSizeClass.wireValue())
            put("telephony_capabilities", telephony.wireValue)
            put("fold_capable", foldable.toString())
            put("freeform_windows", freeformWindows.toString())
            put("multi_user_posture", multiUser.wireValue)
            put("attestation_posture", attestation.wireValue)
        }

    companion object {
        /**
         * The classification itself: no Android types, so every branch has a test.
         *
         * [smallestWidthDp] rather than the window width decides the form factor, because a
         * tablet in split screen is still a tablet — the hardware did not become a phone
         * when the window narrowed. [windowWidthDp] decides the *layout* bucket for the same
         * reason a foldable needs one: the window is what the content is drawn in.
         */
        fun describe(
            smallestWidthDp: Int,
            windowWidthDp: Int,
            hasTelephony: Boolean,
            hasTelephonyData: Boolean,
            foldable: Boolean,
            freeformWindows: Boolean,
            multiUser: MultiUserPosture,
            attestation: AttestationPosture,
        ): DeviceCapabilities =
            DeviceCapabilities(
                formFactor = formFactorFor(smallestWidthDp, hasTelephony, freeformWindows),
                telephony =
                    when {
                        !hasTelephony -> Telephony.NONE
                        hasTelephonyData -> Telephony.VOICE_SMS_DATA
                        else -> Telephony.VOICE_SMS
                    },
                foldable = foldable,
                freeformWindows = freeformWindows,
                multiUser = multiUser,
                attestation = attestation,
                windowWidthDp = windowWidthDp.coerceAtLeast(0),
            )

        /**
         * A tablet is a device whose smallest usable width is at least 600dp — Android's own
         * definition, and the same 600dp this app's page stops growing at. A window smaller
         * than that on a large panel is a split screen, not a phone.
         *
         * A Wi-Fi-only device with no SIM and a phone-shaped panel is still a phone: the
         * screen is what makes it a tablet, and calling every SIM-less handset a tablet
         * would put "tablet" beside a phone in the portal.
         */
        fun formFactorFor(
            smallestWidthDp: Int,
            hasTelephony: Boolean,
            freeformWindows: Boolean,
        ): FormFactor =
            when {
                smallestWidthDp <= 0 -> FormFactor.UNKNOWN
                smallestWidthDp >= 600 -> FormFactor.TABLET
                freeformWindows && !hasTelephony -> FormFactor.DESKTOP
                else -> FormFactor.PHONE
            }

        /**
         * Reads this device. Never throws: a capability read is not worth failing a sync over,
         * and every field has a value that says "the phone does not know" rather than a
         * guessed default.
         */
        fun read(context: Context): DeviceCapabilities {
            val packageManager = context.packageManager
            val configuration = context.resources.configuration
            val metrics = context.resources.displayMetrics
            val widthDp = if (metrics.density > 0f) (metrics.widthPixels / metrics.density).toInt() else 0

            return describe(
                smallestWidthDp = configuration.smallestScreenWidthDp,
                windowWidthDp = widthDp,
                hasTelephony = hasFeature(packageManager, PackageManager.FEATURE_TELEPHONY),
                hasTelephonyData = hasFeature(packageManager, PackageManager.FEATURE_TELEPHONY_DATA),
                foldable = hasHinge(packageManager),
                freeformWindows = hasFeature(packageManager, PackageManager.FEATURE_FREEFORM_WINDOW_MANAGEMENT),
                multiUser = multiUserPosture(context),
                attestation = attestationPosture(packageManager),
            )
        }

        private fun multiUserPosture(context: Context): MultiUserPosture =
            runCatching {
                val users =
                    context.getSystemService(Context.USER_SERVICE) as? UserManager
                        ?: return@runCatching MultiUserPosture.UNKNOWN
                when {
                    // Static on the platform: whether the build can hold more than one
                    // account at all, not whether this user has any.
                    !UserManager.supportsMultipleUsers() -> MultiUserPosture.SINGLE_USER
                    users.isManagedProfile -> MultiUserPosture.MANAGED_PROFILE
                    users.isSystemUser -> MultiUserPosture.PRIMARY_OF_MANY
                    else -> MultiUserPosture.SECONDARY_USER
                }
            }.getOrDefault(MultiUserPosture.UNKNOWN)

        /**
         * What backs the Keystore, as a claim the server can compare against the attestation
         * it actually verifies ([DeviceCapabilities.asInfo] never replaces
         * `devices.attestation_level`, which is the verdict, not the claim).
         *
         * The virtual check comes first because an emulator on a host with a TEE-less
         * Keystore reports neither StrongBox nor a real TEE, and "tee" there would be a
         * flattering word for a software storefront. The heuristics below only ever *lower*
         * the claim: a marker nobody matches is a real device.
         */
        private fun attestationPosture(packageManager: PackageManager): AttestationPosture =
            runCatching {
                val strongBox = hasFeature(packageManager, PackageManager.FEATURE_STRONGBOX_KEYSTORE)
                when {
                    isVirtual() -> AttestationPosture.VIRTUAL
                    strongBox -> AttestationPosture.STRONGBOX
                    else -> AttestationPosture.TEE
                }
            }.getOrDefault(AttestationPosture.UNKNOWN)

        /**
         * Whether this is an emulator or a container image rather than a handset.
         *
         * Waydroid — the only Android this host can run — presents itself this way, and a
         * software-attested device must not be mistaken for one with a security chip.
         */
        fun isVirtual(
            fingerprint: String = Build.FINGERPRINT.orEmpty(),
            hardware: String = Build.HARDWARE.orEmpty(),
            product: String = Build.PRODUCT.orEmpty(),
            model: String = Build.MODEL.orEmpty(),
            manufacturer: String = Build.MANUFACTURER.orEmpty(),
        ): Boolean {
            val haystack = "$fingerprint $hardware $product $model $manufacturer".lowercase()
            return VIRTUAL_MARKERS.any { it in haystack }
        }

        private fun hasHinge(packageManager: PackageManager): Boolean =
            hasFeature(packageManager, PackageManager.FEATURE_SENSOR_HINGE_ANGLE) ||
                hasFeature(packageManager, HINGE_FEATURE)

        private fun hasFeature(
            packageManager: PackageManager,
            feature: String,
        ): Boolean = runCatching { packageManager.hasSystemFeature(feature) }.getOrDefault(false)

        /**
         * `android.hardware.sensor.hinge`, the constant Android added after
         * `FEATURE_SENSOR_HINGE_ANGLE`; spelled out because the field is newer than the
         * compile target this module is pinned to on some builds.
         */
        private const val HINGE_FEATURE = "android.hardware.sensor.hinge"

        private val VIRTUAL_MARKERS =
            listOf("generic", "emulator", "sdk_gphone", "waydroid", "ranchu", "goldfish", "qemu", "vbox")
    }
}

/** What shape of device this is. */
enum class FormFactor(
    val wireValue: String,
) {
    PHONE("phone"),
    TABLET("tablet"),
    DESKTOP("desktop"),
    UNKNOWN("unknown"),
}

/**
 * Whether this device can place a call at all.
 *
 * [VOICE_SMS_DATA] exists because the portal says different things about a Wi-Fi tablet and
 * a phone whose SIM is in a drawer: the first has no controls to offer, the second has
 * controls that do nothing until a SIM is inserted.
 */
enum class Telephony(
    val wireValue: String,
) {
    NONE("none"),
    VOICE_SMS("voice_sms"),
    VOICE_SMS_DATA("voice_sms_data"),
}

/**
 * How many people share this installation — the fact that decides whether a limit covers
 * everyone or only the person holding the phone.
 *
 * A Device Owner's policy applies to the user it was provisioned on. On a shared tablet a
 * second profile is outside it, which is a coverage gap the portal has to be able to name
 * rather than a bug the guard can fix.
 *
 * A secondary user is reported as a secondary user and not as "affiliated" or not:
 * affiliation is a device-owner arrangement the public API does not expose, and guessing
 * it would turn a caution into a claim. Both cases need the same warning.
 */
enum class MultiUserPosture(
    val wireValue: String,
) {
    SINGLE_USER("single_user"),
    PRIMARY_OF_MANY("primary_of_many"),
    SECONDARY_USER("secondary_user"),
    MANAGED_PROFILE("managed_profile"),
    UNKNOWN("unknown"),
}

/** What backs the Keystore on this build, as the phone claims it. */
enum class AttestationPosture(
    val wireValue: String,
) {
    STRONGBOX("strongbox"),
    TEE("tee"),
    VIRTUAL("virtual"),
    UNKNOWN("unknown"),
}

/** The wire spelling of a width bucket, agreeing with the dashboard's own ids. */
fun PdWindowSizeClass.wireValue(): String =
    when (this) {
        PdWindowSizeClass.COMPACT -> "compact"
        PdWindowSizeClass.MEDIUM -> "medium"
        PdWindowSizeClass.EXPANDED -> "expanded"
        PdWindowSizeClass.LARGE -> "large"
        PdWindowSizeClass.EXTRA_LARGE -> "extra_large"
    }
