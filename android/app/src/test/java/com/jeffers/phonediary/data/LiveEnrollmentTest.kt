package com.jeffers.phonediary.data

import com.jeffers.phonediary.security.DeviceKeys
import com.jeffers.phonediary.security.PolicyVerifier
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * The client against the *real* backend, not a mock.
 *
 * This is the only test that proves the app and the database agree: it signs in
 * anonymously, enrolls a device with a real pairing code issued by a parent,
 * uploads an envelope, and reads the result back. A contract mismatch anywhere
 * in the chain surfaces here and nowhere else.
 *
 * Skipped unless the local stack is reachable, so `./gradlew test` stays green
 * on a machine without Docker:
 *
 *   npx supabase start
 *   PD_SUPABASE_URL=http://127.0.0.1:54321 \
 *   PD_ANON_KEY=$(npx supabase status -o env | sed -n 's/^ANON_KEY="\(.*\)"$/\1/p') \
 *   PD_ALLOW_LOOPBACK_HTTP=true ./gradlew :app:testDebugUnitTest --tests '*LiveEnrollmentTest'
 *
 * `PD_ALLOW_LOOPBACK_HTTP=true` is required only for the stock local HTTP endpoint;
 * HTTPS endpoints do not need it. This opt-in accepts only 127.0.0.1, localhost,
 * or ::1. WARNING: PD_ALLOW_LOOPBACK_HTTP=true enables insecure cleartext HTTP to
 * loopback for LiveEnrollmentTest only; never use this mode against production or
 * a non-loopback host.
 *
 * It writes to the local development database only: one anonymous user, one
 * device row, one event, one usage bucket.
 */
class LiveEnrollmentTest {
    private val baseUrl: String? = System.getenv("PD_SUPABASE_URL")
    private val anonKey: String? = System.getenv("PD_ANON_KEY")
    private val parentEmail: String = System.getenv("PD_PARENT_EMAIL") ?: "portal@local.test"
    private val parentPassword: String = System.getenv("PD_PARENT_PASSWORD") ?: "portal-dev-password-1"
    private val familyId: String = System.getenv("PD_FAMILY_ID") ?: "d0d0d0d0-0000-0000-0000-000000000001"

    private fun requireLive(): Pair<String, String> {
        assumeTrue("PD_SUPABASE_URL / PD_ANON_KEY not set", !baseUrl.isNullOrBlank() && !anonKey.isNullOrBlank())
        return baseUrl!! to anonKey!!
    }

    private fun api(): PhoneDiaryApi = requireLive().let { (url, key) -> PhoneDiaryApi(url, key) }

    @Test
    fun `a device enrolls with a parent-issued code and uploads an envelope`() {
        val parent = api()
        parent.signInWithPassword(parentEmail, parentPassword)

        val issued =
            parent.rpc(
                "rpc_create_pairing_code_v1",
                buildJsonObject { put("p_family", familyId) },
            )
        val code = issued["code"]?.jsonPrimitive?.content
        assertNotNull("parent should get a pairing code", code)
        assertEquals("pairing code must be 8 characters", 8, code!!.length)

        // The device: a brand new anonymous user, exactly like a fresh install.
        val device = api()
        val session = device.signInAnonymously()
        assertTrue("anonymous user has an id", session.userId.isNotBlank())

        val keys = DeviceKeys.generate()
        val enrolled =
            device.enrollDevice(
                pairingCode = code.lowercase(), // typed by a human, normalized client-side
                nickname = "Live test phone",
                publicKeyPem = DeviceKeys.publicKeyPem(keys),
                keyFingerprint = DeviceKeys.fingerprint(keys),
            )

        assertEquals("active", enrolled["enrollment_state"]?.jsonPrimitive?.content)
        assertEquals(familyId, enrolled["family_id"]?.jsonPrimitive?.content)

        // The same code must not enroll a second device.
        val secondKeys = DeviceKeys.generate()
        val conflict =
            runCatching {
                device.enrollDevice(
                    code,
                    "Second",
                    DeviceKeys.publicKeyPem(secondKeys),
                    DeviceKeys.fingerprint(secondKeys),
                )
            }.exceptionOrNull()
        assertNotNull("a consumed code must not enroll a second device", conflict)

        // Upload one event and one usage bucket through the real sync RPC.
        val envelope =
            SyncEnvelope(
                cycleId = UUID.randomUUID().toString(),
                events =
                    listOf(
                        DeviceEvent(
                            eventId = UUID.randomUUID().toString(),
                            eventType = "SCREEN_OFF",
                            observedAt = Instant.now().minusSeconds(30).toString(),
                            payload = buildJsonObject { },
                        ),
                    ),
                usage =
                    listOf(
                        UsageBucket(
                            localDate = LocalDate.now().toString(),
                            packageName = "com.jeffers.phonediary",
                            foregroundSeconds = 120,
                        ),
                    ),
                heartbeat = Heartbeat(appVersion = "0.1.0-test"),
            )

        val result = device.sync(envelope)
        val eventsAccepted =
            result["events"]
                ?.jsonObject
                ?.get("accepted")
                ?.jsonPrimitive
                ?.content
        val usageAccepted =
            result["usage"]
                ?.jsonObject
                ?.get("accepted")
                ?.jsonPrimitive
                ?.content
        assertEquals("the event should be accepted", "1", eventsAccepted)
        assertEquals("the usage bucket should be accepted", "1", usageAccepted)

        // A device with no policy must be told so rather than left guessing.
        val policy = device.fetchPolicy()
        assertTrue("policy revision present", policy.containsKey("revision"))

        // Replaying the same envelope must not duplicate the event.
        val replayed = device.sync(envelope)
        assertEquals(
            "a replayed event id is a no-op",
            "0",
            replayed["events"]
                ?.jsonObject
                ?.get("accepted")
                ?.jsonPrimitive
                ?.content,
        )
    }

    @Test
    fun `the client refuses a signature over different bytes`() {
        val keys = DeviceKeys.generate()
        val pem = DeviceKeys.publicKeyPem(keys)
        val canonical = """{"rules": {"apps": [], "exceptions": [{"kind": "emergency_calling"}]}}""".toByteArray()
        val signature = DeviceKeys.sign(keys, canonical)

        assertTrue("self-signed canonical bytes verify", PolicyVerifier.verify(pem, canonical, signature))

        val tampered = canonical.copyOf().also { it[5] = 'X'.code.toByte() }
        assertTrue("tampered bytes must fail", !PolicyVerifier.verify(pem, tampered, signature))
    }
}
