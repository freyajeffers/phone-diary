package com.jeffers.phonediary.screens

import com.jeffers.phonediary.data.PairingCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A zero-touch provisioning square on the pairing screen.
 *
 * The fixture `zero-touch-pairing-qr.json` is a real square: the version-20 provisioning
 * document `portal/test/qr-reference.json` encodes (Android's own `PROVISIONING_*` keys
 * around the five-key admin bundle), with the pairing code added to that bundle the way a
 * generator that has one would write it. What is pinned here is that the code is the only
 * thing the screen takes out of it.
 */
class PairingScanTest {
    private val fixture: JsonObject =
        Json
            .parseToJsonElement(
                requireNotNull(javaClass.getResourceAsStream("/zero-touch-pairing-qr.json")) {
                    "zero-touch-pairing-qr.json is missing from src/test/resources"
                }.bufferedReader().readText(),
            ).jsonObject

    private val fixtureText: String = fixture.toString()

    /** The admin extras bundle, as the square writes it. */
    private fun JsonObject.extras(): JsonObject = getValue(EXTRAS_KEY).jsonObject

    /** The code as the square writes it, grouped the way the parent's screen shows it. */
    private val writtenCode: String =
        fixture
            .extras()
            .getValue("pairing_code")
            .jsonPrimitive
            .content

    /** The same code after the validation a typed one gets: separators folded away. */
    private val pairingCode: String = PairingCode.normalize(writtenCode)

    @Test
    fun `a real zero-touch square yields exactly the pairing code`() {
        val read = PairingScan.read(fixtureText)

        assertEquals(ZeroTouchRead.Code(pairingCode), read)
        // Exactly the code: not the code with the square around it, not a carved fragment.
        // The square writes it grouped (K7M2-9QX4); the field holds the sendable form.
        assertEquals("K7M29QX4", (read as ZeroTouchRead.Code).code)
        assertEquals(writtenCode, PairingCode.format(read.code))
    }

    @Test
    fun `a square for another component is refused and names it`() {
        val other = document(component = "com.example.other/.Admin")

        val read = PairingScan.read(other)

        val refused = read as? ZeroTouchRead.Refused
        assertTrue("expected a refusal, got $read", refused != null)
        assertTrue(
            "the sentence must say the square is for a different app: ${refused?.sentence}",
            refused?.sentence?.contains("different app") == true,
        )
    }

    @Test
    fun `a square with no pairing code is refused and says so`() {
        val withoutCode =
            document(extras = extras().filterKeys { it != "pairing_code" })

        val read = PairingScan.read(withoutCode)

        val refused = read as? ZeroTouchRead.Refused
        assertTrue("expected a refusal, got $read", refused != null)
        assertTrue(
            "the sentence must say no pairing code came with it: ${refused?.sentence}",
            refused?.sentence?.contains("no pairing code") == true,
        )
    }

    @Test
    fun `a square with a malformed code is refused rather than sent`() {
        // I and O never appear in a code: this is the near-miss a misread square gives.
        val read = PairingScan.read(document(extras = extras() + ("pairing_code" to "K7M2-9QXI")))

        assertTrue("expected a refusal, got $read", read is ZeroTouchRead.Refused)
    }

    @Test
    fun `nothing from the square other than the code reaches the field`() {
        val field = scannedField(fixtureText, recoveryTab = true, maxChars = 200)

        assertEquals(pairingCode, field.code)
        // A provisioning square is never a recovery code, so the tab is Pair.
        assertEquals(false, field.recoveryTab)
        assertEquals("", field.refusal)
        // The one thing the field holds is the code; the token, the download URL and the
        // checksum in the same document are nowhere in it.
        val code = requireNotNull(field.code)
        assertEquals(code, PairingCode.toSendable(code))
        // And the code the button sends is the field's own: `sendable` is
        // `PairingCode.diagnose(code).code`, so this pins the value that reaches the request.
        assertEquals(code, PairingCode.diagnose(code).code)
        val bundle = fixture.extras()
        for (secret in listOf("token", "supabase_url", "portal_url")) {
            val value = bundle.getValue(secret).jsonPrimitive.content
            assertTrue("$secret leaked into the field", !code.contains(value))
        }
        assertTrue(
            "the download URL leaked into the field",
            !code.contains(fixture.getValue("android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION").jsonPrimitive.content),
        )
    }

    @Test
    fun `a refusal leaves the field alone and carries no part of the square`() {
        val square = document(component = "com.example.other/.Admin")
        val field = scannedField(square, recoveryTab = false, maxChars = 200)

        assertEquals("the field keeps whatever was there", null, field.code)
        val sentence = requireNotNull(field.refusal)
        assertTrue(sentence.isNotEmpty())
        // The refusal is fixed text: no value from the document appears in it.
        for (value in documentValues(square)) {
            assertTrue("the refusal quoted ${value.take(12)}...", !sentence.contains(value))
        }
    }

    @Test
    fun `an ordinary pairing link and a bare code still read as before`() {
        val link = scannedField("phonediary://pair?code=ABCD2345&from=sms", recoveryTab = true, maxChars = 200)
        assertEquals("ABCD2345", link.code)
        assertEquals("a link is always a pairing code, so the tab goes back to Pair", false, link.recoveryTab)

        val bare = scannedField("Hi, here is the code: EFGH-6789 thanks!", recoveryTab = true, maxChars = 200)
        assertEquals("EFGH6789", bare.code)
        assertEquals("a bare code leaves the chosen tab alone", true, bare.recoveryTab)

        val recoveryHex = scannedField("0123456789abcdef0123", recoveryTab = true, maxChars = 200)
        assertEquals("0123456789abcdef0123", recoveryHex.code)
        assertEquals(true, recoveryHex.recoveryTab)
    }

    @Test
    fun `json that is not a provisioning square is read as an ordinary code`() {
        // Somebody else's JSON object is not this screen's document: it must not be
        // refused as a broken square, it falls through to the ordinary reading.
        val read = PairingScan.read("""{"hello":"ABCD2345"}""")

        assertEquals(ZeroTouchRead.NotZeroTouch, read)
    }

    @Test
    fun `a bundle written as a string is read the same way`() {
        // Android flattens the nested object into a PersistableBundle, but a generator
        // that wrote it as an escaped string produces the same document on the wire.
        val asString =
            buildJsonObject {
                put(COMPONENT_KEY, PairingScan.PACKAGE + "/.admin.PhoneDiaryAdmin")
                put(EXTRAS_KEY, buildJsonObject { extras().forEach { (name, text) -> put(name, text) } }.toString())
            }.toString()

        assertEquals(ZeroTouchRead.Code(pairingCode), PairingScan.read(asString))
    }

    @Test
    fun `the component the square must name is this app's`() {
        assertEquals("com.jeffers.phonediary", PairingScan.PACKAGE)
        assertEquals("android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME", COMPONENT_KEY)
        // The real square names it with the admin receiver's short class name.
        assertEquals(
            "com.jeffers.phonediary/.admin.PhoneDiaryAdmin",
            fixture.getValue(COMPONENT_KEY).jsonPrimitive.content,
        )
    }

    // ------------------------------------------------------------ building documents

    private fun extras(): Map<String, String> = fixture.extras().mapValues { (_, value) -> value.jsonPrimitive.content }

    /** The real document with one field replaced, everything else as scanned. */
    private fun document(
        component: String = fixture.getValue(COMPONENT_KEY).jsonPrimitive.content,
        extras: Map<String, String> = extras(),
    ): String =
        buildJsonObject {
            fixture.forEach { (key, value) ->
                when (key) {
                    COMPONENT_KEY -> put(key, component)
                    EXTRAS_KEY ->
                        put(
                            key,
                            buildJsonObject { extras.forEach { (name, text) -> put(name, text) } },
                        )
                    else -> put(key, value)
                }
            }
        }.toString()

    /** Every string value in [text]'s document, for "the refusal quotes nothing". */
    private fun documentValues(text: String): List<String> {
        val document = Json.parseToJsonElement(text).jsonObject
        val extras = document.getValue(EXTRAS_KEY).jsonObject
        return (document.values + extras.values).mapNotNull { value ->
            runCatching { value.jsonPrimitive.content }.getOrNull()
        }
    }

    private companion object {
        const val COMPONENT_KEY = "android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME"
        const val EXTRAS_KEY = "android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE"
    }
}
