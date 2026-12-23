package com.jeffers.phonediary.data

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * KB-S0-4A3 / t_3c77f9d4: a re-pair verifies the device it remembers before it enrolls,
 * and never ends up with a second device row.
 *
 * The acceptance criteria, each as a deterministic JVM case against a stand-in RPC
 * contract:
 *
 *  1. same-install re-enrollment reuses the existing device_id, and the server records
 *     exactly one device row;
 *  2. a revoked/unknown answer produces the distinct problem type and starts the
 *     verify-first flow (the enroll call is never made);
 *  3. the corruption path restores from the last valid enrollment.
 *
 * (3) is [DeviceStoreRecoveryTest]'s territory and is re-stated there against the new
 * [DeviceStore.loadWithOutcome]; this file owns (1) and (2), plus the decision table.
 */
class DeviceRePairTest {
    private val previous =
        Enrollment(
            deviceId = "device-1",
            familyId = "family-1",
            familyName = "Winslow House",
            deviceName = "Freya phone",
            keyFingerprint = "old-fingerprint",
            publicKeyPem = "old-public-key",
            hardwareKeyAlias = "pd_device_install-1",
            wrappedPrivateKey = "wrapped-key",
            accessToken = "old-access",
            refreshToken = "old-refresh",
        )

    private val request =
        RePairRequest(
            code = "ABCD2345",
            nickname = "Freya phone",
            publicKeyPem = "new-public-key",
            keyFingerprint = "new-fingerprint",
            installId = "install-1",
            deviceId = "device-1",
            familyId = "family-1",
        )

    /** A mock server that keeps device rows by id, like the real table's unique keys. */
    private class FakeServer(
        val identity: DeviceIdentity,
        val enrollAnswer: (RePairRequest) -> JsonObject = { req ->
            buildJsonObject {
                put("device_id", req.deviceId)
                put("family_id", req.familyId)
                put("family_name", "Winslow House")
                put("reused", "true")
            }
        },
        val wrap: ((RePairExchange) -> RePairExchange)? = null,
    ) {
        val rows = linkedMapOf("device-1" to "install-1")
        val verifies = mutableListOf<Triple<String, String, String?>>()
        val enrolls = mutableListOf<RePairRequest>()

        val built: RePairExchange =
            RePairExchange(
                verify = { installId, deviceId, familyId ->
                    verifies += Triple(installId, deviceId, familyId)
                    identity
                },
                enroll = { req ->
                    enrolls += req
                    val answer = enrollAnswer(req)
                    // The real RPC adopts by install id: the same row, never a second one.
                    val id = answer["device_id"]?.toString()?.trim('"') ?: req.deviceId
                    rows[id] = req.installId
                    answer
                },
            )

        val exchange: RePairExchange get() = wrap?.invoke(built) ?: built
    }

    // -------------------------------------------- (1) same-install re-enrollment

    @Test
    fun `re-enrolling the same install reuses the device id and leaves one row`() {
        val server = FakeServer(DeviceIdentity(DeviceIdentityState.ACTIVE, deviceId = "device-1", familyId = "family-1"))

        val outcome = RePair.run(previous, request, server.exchange).getOrThrow()

        assertTrue(outcome is RePairOutcome.Reconnected)
        val reconnected = outcome as RePairOutcome.Reconnected
        assertEquals("the remembered device is the one that is kept", "device-1", reconnected.enrollment.deviceId)
        assertEquals("and the same family", "family-1", reconnected.enrollment.familyId)
        assertEquals("the mock server records exactly one device row", 1, server.rows.size)
        assertEquals("install-1", server.rows["device-1"])
        assertEquals("exactly one enroll call", 1, server.enrolls.size)
        assertEquals("and it carried the existing install id", "install-1", server.enrolls.single().installId)
    }

    @Test
    fun `a successful re-pair clears the stored problem but keeps the local key material`() {
        val server = FakeServer(DeviceIdentity(DeviceIdentityState.ACTIVE, deviceId = "device-1"))
        val withProblem =
            previous.copy(syncProblem = SyncProblem.DEVICE_REVOKED, syncProblemAtEpochMillis = 5)

        val reconnected =
            RePair.run(withProblem, request, server.exchange).getOrThrow() as RePairOutcome.Reconnected

        assertEquals("", reconnected.enrollment.syncProblem)
        assertEquals(0L, reconnected.enrollment.syncProblemAtEpochMillis)
        assertEquals(
            "the Keystore alias is the phone's own and is not re-pointed",
            "pd_device_install-1",
            reconnected.enrollment.hardwareKeyAlias,
        )
        assertEquals(
            "the wrapped key is not re-created by a re-pair",
            "wrapped-key",
            reconnected.enrollment.wrappedPrivateKey,
        )
    }

    @Test
    fun `the verify call asks about exactly the remembered pair, before anything is enrolled`() {
        val server = FakeServer(DeviceIdentity(DeviceIdentityState.ACTIVE, deviceId = "device-1"))

        RePair.run(previous, request, server.exchange).getOrThrow()

        assertEquals(
            listOf(Triple("install-1", "device-1", "family-1")),
            server.verifies,
        )
    }

    // ------------------------------------- (2) revoked / unknown => verify-first stop

    @Test
    fun `a revoked device is its own problem type, and the distinct sentence says who removed it`() {
        val server = FakeServer(DeviceIdentity(DeviceIdentityState.REVOKED, deviceId = "device-1", familyId = "family-1"))

        val outcome = RePair.run(previous, request, server.exchange).getOrThrow()

        // Revoked is re-enrollable against the same row: the family kept it.
        assertTrue(outcome is RePairOutcome.Reconnected)
        assertEquals(
            "a revocation is not the generic device-unknown value",
            SyncProblem.DEVICE_REVOKED,
            DeviceIdentity(DeviceIdentityState.REVOKED).syncProblem(),
        )
        assertTrue(SyncProblem.isBlocking(SyncProblem.DEVICE_REVOKED))
        val sentence = SyncProblem.sentence(SyncProblem.DEVICE_REVOKED, "Winslow House", 0, 0)
        assertTrue(sentence, sentence.contains("removed this phone"))
        assertTrue("it must not claim the diary is gone", sentence.contains("stays here"))
        assertFalse(
            "and it must not be the unverified sentence",
            sentence == SyncProblem.sentence(SyncProblem.DEVICE_UNKNOWN, "Winslow House", 0, 0),
        )
    }

    @Test
    fun `a reset device is reported as reset, not as removed`() {
        val sentence = SyncProblem.sentence(SyncProblem.DEVICE_RESET, "Winslow House", 0, 0)

        assertTrue(sentence, sentence.contains("set this phone up again"))
        assertFalse("a reset is not a removal", sentence.contains("removed"))
        assertEquals(SyncProblem.DEVICE_RESET, DeviceIdentity(DeviceIdentityState.WIPED).syncProblem())
    }

    @Test
    fun `an unknown device stops before enrolling, and spends no code`() {
        val server = FakeServer(DeviceIdentity(DeviceIdentityState.UNKNOWN))

        val outcome = RePair.run(previous, request, server.exchange).getOrThrow()

        assertTrue(outcome is RePairOutcome.Refused)
        val refused = outcome as RePairOutcome.Refused
        assertEquals(SyncProblem.DEVICE_UNKNOWN, refused.problem)
        assertFalse("the server could not confirm the device, so it is not a verified answer", refused.verified)
        assertTrue("no enroll call may happen", server.enrolls.isEmpty())
        assertEquals("and no row was created", 1, server.rows.size)
        assertTrue(refused.sentence, refused.sentence.contains("Nothing was changed"))
    }

    @Test
    fun `a device now owned by another family stops, rather than moving it`() {
        val server =
            FakeServer(
                DeviceIdentity(
                    DeviceIdentityState.FAMILY_MISMATCH,
                    deviceId = "device-1",
                    familyId = "family-2",
                ),
            )

        val refused =
            RePair.run(previous, request, server.exchange).getOrThrow() as RePairOutcome.Refused

        assertTrue("the server did answer about this phone", refused.verified)
        assertTrue(refused.sentence, refused.sentence.contains("different family"))
        assertTrue(server.enrolls.isEmpty())
    }

    @Test
    fun `a server that answers with a new device id is a failure, not a new enrollment`() {
        val server =
            FakeServer(
                DeviceIdentity(DeviceIdentityState.ACTIVE, deviceId = "device-1"),
                enrollAnswer = { req ->
                    buildJsonObject {
                        put("device_id", "device-2")
                        put("family_id", req.familyId)
                        put("reused", "false")
                    }
                },
            )

        val failure = RePair.run(previous, request, server.exchange).exceptionOrNull()

        assertTrue(failure != null)
        assertTrue(failure!!.message.orEmpty(), failure.message.orEmpty().contains("did not reconnect"))
    }

    @Test
    fun `a re-pair cannot be run with a different device or family than the one stored`() {
        val server = FakeServer(DeviceIdentity(DeviceIdentityState.ACTIVE, deviceId = "device-1"))

        val otherDevice = RePair.run(previous, request.copy(deviceId = "device-9"), server.exchange)
        val otherFamily = RePair.run(previous, request.copy(familyId = "family-9"), server.exchange)

        assertTrue(otherDevice.isFailure)
        assertTrue(otherFamily.isFailure)
        assertTrue("nothing may be verified or enrolled for them", server.verifies.isEmpty())
        assertTrue(server.enrolls.isEmpty())
    }

    // ---------------------------------------------------------- the decision table

    @Test
    fun `every verified identity maps to exactly one action, and only unconfirmed ones stop`() {
        val decisions = DeviceIdentityState.entries.associateWith { RePair.decide(DeviceIdentity(it)) }

        assertEquals(RePairAction.REUSE_EXISTING_ROW, decisions[DeviceIdentityState.ACTIVE]?.action)
        assertEquals(RePairAction.REUSE_EXISTING_ROW, decisions[DeviceIdentityState.REVOKED]?.action)
        assertEquals(RePairAction.REUSE_EXISTING_ROW, decisions[DeviceIdentityState.WIPED]?.action)
        assertEquals(RePairAction.SURFACE_AND_STOP, decisions[DeviceIdentityState.FAMILY_MISMATCH]?.action)
        assertEquals(RePairAction.SURFACE_AND_STOP, decisions[DeviceIdentityState.UNKNOWN]?.action)
        // Every stop has something to say; every reuse has nothing to warn about.
        decisions.forEach { (state, decision) ->
            if (decision.action == RePairAction.SURFACE_AND_STOP) {
                assertTrue("$state must explain why it stopped", decision.sentence.isNotBlank())
            } else {
                assertTrue("$state must not warn when it proceeds", decision.sentence.isBlank())
            }
        }
    }

    @Test
    fun `the wire vocabulary is read strictly, and anything else is unknown`() {
        assertEquals(DeviceIdentityState.ACTIVE, DeviceIdentityState.fromWire("active"))
        assertEquals(DeviceIdentityState.REVOKED, DeviceIdentityState.fromWire("REVOKED"))
        assertEquals(DeviceIdentityState.WIPED, DeviceIdentityState.fromWire(" wiped "))
        assertEquals(DeviceIdentityState.UNKNOWN, DeviceIdentityState.fromWire("something-new"))
        assertEquals(DeviceIdentityState.UNKNOWN, DeviceIdentityState.fromWire(null))
    }

    @Test
    fun `an answer without a state is unknown, not a crash`() {
        val identity = DeviceIdentity.from(buildJsonObject { put("device_id", "device-1") })

        assertEquals(DeviceIdentityState.UNKNOWN, identity.state)
        assertFalse(identity.known)
        assertNull("and it names no row", identity.deviceId)
    }

    // ---------------------------------------------------------------- cancelling

    private val active = DeviceIdentity(DeviceIdentityState.ACTIVE, deviceId = "device-1", familyId = "family-1")

    @Test
    fun `a cancel during verification leaves the enrollment unsaved and reports cancelled`() {
        val attempt = PairingAttempt()
        val saves = mutableListOf<Enrollment>()
        // A cancel that lands the way a real one does: the person presses it while the
        // verify call is out, so it happens *inside* that call, not before it.
        val server =
            FakeServer(
                identity = active,
                wrap = { base ->
                    RePairExchange(
                        verify = { installId, deviceId, familyId ->
                            base.verify(installId, deviceId, familyId)
                        },
                        enroll = base.enroll,
                        save = { enrollment ->
                            saves += enrollment
                            base.save(enrollment)
                        },
                    )
                },
            )
        val racing =
            RePairExchange(
                verify = { installId, deviceId, familyId ->
                    server.exchange.verify(installId, deviceId, familyId).also {
                        assertEquals("the cancel was honoured", true, attempt.cancel())
                    }
                },
                enroll = server.exchange.enroll,
                save = server.exchange.save,
            )

        val failure = RePair.run(previous, request, racing, attempt).exceptionOrNull()

        assertTrue("a cancelled attempt is a failure, not a success", failure is PairingCancelled)
        assertTrue("nothing may be saved after a cancel", saves.isEmpty())
        assertTrue("and no code may be spent", server.enrolls.isEmpty())
        assertFalse("the latch stays cancelled", attempt.canCancel)
    }

    @Test
    fun `a cancel after the save started is refused, and the save still lands`() {
        val attempt = PairingAttempt()
        val saves = mutableListOf<Enrollment>()
        var cancelFromTheSave: Boolean? = null
        val server =
            FakeServer(
                identity = active,
                wrap = { base ->
                    RePairExchange(
                        verify = base.verify,
                        enroll = base.enroll,
                        save = { enrollment ->
                            // The worst interleaving: Cancel is pressed exactly while the
                            // authoritative write is running. It must be refused, and the
                            // write must still be the one that wins.
                            cancelFromTheSave = attempt.cancel()
                            saves += enrollment
                            base.save(enrollment)
                        },
                    )
                },
            )

        val outcome = RePair.run(previous, request, server.exchange, attempt).getOrThrow()

        assertEquals("a cancel cannot undo a committed save", false, cancelFromTheSave)
        assertEquals("the save ran exactly once", 1, saves.size)
        assertTrue(outcome is RePairOutcome.Reconnected)
        assertEquals(
            "and the stored binding is the server's, not the cancel's",
            saves.single().deviceId,
            (outcome as RePairOutcome.Reconnected).enrollment.deviceId,
        )
    }

    @Test
    fun `commit is one-way, and a cancel that arrives first wins`() {
        // The latch as three plain facts, so the assertions read as decisions.
        fun attemptState(attempt: PairingAttempt): String =
            "cancel=${attempt.cancel()} canCancel=${attempt.canCancel} commit=${attempt.beginCommit()}"

        val early = PairingAttempt()
        assertEquals("cancel=true canCancel=false commit=false", attemptState(early))
        assertEquals("and it stays cancelled", "cancel=false canCancel=false commit=false", attemptState(early))

        val committed = PairingAttempt()
        assertTrue(committed.beginCommit())
        assertEquals("once committed, a cancel is refused", false, committed.cancel())
        assertTrue("and committing again is a no-op, not a second point of no return", committed.beginCommit())
        assertFalse(committed.isCancelled)
    }
}
