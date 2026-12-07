package com.jeffers.phonediary.pairing

import android.util.Log
import com.jeffers.phonediary.data.AttestationTransport
import com.jeffers.phonediary.security.KeyAttestation

/**
 * Obtains the short-lived attestation verdict a phone sends with its enrollment (§19.3).
 *
 * Three steps, in this order and nowhere else: ask the portal for a challenge, create the
 * attestation key with it, hand the resulting chain back. The order is what makes the
 * chain fresh — a chain is bound to the challenge its key was created with, so one captured
 * from another phone answers nothing.
 *
 * **Every failure is a null.** A phone that cannot reach the portal, has no keymaster
 * attestation (emulator, Waydroid, a vendor that disabled it), or is refused still pairs;
 * the server records the level as `unknown` and the parent sees an unattested phone. Making
 * pairing depend on attestation would lock out the devices that most need the diary — an
 * old handset, or one bought second-hand — for a signal that is evidence, not a gate.
 */
object AttestationEnroller {
    private const val TAG = "PD_ATTEST"

    /**
     * @param transport null when the build was not given a portal URL.
     * @param appVersion reported to the server with the chain; never trusted for policy.
     * @param attester the Keystore step, injectable so the flow can be tested without one.
     * @return the verdict token, or null when this phone will enroll unattested.
     */
    fun token(
        transport: AttestationTransport?,
        appVersion: String,
        attester: (ByteArray) -> KeyAttestation.Outcome = KeyAttestation::attest,
    ): String? {
        if (transport == null) return without("no portal configured")

        return runCatching {
            val challenge = transport.challenge() ?: return without("no challenge issued")
            val bytes = challenge.bytes() ?: return without("challenge was not base64url")

            when (val outcome = attester(bytes)) {
                is KeyAttestation.Outcome.Unavailable -> without(outcome.reason)
                is KeyAttestation.Outcome.Attested ->
                    transport.verify(challenge.token, outcome.chainPem, appVersion)
                        ?: without("chain refused")
            }
        }.getOrElse { error ->
            // A Keystore that throws is a real device state, not a bug in pairing.
            without(error.javaClass.simpleName + " while attesting")
        }
    }

    /**
     * Records why no attestation is attached and continues.
     *
     * The reason never reaches a screen: it names Keystore internals a parent cannot act
     * on, and pairing is the wrong moment to explain a security chip.
     */
    private fun without(reason: String): String? {
        Log.i(TAG, "enrolling without attestation: $reason")
        return null
    }
}
