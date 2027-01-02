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
    fun `each normalized restore failure keeps its own sentence through forRestore`() {
        // One state per way a restore can be refused, and no two states may share a
        // sentence: if they did, the screen could not tell a mistyped code from a file
        // this phone did not write, which is the whole difference between fixing one
        // and asking for a new code.
        val failures =
            listOf(
                RestoreGate.CodeUnusable(
                    "A restore code is 10 characters and is read off the portal. " +
                        "Check it against the screen and try again.",
                ),
                RestoreGate.Unverified(
                    "The server doesn't recognise this file as one this phone wrote, so " +
                        "nothing was restored. Nothing on this phone was changed.",
                ),
                RestoreGate.UnusableResponse(
                    "The server answered the restore without saying which device it is for. " +
                        "Ask a parent for a new code — nothing on this phone was changed.",
                ),
            )

        val sentences = failures.map { ErrorText.forRestore(it) }
        assertEquals(
            "each restore state should resolve to its own sentence",
            failures.size,
            sentences.toSet().size,
        )
        for ((failure, text) in failures.zip(sentences)) {
            assertEquals("${failure::class.simpleName} should show its own sentence", failure.message, text)
            assertTrue("$text should be a sentence, not a label", text.length > 25)
            assertFalse("$text leaked a server constant", text.contains("NOT_FOUND") || text.contains("PT4"))
        }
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

    // ------------------------------------------------------------ recovery codes

    /**
     * Each refusal the server can send for a recovery code has its own sentence, and none
     * of them tells the parent to remove the device: that would destroy the continuity the
     * code exists to restore.
     */
    @Test
    fun `every recovery refusal has its own sentence`() {
        val sentences = RecoveryRefusal.entries.map { ErrorText.forRecovery(it) }
        assertEquals(
            "each refusal needs text of its own",
            RecoveryRefusal.entries.size,
            sentences.toSet().size,
        )
        assertTrue("a sentence must explain, not label", sentences.all { it.length > 25 })
        for (text in sentences) {
            assertFalse("$text leaked a server token", text.contains("install_id") || text.contains("CROSS_FAMILY"))
            assertFalse("$text must not suggest removing the device", text.contains("remove the device"))
        }
    }

    @Test
    fun `a recovery refusal says what to do, per cause`() {
        assertTrue(ErrorText.forRecovery(RecoveryRefusal.EXPIRED).contains("expired"))
        assertTrue(ErrorText.forRecovery(RecoveryRefusal.REVOKED_OR_SUPERSEDED).contains("replaced"))
        assertTrue(ErrorText.forRecovery(RecoveryRefusal.CONSUMED).contains("already been used"))
        assertTrue(
            ErrorText.forRecovery(RecoveryRefusal.INSTALL_ID_NOT_THIS_DEVICE).contains("different phone"),
        )
        assertTrue(ErrorText.forRecovery(RecoveryRefusal.INSTALL_ID_MISMATCH).contains("install record"))
    }

    @Test
    fun `a typed refusal arrives as its own sentence through the failure`() {
        assertEquals(
            ErrorText.forRecovery(RecoveryRefusal.EXPIRED),
            ErrorText.forRecovery(RecoveryRefused(RecoveryRefusal.EXPIRED)),
        )
    }

    @Test
    fun `a transport failure on recovery still says something`() {
        assertTrue(ErrorText.forRecovery(null).isNotBlank())
        assertTrue(ErrorText.forRecovery(IllegalStateException("boom")).isNotBlank())
    }

    @Test
    fun `export failures never leak raw exception messages`() {
        val text = ErrorText.forExport(IllegalStateException("open failed: ENOENT /data/secret"))
        assertTrue(text.isNotBlank())
        assertFalse("raw exception text leaked: $text", text.contains("ENOENT"))
        assertFalse("raw exception path leaked: $text", text.contains("/data/secret"))
        assertTrue(ErrorText.forExport(null).isNotBlank())
    }
}
