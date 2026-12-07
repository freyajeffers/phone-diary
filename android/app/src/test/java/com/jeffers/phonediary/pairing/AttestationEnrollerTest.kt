package com.jeffers.phonediary.pairing

import com.jeffers.phonediary.data.AttestationChallenge
import com.jeffers.phonediary.data.AttestationTransport
import com.jeffers.phonediary.security.KeyAttestation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Base64

/**
 * The enrollment-side flow: challenge → key → verdict token, and every way it can stop.
 *
 * The Keystore step is injected, so what is under test here is the ordering and the
 * decision — never the cryptography, which belongs to the device and to the server.
 */
class AttestationEnrollerTest {
    private class FakeTransport(
        private val challenge: AttestationChallenge?,
        private val token: String? = "verdict-token",
    ) : AttestationTransport {
        var verifiedWith: Triple<String, List<String>, String>? = null

        override fun challenge(): AttestationChallenge? = challenge

        override fun verify(
            challengeToken: String,
            chainPem: List<String>,
            appVersion: String,
        ): String? {
            verifiedWith = Triple(challengeToken, chainPem, appVersion)
            return token
        }
    }

    private val challenge =
        AttestationChallenge(
            base64Url = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 }),
            token = "challenge-token",
            expiresAt = null,
        )

    private val attested =
        KeyAttestation.Outcome.Attested(
            chainPem = listOf("-----BEGIN CERTIFICATE-----\nleaf\n-----END CERTIFICATE-----\n"),
            publicKeyPem = "-----BEGIN PUBLIC KEY-----\nkey\n-----END PUBLIC KEY-----\n",
        )

    @Test
    fun `a challenge becomes a verdict token, in the order the server requires`() {
        val transport = FakeTransport(challenge)
        var generatedWith: ByteArray? = null

        val token =
            AttestationEnroller.token(
                transport = transport,
                appVersion = "0.28.0",
                attester = { bytes ->
                    generatedWith = bytes
                    attested
                },
            )

        assertEquals("verdict-token", token)
        assertEquals(
            "the key is created with the challenge the server issued",
            Base64.getUrlDecoder().decode(challenge.base64Url).toList(),
            generatedWith?.toList(),
        )
        assertEquals("challenge-token", transport.verifiedWith?.first)
        assertEquals(attested.chainPem, transport.verifiedWith?.second)
        assertEquals("0.28.0", transport.verifiedWith?.third)
    }

    @Test
    fun `without a portal the phone enrolls unattested`() {
        assertNull(AttestationEnroller.token(transport = null, appVersion = "0.28.0"))
    }

    @Test
    fun `a portal that issues no challenge leaves the phone unattested`() {
        val token =
            AttestationEnroller.token(
                transport = FakeTransport(challenge = null),
                appVersion = "0.28.0",
            )
        assertNull(token)
    }

    @Test
    fun `a challenge that is not base64url leaves the phone unattested`() {
        val broken = challenge.copy(base64Url = "not base64!")
        val transport = FakeTransport(broken)

        assertNull(AttestationEnroller.token(transport = transport, appVersion = "0.28.0"))
        assertNull("the Keystore is never asked for a key", transport.verifiedWith)
    }

    @Test
    fun `a device that cannot attest leaves the phone unattested`() {
        var verified = false
        val transport =
            object : AttestationTransport {
                override fun challenge(): AttestationChallenge = this@AttestationEnrollerTest.challenge

                override fun verify(
                    challengeToken: String,
                    chainPem: List<String>,
                    appVersion: String,
                ): String? {
                    verified = true
                    return "unexpected"
                }
            }

        val token =
            AttestationEnroller.token(
                transport = transport,
                appVersion = "0.28.0",
                attester = { KeyAttestation.Outcome.Unavailable("no keymaster") },
            )

        assertNull(token)
        assertEquals("a chain that does not exist is never sent", false, verified)
    }

    @Test
    fun `a chain the portal refuses leaves the phone unattested`() {
        val token =
            AttestationEnroller.token(
                transport = FakeTransport(challenge, token = null),
                appVersion = "0.28.0",
                attester = { attested },
            )
        assertNull(token)
    }

    @Test
    fun `a Keystore that throws does not fail the pairing`() {
        val token =
            AttestationEnroller.token(
                transport = FakeTransport(challenge),
                appVersion = "0.28.0",
                attester = { error("keymaster exploded") },
            )
        assertNull(token)
    }
}
