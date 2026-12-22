package com.jeffers.phonediary.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.net.InetSocketAddress

/**
 * One whole recovery on the phone: the real API over a real HTTP server, and the real
 * encrypted [DeviceStore] underneath it.
 *
 * This is the device-side half of docs/specs/device-recovery-rpc-contract.md: the phone
 * presents the code and its unchanged `install_id` with its own anonymous device session,
 * and on success re-binds its session and key in place. Three outcomes are pinned:
 *
 *  * success keeps the device row, family, cached policy revision and the rest of the
 *    local record, changing only the session and key material;
 *  * an expired or revoked code is refused with its own reason, and nothing local changes;
 *  * a cross-family answer (the server naming a device or family that is not this phone's)
 *    is refused rather than adopted, so a diary never moves under another identity.
 *
 * [recoverExistingDevice] is the decision itself; the Android key and push steps around it
 * are in EnrollmentService.recover and are pinned by source contract in
 * [PreviousEnrollmentWipeTest]. No privileged session appears anywhere here: the client is
 * signed in as an ordinary device user, and the app has no service-role credential.
 */
@RunWith(RobolectricTestRunner::class)
class RecoveryServiceTest {
    @get:Rule
    val storage = StorageRule()

    private lateinit var server: HttpServer
    private lateinit var baseUrl: String

    private var requestedPath: String? = null
    private var requestedBody: String? = null
    private var response: String = "{}"

    @Before
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange: HttpExchange ->
            requestedPath = exchange.requestURI.path
            requestedBody = exchange.requestBody.bufferedReader().use { it.readText() }
            val bytes = response.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}/"
    }

    @After
    fun stop() {
        server.stop(0)
    }

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun store() =
        DeviceStore(
            context,
            wrapSecret = { bytes, aad ->
                "$aad|" +
                    java.util.Base64
                        .getEncoder()
                        .encodeToString(bytes)
            },
            unwrapSecret = { stored, aad ->
                require(stored.startsWith("$aad|")) { "ciphertext was written for a different slot" }
                java.util.Base64
                    .getDecoder()
                    .decode(stored.substringAfter('|'))
            },
            isSealed = { value -> value.startsWith("device_state/") },
            keystoreAvailable = { true },
        )

    /** A stored enrollment of this phone, with local state worth preserving. */
    private fun storedEnrollment(): Enrollment =
        Enrollment(
            deviceId = "device-1",
            familyId = "family-1",
            familyName = "The Jeffers",
            deviceName = "Freya phone",
            keyFingerprint = "old-fingerprint",
            publicKeyPem = "old-public-key",
            wrappedPrivateKey = "wrapped-old-key",
            accessToken = "device-access",
            refreshToken = "device-refresh",
            expiresAtEpochSeconds = 4_102_444_800,
            policyRevision = 7,
            graduationAt = "2028-06-01",
            lastSyncAtEpochMillis = 999,
        )

    private fun api(): PhoneDiaryApi =
        PhoneDiaryApi(baseUrl, "test-key", allowCleartext = true).apply {
            restoreSession(Session("device-access", "device-refresh", "device-user", 4_102_444_800))
        }

    private fun recovered(
        deviceId: String = "device-1",
        familyId: String = "family-1",
    ): String =
        """{"ok":true,"recovered":true,"device_id":"$deviceId","family_id":"$familyId",
        "family_name":"The Jeffers","enrollment_state":"active","policy_state":"active",
        "policy_revision":7,"recovery_id":"recovery-1"}"""

    private fun recover(store: DeviceStore = store()): Enrollment =
        recoverExistingDevice(
            api = api(),
            store = store,
            code = "ABCD2345",
            nickname = "Freya phone",
            installId = "install-id-1234",
            publicKeyPem = "-----BEGIN PUBLIC KEY-----\nnew\n-----END PUBLIC KEY-----",
            keyFingerprint = "new-fingerprint",
            hardwareKeyAlias = "pd_device_test",
            session = Session("device-access", "device-refresh", "device-user", 4_102_444_800),
        )

    @Test
    fun `a successful recovery re-binds the session and keeps every local fact`() {
        store().save(storedEnrollment())
        response = recovered()

        val result = recover()

        assertEquals("/rest/v1/rpc/rpc_consume_device_recovery_v2", requestedPath)
        val sent = requestedBody ?: error("no body")
        assertTrue("the code is sent", sent.contains("ABCD2345"))
        assertTrue("the install id is sent", sent.contains("install-id-1234"))

        val after = store().load()!!
        assertEquals("device-1", after.deviceId)
        assertEquals("family-1", after.familyId)
        assertEquals("the cached policy revision survives", 7, after.policyRevision)
        assertEquals("the graduation latch survives", "2028-06-01", after.graduationAt)
        assertEquals("the last sync mark survives", 999, after.lastSyncAtEpochMillis)
        assertEquals("the session is re-bound", "device-access", after.accessToken)
        assertEquals("device-refresh", after.refreshToken)
        assertEquals("the key is re-bound", "new-fingerprint", after.keyFingerprint)
        assertEquals("the returned enrollment is the stored one", "device-1", result.deviceId)
    }

    @Test
    fun `an expired code is refused with its own reason and changes nothing locally`() {
        val store = store()
        store.save(storedEnrollment())
        val before = storage.database
        response = """{"ok":false,"code":"EXPIRED","reason":"expired"}"""

        val failure = runCatching { recover(store) }.exceptionOrNull()

        assertTrue("an expired code must fail", failure is RecoveryRefused)
        assertEquals(RecoveryRefusal.EXPIRED, (failure as RecoveryRefused).refusal)
        val after = store.load()!!
        assertEquals("the stored identity is untouched", "old-fingerprint", after.keyFingerprint)
        assertEquals("the stored session is untouched", "device-access", after.accessToken)
        assertEquals(7, after.policyRevision)
        assertEquals("and the policy store was not cleared", before, storage.database)
    }

    @Test
    fun `a revoked code is refused with its own reason and changes nothing locally`() {
        val store = store()
        store.save(storedEnrollment())
        response = """{"ok":false,"code":"REVOKED","reason":"revoked"}"""

        val failure = runCatching { recover(store) }.exceptionOrNull()

        assertEquals(
            RecoveryRefusal.REVOKED_OR_SUPERSEDED,
            (failure as RecoveryRefused).refusal,
        )
        assertEquals("old-fingerprint", store.load()!!.keyFingerprint)
    }

    /**
     * The server answers with a device that is not this phone's. The code may have been
     * issued for another phone in the family; adopting the answer would move this phone's
     * diary under that device's identity, so the recovery is refused and nothing is written.
     */
    @Test
    fun `a cross-family answer is refused instead of adopted`() {
        val store = store()
        store.save(storedEnrollment())
        val before = storage.database
        response = recovered(deviceId = "device-other", familyId = "family-other")

        val failure = runCatching { recover(store) }.exceptionOrNull()

        assertNotNull("a cross-family answer must fail", failure)
        val after = store.load()!!
        assertEquals("the device row is unchanged", "device-1", after.deviceId)
        assertEquals("the family is unchanged", "family-1", after.familyId)
        assertEquals("the key is unchanged", "old-fingerprint", after.keyFingerprint)
        assertEquals(before, storage.database)
    }

    @Test
    fun `a recovery the server accepted for a new install writes the device the server named`() {
        response = recovered()

        val result = recover()

        assertEquals("device-1", result.deviceId)
        val after = store().load()
        assertNotNull("the enrollment is stored", after)
        assertEquals("device-1", after!!.deviceId)
        assertEquals("family-1", after.familyId)
        assertEquals("The Jeffers", after.familyName)
        assertNull("and its session is renewable", after.toSession().unusableException())
    }
}
