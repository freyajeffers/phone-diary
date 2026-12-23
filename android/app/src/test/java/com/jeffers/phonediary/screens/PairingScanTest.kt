package com.jeffers.phonediary.screens

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.data.PairingCode
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The setup screen's QR scanner: a good square is consumed like a Continue tap, exactly
 * once, and a bad one is refused without being spent.
 *
 * Two halves, the same shape as [RePairCancelContractTest]: the decisions as plain Kotlin
 * ([readScannedCode], [ScanConsumer], [ScanSession] -- the code is parsed by the same
 * [com.jeffers.phonediary.data.PairingCode] the field uses), and the wiring as source
 * contracts, because the Compose sheet cannot run here.
 *
 * What the submission itself does is pinned in [PairingSubmissionTest], where a local
 * HTTP server stands in for the backend and the real [startPairing] spends the code.
 */
@RunWith(RobolectricTestRunner::class)
class PairingScanTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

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
    fun `a managed-phone setup square is refused rather than spent`() {
        val reading = readScannedCode("""{"android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE":{"pairing_code":"ABCD2345"}}""")

        assertTrue("a provisioning square has its own flow", reading is ScanReading.Refused)
        assertFalse(
            "and its pairing secret must not reach the field",
            readScannedCode("""{"pairing_code":"ABCD2345"}""") is ScanReading.Usable,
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
}
