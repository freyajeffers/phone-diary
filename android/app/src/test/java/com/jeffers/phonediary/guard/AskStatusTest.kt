package com.jeffers.phonediary.guard

import com.jeffers.phonediary.data.ApiError
import com.jeffers.phonediary.data.ApiException
import com.jeffers.phonediary.data.ErrorText
import com.jeffers.phonediary.ui.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * The six states of one ask, and the one thing that must never change between them.
 *
 * A failed ask is the only state that reads assertively — the button the child pressed did
 * not do what it looked like it did — and it is also the only state besides Idle that may
 * try again. Every failure sentence still ends by saying the limit applies; a child who
 * reads "something went wrong" as "the time was granted" is the failure mode all of this
 * copy exists to prevent.
 */
class AskStatusTest {
    @Test
    fun `each state says its own prefix`() {
        assertEquals("", AskStatus.Idle.statusPrefix)
        assertEquals("Sending", AskStatus.Sending().statusPrefix)
        assertEquals("Sent", AskStatus.Sent("Asked.").statusPrefix)
        assertEquals("Approved", AskStatus.Approved("Yes.").statusPrefix)
        assertEquals("Not approved", AskStatus.Denied().statusPrefix)
        assertEquals("Offline", AskStatus.OfflineError("Offline.", isOffline = true).statusPrefix)
        assertEquals("Not sent", AskStatus.OfflineError("Refused.", isOffline = false).statusPrefix)
    }

    @Test
    fun `the message travels with the state`() {
        assertEquals("", AskStatus.Idle.statusMessage)
        assertEquals("Asked.", AskStatus.Sent("Asked.").statusMessage)
        assertEquals("Yes.", AskStatus.Approved("Yes.").statusMessage)
        assertEquals("A parent couldn't add more time right now.", AskStatus.Denied().statusMessage)
        assertTrue(AskStatus.Sending().statusMessage.contains("15 more minutes"))
    }

    @Test
    fun `only a failure interrupts the reader`() {
        val quiet =
            listOf(
                AskStatus.Idle,
                AskStatus.Sending(),
                AskStatus.Sent("Asked."),
                AskStatus.Approved("Yes."),
                AskStatus.Denied(),
            )
        for (status in quiet) {
            assertFalse("$status must wait its turn", status.isAssertive)
        }
        assertTrue("a failure is the one answer the child must hear now", AskStatus.OfflineError("x", true).isAssertive)
        assertTrue(AskStatus.OfflineError("x", isOffline = false).isAssertive)
    }

    @Test
    fun `only an idle or a failed ask may be sent again`() {
        assertTrue(AskStatus.Idle.canSubmit)
        assertTrue(AskStatus.OfflineError("x", true).canSubmit)
        assertFalse(AskStatus.Sending().canSubmit)
        assertFalse(AskStatus.Sent("Asked.").canSubmit)
        assertFalse(AskStatus.Approved("Yes.").canSubmit)
        assertFalse(AskStatus.Denied().canSubmit)
    }

    @Test
    fun `a success is sent, and so is an ask the family already has`() {
        val sent = AskStatus.fromResult(Result.success(Unit))
        assertTrue(sent is AskStatus.Sent)
        assertEquals("Sent", sent.statusPrefix)
        assertEquals("A parent will see your request on the family page.", sent.statusMessage)

        val conflict = AskStatus.fromResult(Result.failure<Unit>(ApiException(ApiError.CONFLICT_STATE, "PT409")))
        assertTrue("a duplicate ask is not a failure: the family has it", conflict is AskStatus.Sent)
        assertTrue(conflict.statusMessage.contains("already waiting"))
        assertFalse(conflict.canSubmit)
    }

    @Test
    fun `an offline phone is told apart from a server that refused`() {
        val offline =
            AskStatus.fromResult(Result.failure<Unit>(UnknownHostException("api.example.invalid")))
        assertTrue(offline is AskStatus.OfflineError)
        assertTrue("a name lookup that never answered is an offline phone", (offline as AskStatus.OfflineError).isOffline)

        val timeout = AskStatus.fromResult(Result.failure<Unit>(SocketTimeoutException("timeout")))
        assertTrue((timeout as AskStatus.OfflineError).isOffline)

        val refusedError = ApiException(ApiError.RATE_LIMITED, "PT429")
        val refused = AskStatus.fromResult(Result.failure<Unit>(refusedError))
        assertTrue(refused is AskStatus.OfflineError)
        assertFalse(
            "ApiException is an IOException; a rate limit is not a phone with no signal",
            (refused as AskStatus.OfflineError).isOffline,
        )
        assertEquals(ErrorText.forTimeRequest(refusedError), refused.statusMessage)

        val unknown = AskStatus.fromResult(Result.failure<Unit>(IllegalStateException("not paired")))
        assertTrue(unknown is AskStatus.OfflineError)
        assertFalse((unknown as AskStatus.OfflineError).isOffline)
    }

    @Test
    fun `every failure says the limit still applies, and names no server code`() {
        val failures =
            listOf(
                ApiException(ApiError.RATE_LIMITED, "RATE_LIMITED"),
                ApiException(ApiError.UNAUTHENTICATED, "UNAUTHENTICATED"),
                ApiException(ApiError.VALIDATION_FAILED, "VALIDATION_FAILED"),
                ApiException(ApiError.UNKNOWN, "UNKNOWN"),
                UnknownHostException("api.example.invalid"),
                SocketTimeoutException("timeout"),
                IOException("connection reset"),
                IllegalStateException("not paired"),
                null,
            )

        for (error in failures) {
            val status = AskStatus.fromResult(Result.failure<Unit>(error ?: IllegalStateException("null")))

            assertTrue("no sentence for ${error?.javaClass?.simpleName}", status is AskStatus.OfflineError)
            val sentence = status.statusMessage
            assertTrue("${error?.javaClass?.simpleName}: $sentence", sentence.contains("limit still applies"))
            assertFalse("$sentence leaks a server code", sentence.contains("PT4"))
            assertFalse("$sentence names a host", sentence.contains("api.example"))
            assertFalse("$sentence leaks an exception", sentence.contains("IllegalStateException"))
        }
    }

    @Test
    fun `the button's word follows the status`() {
        assertEquals("Ask for 15 more minutes", BlockRequestUiState().primaryButtonLabel)
        assertEquals("Ask for 30 more minutes", BlockRequestUiState(selectedMinutes = 30).primaryButtonLabel)
        assertEquals("Ask for 60 more minutes", BlockRequestUiState(selectedMinutes = 60).primaryButtonLabel)
        assertEquals("Try again", BlockRequestUiState(status = AskStatus.OfflineError("x", true)).primaryButtonLabel)
        assertEquals("Sending…", BlockRequestUiState(status = AskStatus.Sending()).primaryButtonLabel)
        assertEquals("Request sent", BlockRequestUiState(status = AskStatus.Sent("x")).primaryButtonLabel)
        assertEquals("Time added", BlockRequestUiState(status = AskStatus.Approved("x")).primaryButtonLabel)
        assertEquals("Request answered", BlockRequestUiState(status = AskStatus.Denied()).primaryButtonLabel)
        val thirtySending = AskStatus.Sending.forMinutes(30)
        val sixtySending = AskStatus.Sending.forMinutes(60)
        assertTrue(thirtySending.statusMessage.contains("30 more minutes"))
        assertTrue(sixtySending.statusMessage.contains("60 more minutes"))
    }

    @Test
    fun `a failed ask keeps the child's reason`() {
        val chosen =
            BlockRequestUiState(selectedReason = com.jeffers.phonediary.ui.R.string.block_reason_homework)
                .withStatus(AskStatus.OfflineError("Offline.", isOffline = true))

        assertTrue("a failed ask must be retryable", chosen.canSubmit)
        assertEquals(com.jeffers.phonediary.ui.R.string.block_reason_homework, chosen.selectedReason)
        assertTrue("and the reason may be changed before the retry", chosen.showsReasonSelector)
    }
}
