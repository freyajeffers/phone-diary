package com.jeffers.phonediary.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.data.PairingCode
import com.jeffers.phonediary.data.RecoveryCode
import com.jeffers.phonediary.media.QrScanSheet

// What a scanned square is, and what the setup screen does with it.
//
// The scanner used to be a text field with a camera attached: it filled the code in and the
// person still had to press Continue -- one tap in which a single-use code can go stale, and
// one tap in which a parent can walk away believing setup has started. A scan is now
// consumed the moment it is read, but only by the same submission the button uses
// (startPairing) and only when the square carries a code this phone could actually send.
// The decisions live here, apart from Compose, so they are unit tests rather than a story
// about a phone pointed at a laptop.

/** What one scanned square turned out to be. */
internal sealed interface ScanReading {
    /**
     * A code the setup path can spend.
     *
     * @property code what `submitCode` is given, already normalized.
     * @property tab the tab the code settles by itself -- a pairing link is always Pair, a
     *   legacy hex token is always Recover -- or null to keep the tab the person chose,
     *   because an eight-symbol code cannot say which flow it belongs to.
     * @property recoveryOnly true when pairing cannot spend it, so the attempt goes
     *   straight to recovery instead of trying pairing first.
     */
    data class Usable(
        val code: String,
        val tab: Boolean? = null,
        val recoveryOnly: Boolean = false,
    ) : ScanReading

    /** Not a code this phone can spend. [message] is what the scanner shows instead. */
    data class Refused(
        val message: String,
    ) : ScanReading
}

/**
 * Reads one scanned square exactly the way the typed field reads text.
 *
 * The pairing QR is a `phonediary://pair?code=…` link and the recovery QR is the bare code,
 * so a link is taken apart and a bare code is taken as it is -- through [PairingCode] and
 * [RecoveryCode], the same parsers the field's own diagnosis uses, never a second parser
 * that could accept what the button would refuse.
 *
 * A square that carries no code is refused here rather than filling the field with
 * something unusable: the person is still holding the camera at the parent's screen, and
 * the sentence says what to do about it.
 */
internal fun readScannedCode(scanned: String): ScanReading {
    val text = scanned.trim()
    PairingCode.fromUri(text)?.let { return ScanReading.Usable(it, tab = false) }
    // A provisioning square is a JSON document, and a zero-touch one carries its pairing
    // secret inside it. Spending that secret from here would pair this phone without the
    // provisioning record that attributes it, so the square is refused: the managed-phone
    // setup has its own flow, and the zero-touch card owns teaching this screen to read it.
    if (text.startsWith("{")) {
        return ScanReading.Refused(
            "That looks like a managed-phone setup QR. This screen takes a pairing or recovery code.",
        )
    }
    val recovery = RecoveryCode.toSendable(text)
    if (recovery != null && RecoveryCode.isLegacyOnly(recovery)) {
        return ScanReading.Usable(recovery, tab = true, recoveryOnly = true)
    }
    val code = PairingCode.toSendable(text) ?: recovery
    if (code != null) return ScanReading.Usable(code)
    val why = PairingCode.diagnose(text).sentence
    return ScanReading.Refused(why.ifEmpty { "That QR code does not carry a pairing or recovery code." })
}

/**
 * What the scanner remembers between sheets: the codes it has already tried, and why the
 * last one was refused.
 *
 * A square can be read again: the sheet is re-composed after a failed attempt (with the
 * result), and the square in front of the camera is the one that just failed. Remembering
 * the tried codes is what makes "never retry a spent code" true even then -- the code is
 * ignored, and the error that says why stays on screen until a different square is read.
 *
 * Held by the screen, not by the sheet, because the sheet leaves composition between one
 * attempt and its result.
 */
internal class ScanSession {
    private val tried = mutableSetOf<String>()

    /** The sentence under the camera; empty when there is nothing to say. */
    var error: String by mutableStateOf("")
        private set

    fun alreadyTried(code: String): Boolean = code in tried

    fun markTried(code: String) {
        tried += code
    }

    fun refuse(message: String) {
        error = message
    }

    fun clearError() {
        error = ""
    }
}

/**
 * What a scan does to the setup screen, in one place a test can drive.
 *
 * [attemptInFlight] is the screen's attempt holder: a scan that arrives while an attempt is
 * running is ignored completely -- no second submission, no field change, no error for a
 * race the person did not cause. [onAccepted] is where the code is put in the field and,
 * when the screen can pair, handed to the same submission the Continue button makes.
 */
internal class ScanConsumer(
    private val attemptInFlight: () -> Boolean,
    private val alreadyTried: (String) -> Boolean = { false },
    private val onAccepted: (ScanReading.Usable) -> Unit,
    private val onRefused: (String) -> Unit = {},
) {
    fun consume(scanned: String) {
        if (attemptInFlight()) return
        when (val reading = readScannedCode(scanned)) {
            is ScanReading.Refused -> onRefused(reading.message)
            is ScanReading.Usable -> if (!alreadyTried(reading.code)) onAccepted(reading)
        }
    }
}

/** What the scanner says a good square will do, on the setup screen. */
private const val SCAN_NOTE = "A pairing or recovery code starts as soon as it is read."

/**
 * The scanner sheet on the setup screen, wired to that screen's one submission path.
 *
 * Kept out of OnboardingScreen.kt because that file is at Detekt's function budget and this
 * is where the scan's decisions are: which tab a square settles, when a code is spent, and
 * what a refusal does -- a sentence and nothing else, so the code is never sent and the
 * camera keeps looking for a different square.
 *
 * The consent tick cannot be scanned past. Without it (or without a configured backend)
 * the code is only put in the field, where the screen already says what is missing; the
 * sheet still closes, because the square was read and the person should see the field it
 * landed in.
 */
@Composable
internal fun PairingScanner(
    consented: Boolean,
    configured: Boolean,
    run: PairingRun.Holder,
    session: ScanSession,
    onCode: (String) -> Unit,
    onTab: (Boolean) -> Unit,
    onState: (PairState) -> Unit,
    onPaired: (Enrollment) -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scanner =
        ScanConsumer(
            attemptInFlight = { run.active != null },
            alreadyTried = session::alreadyTried,
            onAccepted = { reading ->
                session.clearError()
                reading.tab?.let(onTab)
                onCode(reading.code)
                if (consented && configured) {
                    session.markTried(reading.code)
                    startPairing(
                        context = context,
                        code = reading.code,
                        consented = consented,
                        recoveryOnly = reading.recoveryOnly,
                        run = run,
                        onState = onState,
                        onPaired = onPaired,
                    )
                }
                onClose()
            },
            onRefused = session::refuse,
        )
    QrScanSheet(
        onText = scanner::consume,
        note = SCAN_NOTE,
        error = session.error,
        onDismiss = onClose,
    )
}
