package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pairing screen used to show the server's word — `NOT_FOUND` — to a parent holding
 * her daughter's phone. These tests pin two things: every failure has a sentence, and no
 * sentence leaks the code that produced it.
 */
class ErrorTextTest {

    private fun sentence(error: ApiError) = ErrorText.forPairing(ApiException(error, error.name))

    @Test
    fun `every refusal has its own sentence`() {
        val sentences = ApiError.entries.map { sentence(it) }
        assertEquals("each error needs text of its own", ApiError.entries.size, sentences.toSet().size)
        assertTrue("a sentence must explain, not label", sentences.all { it.length > 25 })
    }

    @Test
    fun `no sentence leaks the server's vocabulary`() {
        for (error in ApiError.entries) {
            val text = sentence(error)
            assertFalse("$error leaked a PT code: $text", text.contains("PT4"))
            assertFalse("$error leaked a constant: $text", text.contains("NOT_FOUND"))
            assertFalse("$error leaked a constant: $text", text.contains("CONFLICT"))
            assertFalse("$error leaked a constant: $text", text.contains("VALIDATION"))
        }
    }

    @Test
    fun `what a parent needs at the pairing screen`() {
        assertTrue(sentence(ApiError.NOT_FOUND).contains("code", ignoreCase = true))
        assertTrue(sentence(ApiError.EXPIRED).contains("expired", ignoreCase = true))
        assertTrue(sentence(ApiError.VALIDATION_FAILED).contains("8 characters"))
    }

    @Test
    fun `an unknown failure still says something, rather than throwing`() {
        assertTrue(ErrorText.forPairing(null).isNotBlank())
        assertTrue(ErrorText.forPairing(IllegalStateException("boom")).isNotBlank())
    }

    @Test
    fun `renaming has its own reasons`() {
        assertEquals(
            "Give the phone a name of 1 to 60 characters.",
            ErrorText.forRename(ApiException(ApiError.VALIDATION_FAILED, "VALIDATION_FAILED")),
        )
        assertTrue(ErrorText.forRename(null).contains("wasn't saved"))
    }
}
