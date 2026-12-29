package com.jeffers.phonediary.backup

import com.jeffers.phonediary.data.ErrorText
import com.jeffers.phonediary.data.PersonFacing
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.Session
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/**
 * The gate in front of a restore code (T44).
 *
 * A restore code is longer than a pairing code and drawn from the same alphabet, and it is
 * typed by the same parent reading it off the same kind of screen — so the normalisation is
 * the pairing code's rather than a second copy of it.
 *
 * The length check matters more than it looks: it is decided before the first call, so a code
 * that has lost a character is refused with a sentence about the code instead of spending a
 * round trip to be told the server has never heard of it.
 */
class RestoreGateTest {
    /**
     * A client whose address nothing listens on. Every case below is decided before it is
     * used, and the one that is not proves the difference: it fails as a connection refusal
     * rather than as a bad code.
     */
    private fun gate() = RestoreGate(PhoneDiaryApi("http://127.0.0.1:9", "not-a-key"))

    @Test
    fun `a code is normalised the way a pairing code is`() {
        // Spaces, dashes and lowercase are what a phone keyboard and a parent's handwriting
        // add; both codes are read off a screen and typed into the same field.
        assertEquals("ABCDEFGHJK", RestoreGate.normalize(" ab-cd efgh jk "))
        assertEquals("ABCDEFGHJK", RestoreGate.normalize("abcde-fghjk"))
        // Letters outside the Latin alphabet are removed rather than kept: the server hashes
        // what it is sent, so an accent that survived would be a code that can never match.
        assertEquals("ABCDEFGHJK", RestoreGate.normalize("ABCDéEFGHJ K"))
    }

    @Test
    fun `a code of the wrong length is refused before the server is named`() {
        val failure = gate().consume("ABCDEFGHJ", sha256 = "abc").exceptionOrNull()

        assertTrue("a short code must not become a network call", failure is RestoreGate.CodeUnusable)
        assertEquals(
            "A restore code is 10 characters and is read off the portal. " +
                "Check it against the screen and try again.",
            failure?.message,
        )
    }

    @Test
    fun `an empty field is a refusal with a sentence, not a crash`() {
        val failure = gate().consume("", null).exceptionOrNull()

        assertTrue(failure is RestoreGate.CodeUnusable)
        assertTrue(failure?.message.orEmpty().isNotBlank())
    }

    @Test
    fun `the refusal reaches the screen exactly as the gate wrote it`() {
        // The gate's sentence is the whole answer: ErrorText must not replace it with "the
        // backup wasn't restored", which names nothing and offers no action.
        val failure = gate().consume("TOO-SHORT", null).exceptionOrNull()

        assertTrue(failure is PersonFacing)
        assertEquals(failure?.message, ErrorText.forRestore(failure))
    }

    @Test
    fun `the unverified refusal reaches the screen as the gate's own sentence`() {
        // `backup_verified` false is the server saying it does not know this file. The key is
        // released anyway, so the gate is the last place that can refuse before it is used
        // (R12-A2-03).
        val failure =
            try {
                RestoreGate.parse(
                    buildJsonObject {
                        put("device_id", "b4a68e3a-0000-4000-8000-000000000001")
                        put("family_id", "b4a68e3a-0000-4000-8000-000000000002")
                        put("backup_key", "AAECAwQFBgcICQoLDA0ODw==")
                        put("backup_verified", false)
                    },
                    decodeKey = JVM_BASE64,
                )
                fail("an unverified authorization must not be handed out")
                error("unreachable")
            } catch (expected: RestoreGate.Unverified) {
                expected
            }

        assertTrue(PersonFacing::class.isInstance(failure))
        assertTrue(failure.message!!.contains("doesn't recognise this file"))
        assertTrue("it must say nothing was changed", failure.message!!.contains("Nothing on this phone was changed"))
        assertEquals(failure.message, ErrorText.forRestore(failure))
    }

    @Test
    fun `a missing backup_verified field fails closed`() {
        val failure =
            try {
                RestoreGate.parse(
                    buildJsonObject {
                        put("device_id", "b4a68e3a-0000-4000-8000-000000000001")
                        put("family_id", "b4a68e3a-0000-4000-8000-000000000002")
                        put("backup_key", "AAECAwQFBgcICQoLDA0ODw==")
                    },
                    decodeKey = JVM_BASE64,
                )
                fail("a server that stops sending the field must not be trusted")
                error("unreachable")
            } catch (expected: RestoreGate.Unverified) {
                expected
            }

        assertTrue(failure.message!!.isNotBlank())
    }

    @Test
    fun `a verified authorization is returned with the server's key`() {
        val authorization =
            RestoreGate.parse(
                buildJsonObject {
                    put("device_id", "b4a68e3a-0000-4000-8000-000000000001")
                    put("family_id", "b4a68e3a-0000-4000-8000-000000000002")
                    put("backup_key", "AAECAwQFBgcICQoLDA0ODw==")
                    put("backup_verified", true)
                },
                decodeKey = JVM_BASE64,
            )

        assertEquals("b4a68e3a-0000-4000-8000-000000000001", authorization.deviceId)
        assertEquals("b4a68e3a-0000-4000-8000-000000000002", authorization.familyId)
        assertTrue("the authorization is only ever built verified", authorization.backupVerified)
        assertEquals(16, authorization.backupKey.size)
    }

    /**
     * A well-shaped answer, for the cases that remove exactly one field.
     */
    private fun verifiedResponse(
        deviceId: String = "b4a68e3a-0000-4000-8000-000000000001",
        familyId: String = "b4a68e3a-0000-4000-8000-000000000002",
        key: String = "AAECAwQFBgcICQoLDA0ODw==",
        verified: Boolean = true,
    ) = buildJsonObject {
        put("device_id", deviceId)
        put("family_id", familyId)
        put("backup_key", key)
        put("backup_verified", verified)
    }

    @Test
    fun `a response without a device is a typed refusal, not an internal error`() {
        val failure =
            assertThrows(RestoreGate.UnusableResponse::class.java) {
                RestoreGate.parse(
                    buildJsonObject {
                        put("family_id", "b4a68e3a-0000-4000-8000-000000000002")
                        put("backup_key", "AAECAwQFBgcICQoLDA0ODw==")
                        put("backup_verified", true)
                    },
                    JVM_BASE64,
                )
            }

        assertTrue(
            "it must say nothing was changed",
            failure.message!!.contains("nothing on this phone was changed"),
        )
        assertEquals(failure.message, ErrorText.forRestore(failure))
    }

    @Test
    fun `a response without a household is a typed refusal`() {
        val failure =
            assertThrows(RestoreGate.UnusableResponse::class.java) {
                RestoreGate.parse(
                    buildJsonObject {
                        put("device_id", "b4a68e3a-0000-4000-8000-000000000001")
                        put("backup_key", "AAECAwQFBgcICQoLDA0ODw==")
                        put("backup_verified", true)
                    },
                    JVM_BASE64,
                )
            }

        assertTrue(failure.message!!.contains("household"))
        assertEquals(failure.message, ErrorText.forRestore(failure))
    }

    @Test
    fun `a response that releases no key is a typed refusal`() {
        val failure =
            assertThrows(RestoreGate.UnusableResponse::class.java) {
                RestoreGate.parse(
                    buildJsonObject {
                        put("device_id", "b4a68e3a-0000-4000-8000-000000000001")
                        put("family_id", "b4a68e3a-0000-4000-8000-000000000002")
                        put("backup_verified", true)
                    },
                    JVM_BASE64,
                )
            }

        assertTrue(failure.message!!.contains("without saying that a backup key was released"))
        assertEquals(failure.message, ErrorText.forRestore(failure))
    }

    @Test
    fun `a blank identity in the response is a typed refusal`() {
        val failure =
            assertThrows(RestoreGate.UnusableResponse::class.java) {
                RestoreGate.parse(verifiedResponse(deviceId = ""), JVM_BASE64)
            }

        assertTrue(failure.message!!.contains("which device"))
    }

    @Test
    fun `a key this phone cannot decode is a typed refusal with the cause kept`() {
        val failure =
            assertThrows(RestoreGate.UnusableResponse::class.java) {
                RestoreGate.parse(verifiedResponse(key = "not base64!!"), JVM_BASE64)
            }

        assertTrue("the decode failure should be the cause", failure.cause is IllegalArgumentException)
        assertEquals(failure.message, ErrorText.forRestore(failure))
    }

    @Test
    fun `a caller catching the base sees every refusal`() {
        val refusals =
            listOf(
                RestoreGate.CodeUnusable("code"),
                RestoreGate.Unverified("file"),
                RestoreGate.UnusableResponse("answer"),
            )

        // Catching the seal, not each type: a caller that wants "any restore refusal"
        // gets all three, and a new subtype would still be caught here without being
        // added to a list of types at the call site.
        val caught =
            refusals.map { failure ->
                try {
                    throw failure
                } catch (refusal: RestoreGate.RestoreFailure) {
                    refusal
                }
            }

        assertEquals(refusals, caught)
    }

    @Test
    fun `consume sends the normalised code and the digest it was given`() {
        var captured: JsonObject? = null

        val result =
            gate().consumeWith(
                rawCode = " ab-cd efgh jk ",
                sha256 = "deadbeef",
                signIn = { Session("access-token", "refresh-token", "user", 0L) },
                restore = {},
                rpc = { name, params ->
                    assertEquals("rpc_consume_restore_code_v1", name)
                    captured = params
                    verifiedResponse()
                },
                parse = { response -> RestoreGate.parse(response, JVM_BASE64) },
            )

        assertTrue("the restore should succeed", result.isSuccess)
        val params = requireNotNull(captured) { "the RPC should have been called" }
        assertEquals("ABCDEFGHJK", params["p_code"]?.jsonPrimitive?.content)
        assertEquals("deadbeef", params["p_sha256"]?.jsonPrimitive?.content)
    }

    @Test
    fun `a cancelled restore is rethrown rather than reported as a refusal`() {
        val cancellation = CancellationException("the screen went away")

        val thrown =
            assertThrows(CancellationException::class.java) {
                gate().consumeWith(
                    rawCode = "ABCDEFGHJK",
                    sha256 = "abc",
                    signIn = { throw cancellation },
                    restore = {},
                    rpc = { _, _ -> buildJsonObject {} },
                    parse = { error("must not be reached") },
                )
            }

        assertSame("the cancellation itself must propagate", cancellation, thrown)
    }

    @Test
    fun `a transport failure comes back as a failure, not a claim about the code`() {
        val result =
            gate().consumeWith(
                rawCode = "ABCDEFGHJK",
                sha256 = "abc",
                signIn = { throw IOException("network unreachable") },
                restore = {},
                rpc = { _, _ -> buildJsonObject {} },
                parse = { error("must not be reached") },
            )
        val failure = result.exceptionOrNull()

        assertTrue("the transport failure should pass through unchanged", failure is IOException)
        assertEquals("network unreachable", failure?.message)
        assertTrue(
            "the sentence should be the import table's, not a code complaint: " +
                ErrorText.forRestore(failure),
            ErrorText.forRestore(failure).contains("backup wasn't restored"),
        )
    }

    private companion object {
        /**
         * `android.util.Base64` is a stub under the JVM gate (it returns null), so the tests
         * that need a real key decode with the JDK's. The rule under test is the verified
         * check around it, and the production default is still the Android decoder.
         */
        val JVM_BASE64: (String) -> ByteArray = {
            java.util.Base64
                .getDecoder()
                .decode(it)
        }
    }
}
