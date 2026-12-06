package com.jeffers.phonediary.guard

import com.jeffers.phonediary.R
import com.jeffers.phonediary.data.ApiError
import com.jeffers.phonediary.data.ApiException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * The block screen's per-block state, without an Android runtime.
 *
 * `BlockActivity` is `singleInstance`, so a second block arrives on the same instance and
 * every value here can outlive the block it describes. Two things cannot be left to a
 * device test: that a new block keeps nothing from the one before it, and that a failed ask
 * can be tried again while a waiting one cannot.
 */
class BlockSessionTest {
    private val chat =
        BlockRequest(packageName = "com.example.chat", budgetSeconds = 60, usedSeconds = 60)

    @Test
    fun `a second block keeps nothing from the first`() {
        val used =
            BlockSession(request = chat)
                .withReason(R.string.block_reason_homework)
                .asking("Asking…")
                .asked("Asked. A parent will see it on the family page.")
        val game =
            BlockRequest(
                packageName = "com.example.game",
                budgetSeconds = 960,
                usedSeconds = 2641,
            )

        val next = used.nextBlock(game)

        assertEquals(game, next.request)
        assertNull("the first block's chip followed the child", next.reason)
        assertEquals(AskStatus.Idle, next.status)
        assertEquals(BlockSession(request = game), next)
    }

    @Test
    fun `a failure is cleared by the next block, not carried into it`() {
        val failed =
            BlockSession(request = chat, reason = R.string.block_reason_reading)
                .failed(ApiException(ApiError.RATE_LIMITED, "RATE_LIMITED"))

        val next = failed.nextBlock(chat.copy(usedSeconds = 120))

        assertEquals(AskStatus.Idle, next.status)
        assertNull(next.status.sentence)
        assertNull(next.reason)
    }

    @Test
    fun `tapping the chosen chip again clears it`() {
        val chosen = BlockSession().withReason(R.string.block_reason_music)

        assertEquals(R.string.block_reason_music, chosen.reason)
        assertNull(chosen.withReason(null).reason)
    }

    @Test
    fun `a request in flight or waiting cannot be sent twice`() {
        assertTrue(AskStatus.Idle.canAsk)
        assertFalse(AskStatus.Asking("Asking…").canAsk)
        assertFalse(AskStatus.Waiting("Asked.").canAsk)
    }

    @Test
    fun `a failure keeps the reason and offers another try`() {
        val failed =
            BlockSession(request = chat, reason = R.string.block_reason_reading)
                .failed(ApiException(ApiError.RATE_LIMITED, "RATE_LIMITED"))

        assertTrue("a failed ask must be retryable", failed.status.canAsk)
        assertEquals(R.string.block_reason_reading, failed.reason)
    }

    @Test
    fun `each status says its own words`() {
        assertNull(AskStatus.Idle.sentence)
        assertEquals("Asking…", BlockSession().asking("Asking…").status.sentence)
        assertEquals("Asked.", BlockSession().asked("Asked.").status.sentence)
        assertEquals("Nope.", BlockSession(status = AskStatus.Failed("Nope.")).status.sentence)
    }

    /**
     * Every failure the ask path can produce ends by saying the limit still applies: a
     * failed ask must never read as permission to keep using the app.
     */
    @Test
    fun `every failure says the limit still applies, and names no server code`() {
        val failures =
            listOf(
                ApiException(ApiError.RATE_LIMITED, "RATE_LIMITED"),
                ApiException(ApiError.CONFLICT_STATE, "CONFLICT_STATE"),
                ApiException(ApiError.UNAUTHENTICATED, "UNAUTHENTICATED"),
                ApiException(ApiError.VALIDATION_FAILED, "VALIDATION_FAILED"),
                ApiException(ApiError.UNKNOWN, "UNKNOWN"),
                UnknownHostException("api.example.invalid"),
                SocketTimeoutException("timeout"),
                IllegalStateException("not paired"),
                null,
            )

        for (error in failures) {
            val sentence = BlockSession().failed(error).status.sentence

            assertNotNull("no sentence for ${error?.javaClass?.simpleName}", sentence)
            assertTrue("${error?.javaClass?.simpleName}: $sentence", sentence!!.contains("limit still applies"))
            assertFalse("$sentence leaks a server code", sentence.contains("PT4"))
            assertFalse("$sentence names a host", sentence.contains("api.example"))
            assertFalse("$sentence leaks an exception", sentence.contains("IllegalStateException"))
        }
    }
}
