package com.jeffers.phonediary.data

import com.jeffers.phonediary.backup.RestoreGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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

    // ------------------------------------------------------------ restore codes (T44)

    @Test
    fun `a restore code that cannot be used names the three ways it stops working`() {
        // The server answers an expired code, a spent code and a code that never existed with
        // one refusal, on purpose — distinguishing them would tell a stranger which half of a
        // guess was right. So the sentence has to carry all three plus the one action.
        val text = ErrorText.forRestore(ApiException(ApiError.NOT_FOUND, "NOT_FOUND"))

        assertTrue("a code expires: $text", text.contains("15 minutes"))
        assertTrue("a code is spent: $text", text.contains("once"))
        assertTrue("a code belongs to a phone: $text", text.contains("this phone"))
        assertTrue("and it must say what to do: $text", text.contains("ask a parent", ignoreCase = true))
        assertFalse(text.contains("NOT_FOUND"))
        assertFalse(text.contains("PT4"))
    }

    @Test
    fun `the restore sentence is not the pairing sentence`() {
        // forRestore exists to answer for the code the restore screen was handed; if it said
        // exactly what the import table already says, the second entry point would be a
        // rename rather than a repair.
        assertNotEquals(
            ErrorText.forImport(ApiException(ApiError.NOT_FOUND, "NOT_FOUND")),
            ErrorText.forRestore(ApiException(ApiError.NOT_FOUND, "NOT_FOUND")),
        )
    }

    @Test
    fun `a sentence the restore gate wrote is shown unchanged`() {
        val spoken =
            RestoreGate.CodeUnusable(
                "A restore code is 10 characters and is read off the portal. " +
                    "Check it against the screen and try again.",
            )

        assertEquals(spoken.message, ErrorText.forRestore(spoken))
    }

    @Test
    fun `everything else on the restore path keeps the import table's words`() {
        // One table reachable from two entry points. A second copy of these sentences would
        // be a second place for the same refusals to drift apart.
        for (error in ApiError.entries.filter { it != ApiError.NOT_FOUND }) {
            assertEquals(
                error.name,
                ErrorText.forImport(ApiException(error, "PT${error.name}")),
                ErrorText.forRestore(ApiException(error, "PT${error.name}")),
            )
        }
        val platform = RuntimeException("open failed: ENOENT (No such file or directory)")
        assertEquals(ErrorText.forImport(platform), ErrorText.forRestore(platform))
    }
}
