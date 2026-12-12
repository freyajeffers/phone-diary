package com.jeffers.phonediary.sync

import com.jeffers.phonediary.data.CommandEnvelope
import com.jeffers.phonediary.data.PolicyAcceptance
import com.jeffers.phonediary.security.DeviceKeys
import com.jeffers.phonediary.security.Ed25519
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPair
import java.util.Base64

/**
 * R8-01: a command that spends a child's day is a signed document.
 *
 * The policy was signed and the phone verified it; the commands were not, so whoever could write
 * a `commands` row could grant unlimited time or reset the phone and the signature on the policy
 * would still verify. These tests pin the gate that closes that: the tag names the kind, the
 * envelope binds the command, and a single mismatched field refuses the whole thing.
 */
class CommandEnvelopeTest {
    private val keys: KeyPair = DeviceKeys.generate()
    private val pem: String = DeviceKeys.publicKeyPem(keys)

    private fun fields(kind: String = "bonus_time") =
        CommandEnvelope.Fields(
            commandId = "11111111-1111-1111-1111-111111111111",
            deviceId = "94949494-9494-9494-9494-949494949494",
            kind = kind,
            nonce = "22222222-2222-2222-2222-222222222222",
            expiresAt = "2026-12-11T20:00:00.000Z",
            issuedAt = "2026-12-11T19:00:00.000Z",
            payloadSha256 = "a".repeat(64),
            signingKeyId = "key-1",
        )

    private fun authorization(
        forFields: CommandEnvelope.Fields = fields(),
        signWith: KeyPair = keys,
        domainOverride: String? = null,
    ): JsonObject {
        val tag = domainOverride ?: CommandEnvelope.domain(forFields.kind)!!
        val signed = (tag + forFields.canonical()).toByteArray()
        val signature =
            Ed25519.signature().run {
                initSign(signWith.private)
                update(signed)
                sign()
            }
        return JsonObject(
            mapOf(
                "envelope_version" to JsonPrimitive(2),
                "signed_payload" to JsonPrimitive(Base64.getEncoder().encodeToString(signed)),
                "signature" to JsonPrimitive(Base64.getEncoder().encodeToString(signature)),
            ),
        )
    }

    private fun verify(
        authorization: JsonObject?,
        expected: CommandEnvelope.Fields = fields(),
    ) = CommandEnvelope.verify(authorization, expected, pem, PolicyAcceptance::sha256Hex)

    @Test
    fun `a bound, signed command verifies`() {
        assertEquals(CommandEnvelope.Verification.Verified, verify(authorization()))
    }

    @Test
    fun `a pause signature cannot be replayed as a bonus grant`() {
        // The tag carries the kind, so the same envelope under another kind is a different
        // document — and the signature that verified for the pause does not verify for this.
        val pause = authorization()
        val verdict = verify(pause, expected = fields(kind = "resume"))

        assertTrue(verdict is CommandEnvelope.Verification.Refused)
    }

    @Test
    fun `a tag from another kind is refused before the signature is checked`() {
        val verdict = verify(authorization(domainOverride = "PD_CMD_V1|pause\u0000"))

        assertEquals(
            CommandEnvelope.Verification.Refused("command_domain_mismatch"),
            verdict,
        )
    }

    @Test
    fun `an envelope signed by another key is refused`() {
        val verdict = verify(authorization(signWith = DeviceKeys.generate()))

        assertEquals(CommandEnvelope.Verification.Refused("signature_invalid"), verdict)
    }

    @Test
    fun `a command whose payload hash does not match the envelope is refused`() {
        val changed = fields().copy(payloadSha256 = "b".repeat(64))

        val verdict = verify(authorization(), expected = changed)

        assertEquals(CommandEnvelope.Verification.Refused("command_not_bound"), verdict)
    }

    @Test
    fun `a command with no authorization at all is reported as unsigned, not as valid`() {
        assertEquals(CommandEnvelope.Verification.Unsigned, verify(null))
    }

    @Test
    fun `an envelope with a field this build does not know is refused`() {
        val tag = CommandEnvelope.domain("bonus_time")!!
        val body = fields().canonical().replaceFirst("{", """{"extra":1,""")
        val signed = (tag + body).toByteArray()
        val signature =
            Ed25519.signature().run {
                initSign(keys.private)
                update(signed)
                sign()
            }
        val authorization =
            JsonObject(
                mapOf(
                    "envelope_version" to JsonPrimitive(2),
                    "signed_payload" to JsonPrimitive(Base64.getEncoder().encodeToString(signed)),
                    "signature" to JsonPrimitive(Base64.getEncoder().encodeToString(signature)),
                ),
            )

        assertEquals(
            CommandEnvelope.Verification.Refused("command_envelope_unknown_fields"),
            verify(authorization),
        )
    }

    @Test
    fun `an unknown kind has no tag and therefore no signed form`() {
        assertEquals(null, CommandEnvelope.domain("grant_everything"))
        assertTrue(CommandEnvelope.domain("bonus_time")!!.startsWith("PD_CMD_V1|bonus_time"))
    }

    @Test
    fun `the payload hash covers the effects, not the envelope`() {
        val minutes = JsonObject(mapOf("minutes" to JsonPrimitive(900)))
        val more = JsonObject(mapOf("minutes" to JsonPrimitive(901)))

        assertTrue(
            CommandEnvelope.payloadSha256(minutes, PolicyAcceptance::sha256Hex) !=
                CommandEnvelope.payloadSha256(more, PolicyAcceptance::sha256Hex),
        )
    }
}
