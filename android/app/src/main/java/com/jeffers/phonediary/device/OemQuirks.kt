package com.jeffers.phonediary.device

import android.content.Context
import android.os.Build
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

/**
 * The manufacturer's own battery page, as a component the bench can try to open.
 *
 * Data, not behaviour: One UI and HyperOS move these activities between releases, so the app
 * keeps using the platform's own dialog and list (see `BatteryOptimization.requestAction`)
 * and this entry exists for the cross-OEM bench, which reports UNKNOWN when the component
 * does not resolve on the image in front of it rather than failing a phone over a rename.
 */
@Serializable
data class OemBatteryPage(
    val label: String,
    val component: String = "",
)

/**
 * One vendor fact the bench re-checks.
 *
 * [kind] is either `package_state` — [packageName] must stay installed, visible and enabled
 * on that image — or `note`, a fact no `adb` read can observe (MIUI's Autostart toggle, a
 * settings page's wording). The bench asserts the first kind and prints the second, so a
 * note is never mistaken for a passing check.
 */
@Serializable
data class OemQuirk(
    val id: String,
    val kind: String,
    val note: String,
    @SerialName("package") val packageName: String = "",
) {
    val asserted: Boolean get() = kind == KIND_PACKAGE_STATE

    companion object {
        const val KIND_PACKAGE_STATE = "package_state"
        const val KIND_NOTE = "note"
    }
}

/**
 * One manufacturer's battery-survival instructions, in the words a parent follows, plus the
 * machine-readable half of the same entry.
 *
 * The bench in `tools/test-device-owner-hil.sh` reads this file directly (it has no APK to
 * read from on a bench host), and `tools/hil/oem_matrix.py` refuses a catalogue whose vendor
 * keys, package names or quirk ids cannot be used. Keeping both consumers on one file is why
 * a stale catalogue fails a gate instead of shipping.
 */
@Serializable
data class OemBatteryAdvice(
    val label: String,
    val steps: List<String>,
    /** DPM restrictions that close this OEM's secondary-profile/container paths. */
    @SerialName("container_restrictions") val containerRestrictions: List<String> = emptyList(),
    @SerialName("protected_packages") val protectedPackages: List<String> = emptyList(),
    @SerialName("battery_settings") val batterySettings: OemBatteryPage? = null,
    val quirks: List<OemQuirk> = emptyList(),
)

/**
 * The catalogue of manufacturer battery managers, as shipped data.
 *
 * The steps differ per OEM and change between One UI, HyperOS, EMUI and OxygenOS releases,
 * so they are an asset rather than code: a support run can correct the words without a new
 * APK, and the cross-OEM bench (W11-03) can diff the catalogue it tests against the one that
 * shipped. Every value is data — this file decides nothing.
 */
@Serializable
data class OemQuirks(
    val schema: Int,
    val default: OemBatteryAdvice,
    val manufacturers: Map<String, OemBatteryAdvice> = emptyMap(),
) {
    /**
     * The advice for this phone.
     *
     * [manufacturer] is what `Build.MANUFACTURER` reports and is matched case-insensitively;
     * the first word wins so "Samsung Electronics" still finds Samsung. Some images report
     * an unhelpful manufacturer and a real brand, hence [brand].
     */
    fun batteryFor(
        manufacturer: String?,
        brand: String? = null,
    ): OemBatteryAdvice = lookup(manufacturer) ?: lookup(brand) ?: default

    private fun lookup(value: String?): OemBatteryAdvice? {
        val key =
            value
                ?.trim()
                ?.lowercase()
                ?.substringBefore(' ')
                ?.takeIf(String::isNotEmpty)
                ?: return null
        return manufacturers[key]
    }
}

object OemQuirkCatalog {
    const val ASSET_FILE = "oem-quirks.json"

    /** The only schema this build understands. A later one is refused, not partly read. */
    private const val SUPPORTED_SCHEMA = 1

    /**
     * What is drawn when the asset cannot be read at all.
     *
     * A phone that is not exempt still needs a way out, so the fallback is the generic
     * Android path rather than an empty card.
     */
    val FALLBACK =
        OemBatteryAdvice(
            label = "Android",
            steps =
                listOf(
                    "Open Settings, then Apps, then Phone Diary.",
                    "Open Battery and choose Unrestricted, or turn off battery optimisation.",
                ),
        )

    private val json = Json { ignoreUnknownKeys = true }

    /** Null when the text is not a schema-1 catalogue with usable default advice. */
    fun parse(text: String): OemQuirks? {
        val parsed = runCatching { json.decodeFromString<OemQuirks>(text) }.getOrNull()
        return parsed?.takeIf { catalogue ->
            catalogue.schema == SUPPORTED_SCHEMA &&
                catalogue.default.label.isNotBlank() &&
                catalogue.default.steps.isNotEmpty()
        }
    }

    fun load(context: Context): OemQuirks? {
        val catalogue =
            runCatching {
                context.assets
                    .open(ASSET_FILE)
                    .bufferedReader()
                    .use { reader -> parse(reader.readText()) }
            }.getOrNull()
        return catalogue
    }

    /** This phone's advice, or the built-in fallback when the asset is unusable. */
    fun guidance(context: Context): OemBatteryAdvice {
        val advice = load(context)?.batteryFor(Build.MANUFACTURER, Build.BRAND) ?: FALLBACK
        return advice
    }
}
