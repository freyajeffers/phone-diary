package com.jeffers.phonediary.device

import android.content.Context
import android.os.Build
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

/** One manufacturer's battery-survival instructions, in the words a parent follows. */
@Serializable
data class OemBatteryAdvice(
    val label: String,
    val steps: List<String>,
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
