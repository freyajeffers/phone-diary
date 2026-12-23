package com.jeffers.phonediary.screens

import com.jeffers.phonediary.data.PairingCode
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private fun usable(scanned: String): ScanReading.Usable {
        val reading = readScannedCode(scanned)
        assertTrue("expected a usable code from \"$scanned\", got $reading", reading is ScanReading.Usable)
        return reading as ScanReading.Usable
    }

    // ------------------------------------------------------------- reading a square

    @Test
    fun `a pairing QR is read as the code inside its link, on the Pair tab`() {
        val reading = usable("phonediary://pair?code=ABCD2345")

        assertEquals("ABCD2345", reading.code)
        assertEquals("a pairing link is never a recovery code", false, reading.tab)
        assertFalse(reading.recoveryOnly)
    }

    @Test
    fun `a recovery QR is read as its bare code, keeping the chosen tab`() {
        val reading = usable("ABCD-2345")

        assertEquals("ABCD2345", reading.code)
        assertEquals("an eight-symbol code cannot say which flow it is; the tab decides", null, reading.tab)
        assertFalse(reading.recoveryOnly)
    }

    @Test
    fun `a legacy hex recovery code goes straight to recovery`() {
        val reading = usable("0123456789ABCDEF0123")

        assertEquals("a hex token can never be a pairing code", true, reading.tab)
        assertTrue(reading.recoveryOnly)
    }

    @Test
    fun `a square with no code is refused with a sentence and nothing else`() {
        val reading = readScannedCode("https://example.com/hello")

        assertTrue(reading is ScanReading.Refused)
        assertTrue(
            "the refusal must say something to do",
            (reading as ScanReading.Refused).message.isNotEmpty(),
        )
    }

    @Test
    fun `a malformed code is refused with the field's own diagnosis`() {
        val reading = readScannedCode("ABCD0O45")

        val sentence = PairingCode.diagnose("ABCD0O45").sentence
        assertEquals(
            "a refusal names the character, exactly as the typed field would",
            ScanReading.Refused(sentence),
            reading,
        )
    }

    @Test
    fun `a zero-touch square yields its code and a refusal is never spent`() {
        // A provisioning square is read by PairingScan: the component decides whether the
        // square is this app's, and only the pairing code is ever taken out of it.
        val zeroTouch =
            """{"android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME":"com.jeffers.phonediary/.admin.PhoneDiaryAdmin","android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE":{"pairing_code":"ABCD2345"}}"""
        assertEquals(
            "a zero-touch square is spent through the ordinary submission",
            ScanReading.Usable("ABCD2345", tab = false),
            readScannedCode(zeroTouch),
        )

        val otherApp =
            """{"android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME":"com.example.other/.Admin","android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE":{"pairing_code":"ABCD2345"}}"""
        assertTrue(
            "a square for another app is refused",
            readScannedCode(otherApp) is ScanReading.Refused,
        )
        assertFalse(
            "and its pairing secret must not reach the field",
            (readScannedCode(otherApp) as ScanReading.Refused).message.contains("ABCD2345"),
        )
    }

    // ------------------------------------------------------------- consuming a scan

    @Test
    fun `a scanned valid code is handed to the submit function exactly once`() {
        val submitted = mutableListOf<ScanReading.Usable>()
        val consumer = ScanConsumer(attemptInFlight = { false }, onAccepted = { submitted += it })

        consumer.consume("phonediary://pair?code=ABCD2345")

        assertEquals("one square is one submission", 1, submitted.size)
        assertEquals("ABCD2345", submitted.single().code)
        // The same function the Continue button's path uses, with the same reading.
        assertEquals(readScannedCode("phonediary://pair?code=ABCD2345"), submitted.single())
        consumer.consume("not a code at all")
        assertEquals("a refused square submits nothing", 1, submitted.size)
    }

    @Test
    fun `a scan while an attempt is in flight is ignored`() {
        var inFlight = true
        val submitted = mutableListOf<ScanReading.Usable>()
        var refused = ""
        val consumer =
            ScanConsumer(
                attemptInFlight = { inFlight },
                onAccepted = { submitted += it },
                onRefused = { refused = it },
            )

        consumer.consume("phonediary://pair?code=ABCD2345")
        consumer.consume("garbage")

        assertTrue("nothing is submitted while one attempt runs", submitted.isEmpty())
        assertEquals("and a race is not an error the person caused", "", refused)

        inFlight = false
        consumer.consume("phonediary://pair?code=ABCD2345")
        assertEquals("after it finishes the next scan goes through", 1, submitted.size)
    }

    @Test
    fun `a code that was already tried is not submitted again`() {
        val session = ScanSession()
        val submitted = mutableListOf<ScanReading.Usable>()
        val consumer =
            ScanConsumer(
                attemptInFlight = { false },
                alreadyTried = session::alreadyTried,
                onAccepted = { reading ->
                    session.markTried(reading.code)
                    submitted += reading
                },
            )

        consumer.consume("phonediary://pair?code=ABCD2345")
        // The sheet reopens with the square still in front of the camera.
        consumer.consume("phonediary://pair?code=ABCD2345")

        assertEquals("a single-use code is spent once", 1, submitted.size)
        assertTrue("a different square is still read", !session.alreadyTried("EFGH2345"))
    }

    @Test
    fun `an invalid QR shows an error and does not spend the code`() {
        val submitted = mutableListOf<ScanReading.Usable>()
        var refused = ""
        val consumer =
            ScanConsumer(
                attemptInFlight = { false },
                onAccepted = { submitted += it },
                onRefused = { refused = it },
            )

        consumer.consume("ABCD0O45")

        assertTrue("the refusal is shown", refused.isNotEmpty())
        assertTrue("and nothing was submitted with it", submitted.isEmpty())
    }

    @Test
    fun `the session keeps the refusal until a good square clears it`() {
        val session = ScanSession()

        session.refuse("That code is not complete yet.")
        assertEquals("That code is not complete yet.", session.error)

        session.clearError()
        assertEquals("", session.error)
    }

    // ------------------------------------------------------------------- the wiring

    @Test
    fun `the scanner and Continue start the attempt through the same function`() {
        val actions = mainSource("java/com/jeffers/phonediary/screens/PairingActions.kt")
        val scan = mainSource("java/com/jeffers/phonediary/screens/PairingScan.kt")

        val button = functionBody(actions, "internal fun PairingActions(")
        assertTrue(
            "Continue must use the shared entry point",
            button.contains("startPairing(context, toSend, consented, recoveryMode, run, onState, onPaired)"),
        )
        assertFalse(
            "and must not keep a second copy of the submission",
            button.contains("submitCode("),
        )
        val scanner = functionBody(scan, "internal fun PairingScanner(")
        assertTrue(
            "the scanner must use the same entry point",
            scanner.contains("startPairing("),
        )
        assertFalse(
            "and never call the submission itself",
            scanner.contains("submitCode("),
        )
    }

    @Test
    fun `one attempt at a time is the holder's rule, not the scanner's memory`() {
        val actions = mainSource("java/com/jeffers/phonediary/screens/PairingActions.kt")
        val submit = functionBody(actions, "internal fun startPairing(")

        assertTrue(
            "startPairing refuses a second attempt while one is in flight",
            submit.contains("if (run.active != null) return false"),
        )
        assertTrue(
            "and the race is settled by the holder's own start",
            submit.contains("run.start("),
        )
    }

    @Test
    fun `the scanner sheet closes on a consumed square and stays open on a refusal`() {
        val scan = mainSource("java/com/jeffers/phonediary/screens/PairingScan.kt")
        val scanner = functionBody(scan, "internal fun PairingScanner(")

        assertTrue(
            "an accepted square closes the sheet",
            scanner.contains("onClose()"),
        )
        assertTrue(
            "a refused one keeps the camera up with its sentence",
            scanner.contains("onRefused = session::refuse"),
        )
        assertTrue(
            "and the sheet draws that sentence",
            scanner.contains("error = session.error"),
        )
    }

    @Test
    fun `the scanner cannot spend a code before the consent tick`() {
        val scan = mainSource("java/com/jeffers/phonediary/screens/PairingScan.kt")
        val scanner = functionBody(scan, "internal fun PairingScanner(")

        assertTrue(
            "the consent tick and a configured backend gate the submission",
            scanner.contains("if (consented && configured)"),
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
