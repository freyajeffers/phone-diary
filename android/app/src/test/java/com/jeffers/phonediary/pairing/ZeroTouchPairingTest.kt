package com.jeffers.phonediary.pairing

import com.jeffers.phonediary.data.ApiError
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * When a zero-touch pairing is worth another attempt, and that the worker asks in the right
 * order.
 *
 * The table is the whole decision: a token lives fifteen minutes, so a refusal that will
 * not change is a phone that should stop looking busy, while a lost minute of network is
 * not. The source assertions beside it are the ordering the server contract depends on —
 * redeem before enroll, attribute only after the device exists — which no amount of
 * argument about behaviour can substitute for.
 */
class ZeroTouchPairingTest {
    @Test
    fun `a spent or unknown token is not retried`() {
        for (error in listOf(
            ApiError.NOT_FOUND,
            ApiError.FORBIDDEN,
            ApiError.CONFLICT_STATE,
            ApiError.EXPIRED,
            ApiError.VALIDATION_FAILED,
            ApiError.PAYLOAD_TOO_LARGE,
            ApiError.POLICY_INVALID,
            ApiError.STALE_REVISION,
        )) {
            assertEquals("$error must stop", ZeroTouchStep.ABANDON, ZeroTouchPairing.decide(0, error))
            assertEquals("$error must stop", ZeroTouchStep.ABANDON, ZeroTouchPairing.decide(2, error))
        }
    }

    @Test
    fun `a bad minute of network is retried until the token cannot be alive`() {
        assertEquals(ZeroTouchStep.RETRY, ZeroTouchPairing.decide(0, null))
        assertEquals(ZeroTouchStep.RETRY, ZeroTouchPairing.decide(0, ApiError.RATE_LIMITED))
        assertEquals(ZeroTouchStep.RETRY, ZeroTouchPairing.decide(0, ApiError.UNKNOWN))
        assertEquals(ZeroTouchStep.RETRY, ZeroTouchPairing.decide(0, ApiError.UNAUTHENTICATED))
        assertEquals(
            ZeroTouchStep.RETRY,
            ZeroTouchPairing.decide(ZeroTouchPairing.MAX_ATTEMPTS - 2, null),
        )
        assertEquals(
            ZeroTouchStep.ABANDON,
            ZeroTouchPairing.decide(ZeroTouchPairing.MAX_ATTEMPTS - 1, null),
        )
    }

    @Test
    fun `the attempt budget cannot outlive the token`() {
        // Six attempts at WorkManager's 30-second doubling backoff is ~31 minutes; the
        // token is dead at fifteen. More attempts would be requests that cannot succeed.
        assertEquals(6, ZeroTouchPairing.MAX_ATTEMPTS)
        assertEquals(15 * 60_000L, com.jeffers.phonediary.admin.ZeroTouchBundle.TOKEN_TTL_MILLIS)
    }

    @Test
    fun `the worker redeems, enrolls, then attributes`() {
        val worker = source("../app/src/main/java/com/jeffers/phonediary/pairing/ZeroTouchPairWorker.kt")
        val redeem = worker.indexOf("redeemProvisioningToken(")
        val pair = worker.indexOf("EnrollmentService")
        val attribute = worker.indexOf("attributeProvisioning(")
        assertEquals(true, redeem > 0)
        assertEquals("enrollment must come after redemption", true, pair > redeem)
        assertEquals("attribution must come after the device exists", true, attribute > pair)
    }

    @Test
    fun `the worker never spends a stale token and never queues two redemptions`() {
        val worker = source("../app/src/main/java/com/jeffers/phonediary/pairing/ZeroTouchPairWorker.kt")
        assertEquals(true, worker.contains("isStale(System.currentTimeMillis()"))
        assertEquals(true, worker.contains("ExistingWorkPolicy.KEEP"))
        assertEquals(true, worker.contains("NetworkType.CONNECTED"))
        // A retry keeps the staged token; only an abandoned one clears it.
        assertEquals(true, worker.contains("Result.retry()"))
        assertEquals(true, worker.contains("store.clear()"))
    }

    @Test
    fun `the phone that is already paired is left alone`() {
        val worker = source("../app/src/main/java/com/jeffers/phonediary/pairing/ZeroTouchPairWorker.kt")
        assertEquals(true, worker.contains("DeviceStore(applicationContext).isEnrolled()"))
    }

    private fun source(path: String): String = File(path).readText()
}
