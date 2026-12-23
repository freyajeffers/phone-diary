package com.jeffers.phonediary.screens

import com.jeffers.phonediary.admin.ZeroTouchKeys
import com.jeffers.phonediary.data.PairingCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

// What a scanned or pasted square becomes on the setup screen.
//
// The screen understands two kinds of square: its own pairing link (or a bare code) and
// the zero-touch provisioning square a parent generates for Device Owner setup. The second
// is a JSON document whose outer keys are Android's own `PROVISIONING_*` extras, and whose
// admin extras bundle is where a pairing code can travel. Only the code is taken from it:
// the download URL, the signer checksum and the rest of the bundle are the setup wizard's
// business, and a screen that acted on any of them would be trusting a document it merely
// photographed.
//
// Kept out of OnboardingScreen.kt on purpose -- that file is at Detekt's function budget
// -- and kept pure, so the rules are a JVM test rather than a story about a phone camera.

/** What a scanned square turned out to be, as far as the setup screen can use it. */
sealed interface ZeroTouchRead {
    /** A square that is this app's, carrying one usable pairing code. */
    data class Code(
        val code: String,
    ) : ZeroTouchRead

    /** A provisioning square this screen will not use, with the sentence to show. */
    data class Refused(
        val sentence: String,
    ) : ZeroTouchRead

    /** Not a provisioning square: the screen's ordinary link/code reading applies. */
    data object NotZeroTouch : ZeroTouchRead
}

/**
 * The setup screen's reading of a zero-touch provisioning square.
 *
 * A zero-touch square is the Enterprise provisioning document: a JSON object of
 * `android.app.extra.PROVISIONING_*` keys naming the Device Owner component, where to
 * download it, which certificate to check, and -- nested under [ZeroTouchKeys.EXTRAS] --
 * the admin extras bundle this app's own provisioning path parses.
 *
 * Three rules:
 *
 * - **The component must be this app's.** A square naming another package is a square for
 *   another product, and following it would set somebody else's app up as the owner.
 * - **The code is the only thing read.** The download location and the signer checksum are
 *   deliberately not looked at: this screen pairs, it does not provision, and a code taken
 *   out of a square then goes through exactly the validation a typed one does
 *   ([PairingCode.toSendable]).
 * - **A refusal says nothing about the square's contents.** A provisioning document can
 *   embed credentials (its extras bundle already carries a provisioning token), so every
 *   sentence below is fixed text and no field value is ever quoted, logged or returned.
 */
object PairingScan {
    /** `DevicePolicyManager.EXTRA_PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME`, spelled out. */
    const val COMPONENT = "android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME"

    /** The package a square must name. `PairingScanTest` holds it to the built one. */
    const val PACKAGE = "com.jeffers.phonediary"

    /** Every key of the provisioning envelope starts with this. */
    private const val PROVISIONING_PREFIX = "android.app.extra.PROVISIONING_"

    /**
     * Keys inside the extras bundle that can carry a pairing code, most specific first:
     * `pairing_code` is the documented one, the others are names the same value has had.
     */
    private val CODE_KEYS = listOf("pairing_code", "pairingCode", "code")

    /** Keys that may hold a link carrying the code rather than the code itself. */
    private val LINK_KEYS = listOf("pairing_url", "pair_url", "server_url")

    /**
     * A QR square holds a few kilobytes at most; anything far past that is not a square
     * the camera could have read, and parsing it would spend JSON on a document this
     * screen refuses anyway.
     */
    private const val MAX_SQUARE_CHARS = 8_000

    /** Reads [scanned], taking nothing from it but the pairing code. */
    fun read(scanned: String): ZeroTouchRead {
        val document = provisioningDocument(scanned) ?: return ZeroTouchRead.NotZeroTouch
        val component = document.stringAt(COMPONENT)
        if (component == null) {
            return ZeroTouchRead.Refused(
                "That square doesn't say which app it sets up. " +
                    "Ask the parent for a Phone Diary pairing code.",
            )
        }
        if (component.substringBefore('/') != PACKAGE) {
            return ZeroTouchRead.Refused(
                "That square sets up a different app, not Phone Diary. " +
                    "Ask the parent for a Phone Diary pairing code.",
            )
        }
        return when (val found = codeIn(document)) {
            is CodeRead.Found -> ZeroTouchRead.Code(found.code)
            CodeRead.Invalid ->
                ZeroTouchRead.Refused(
                    "That square's pairing code is not one this phone can use. " +
                        "Ask the parent to show a new code.",
                )
            CodeRead.Absent ->
                ZeroTouchRead.Refused(
                    "That square is a Phone Diary setup code, but it carries no pairing code. " +
                        "Ask the parent for a pairing code, or set the phone up from the setup wizard.",
                )
        }
    }

    /**
     * [scanned] as a provisioning document, or null when it is not one.
     *
     * A JSON object counts as one only when at least one of its keys is Android's: a
     * square of somebody else's JSON is not this screen's document, and the ordinary
     * reading of a scanned code stays available to it.
     */
    private fun provisioningDocument(scanned: String): JsonObject? {
        val text = scanned.trim()
        if (!text.startsWith("{") || text.length > MAX_SQUARE_CHARS) return null
        val document = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return null
        return document.takeIf { square -> square.keys.any { key -> key.startsWith(PROVISIONING_PREFIX) } }
    }

    /**
     * The one pairing code the document carries, from its admin extras bundle (an object,
     * or a string holding one) or from a server URL that names it as a parameter.
     */
    private fun codeIn(document: JsonObject): CodeRead {
        val extras = extrasOf(document)
        val fromExtras = extras?.let(::codeInExtras) ?: CodeRead.Absent
        if (fromExtras != CodeRead.Absent) return fromExtras
        return LINK_KEYS
            .mapNotNull { key -> extras?.stringAt(key) ?: document.stringAt(key) }
            .firstNotNullOfOrNull(PairingCode::fromUri)
            ?.let(CodeRead::Found)
            ?: CodeRead.Absent
    }

    /**
     * The admin extras bundle: an object in the document, or a string holding one.
     *
     * Android flattens the nested object into a `PersistableBundle` before the DPC sees
     * it, but a generator that wrote the bundle as an escaped string produces the same
     * thing on the wire, so both are read rather than one being silently dropped.
     */
    private fun extrasOf(document: JsonObject): JsonObject? {
        val element = document[ZeroTouchKeys.EXTRAS] ?: return null
        if (element is JsonObject) return element
        val text = (element as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        return runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
    }

    /** The code the extras bundle itself carries, if it carries one. */
    private fun codeInExtras(extras: JsonObject): CodeRead {
        val values = CODE_KEYS.mapNotNull { key -> extras.stringAt(key) }
        values.firstNotNullOfOrNull(PairingCode::toSendable)?.let { return CodeRead.Found(it) }
        return if (values.isEmpty()) CodeRead.Absent else CodeRead.Invalid
    }

    /** A string value, trimmed; null for an absent key, a non-string, or an empty value. */
    private fun JsonObject.stringAt(key: String): String? =
        (this[key] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?.trim()
            ?.ifEmpty { null }
}

/** What the extras bundle said about a pairing code. */
private sealed interface CodeRead {
    data class Found(
        val code: String,
    ) : CodeRead

    data object Invalid : CodeRead

    data object Absent : CodeRead
}

/**
 * What the code field becomes after a square is scanned, or after a paste.
 *
 * [code] is null when the square was refused, so whatever the person had already typed
 * stays where it was; [refusal] is the sentence to show under the field, and is empty
 * whenever there is nothing to correct.
 */
data class ScannedField(
    val code: String?,
    val recoveryTab: Boolean,
    val refusal: String = "",
)

/**
 * The one place scanned text is turned into field state.
 *
 * A provisioning square is read by [PairingScan] and can only ever put its pairing code in
 * the field -- never the square's text -- and always on the Pair tab, because a
 * provisioning square is not a recovery code. Anything else keeps the reading the screen
 * already had: a pairing link is unpacked to its code and put on Pair, a bare code is
 * carved out of whatever was scanned, and the tab is left as the person chose it.
 */
fun scannedField(
    scanned: String,
    recoveryTab: Boolean,
    maxChars: Int,
): ScannedField =
    when (val read = PairingScan.read(scanned)) {
        is ZeroTouchRead.Code -> ScannedField(code = read.code, recoveryTab = false)
        is ZeroTouchRead.Refused ->
            ScannedField(code = null, recoveryTab = recoveryTab, refusal = read.sentence)
        ZeroTouchRead.NotZeroTouch -> {
            val fromLink = PairingCode.fromUri(scanned)
            ScannedField(
                code = (fromLink ?: PairingCode.stripToCode(scanned)).trim().take(maxChars),
                recoveryTab = if (fromLink != null) false else recoveryTab,
            )
        }
    }

/**
 * The field's next value after an edit: a paste is read like a scan, a keystroke is not.
 *
 * Stripping a pasted message down to the code is a paste-time affordance, not something to
 * do on every keystroke: carving each character as it arrived turned "transfer the files"
 * into "TRANSFER" and then "TRANSFERhe files". Only a jump of more than one character is a
 * paste, and a paste can be a whole zero-touch square, whose refusal has to be said rather
 * than left as a long line in the field.
 */
fun fieldAfterEdit(
    typed: String,
    previous: String,
    recoveryTab: Boolean,
    maxChars: Int,
): ScannedField {
    if (typed.length > previous.length + 1) return scannedField(typed, recoveryTab, maxChars)
    return ScannedField(code = typed.take(maxChars), recoveryTab = recoveryTab)
}
