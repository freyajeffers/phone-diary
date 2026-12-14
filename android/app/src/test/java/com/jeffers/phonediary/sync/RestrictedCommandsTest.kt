package com.jeffers.phonediary.sync

import com.jeffers.phonediary.data.CommandEnvelope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The safety commands: the rules that hold before any Android object is touched (R9-SM-01,
 * R9-CR-03, R10-ADV8-04).
 *
 * Three things are asserted here rather than on a device. A stop, a lock and a wipe all refuse an
 * unsigned command, which is the one rule they share and the one a forged row would try to skip.
 * Each of the four kinds is a document the envelope can verify on its own, so the tag cannot be
 * swapped for another kind. And every receipt these commands write is a word the server knows —
 * a receipt the database refuses takes the whole sync batch with it.
 */
class RestrictedCommandsTest {
    private val safetyKinds =
        listOf(
            RestrictedCommands.KIND_EMERGENCY_STOP,
            RestrictedCommands.KIND_RESUME_COLLECTION,
            RestrictedCommands.KIND_REMOTE_LOCK,
            RestrictedCommands.KIND_REMOTE_WIPE,
        )

    @Test
    fun `an unsigned safety command is refused and a signed one is not`() {
        assertEquals(RestrictedCommands.REASON_UNSIGNED, RestrictedCommands.signatureRefusal(false))
        assertNull(RestrictedCommands.signatureRefusal(true))
    }

    @Test
    fun `every safety kind is one the command envelope can verify`() {
        safetyKinds.forEach { kind ->
            val domain = CommandEnvelope.domain(kind)
            assertNotNull("$kind is not a known command kind", domain)
            assertEquals("PD_CMD_V1|$kind\u0000", domain)
        }
    }

    @Test
    fun `the safety kinds sign as four different documents`() {
        val domains = safetyKinds.map { CommandEnvelope.domain(it) }

        assertEquals("a stop must not verify as a pause, a lock or a wipe", safetyKinds.size, domains.toSet().size)
    }

    @Test
    fun `every synced receipt is a word the server's vocabulary knows`() {
        val vocabulary = serverVocabulary()
        val receipts = receiptLiterals()

        assertTrue("expected receipts to be read from the sources", receipts.size >= 6)
        receipts.forEach { receipt ->
            assertTrue("$receipt is not in event_type_allowed, so the whole batch would be refused", receipt in vocabulary)
        }
    }

    /**
     * The synced receipt types the restricted commands write.
     *
     * The convention the two namespaces follow: a `DO_`-prefixed word is a local `CaptureLog`
     * receipt and never leaves the phone, and everything else in capitals is an event the server
     * stores. This is what makes the scan above precise rather than a search for capital letters.
     */
    private fun receiptLiterals(): List<String> {
        // Test working directory is `:app`'s project dir (`android/app`), so a sibling module is
        // one hop up and the repository root — where the migrations live — is two.
        val sources =
            listOf(
                "src/main/java/com/jeffers/phonediary/sync/RestrictedCommands.kt",
                "../feature-admin/src/main/java/com/jeffers/phonediary/admin/DeviceOwnerRemoteActions.kt",
                "../feature-admin/src/main/java/com/jeffers/phonediary/admin/WipeCancelActivity.kt",
            )
        return sources
            .flatMap { path ->
                // A lint suppressor is not a receipt: `@Suppress("DEPRECATION")` is a capitalised
                // string literal in the same file, and reading it as an event type would fail
                // this scan for a reason that has nothing to do with the vocabulary.
                val text = File(path).readText().replace(SUPPRESS, "")
                Regex("\"([A-Z][A-Z0-9_]{3,})\"")
                    .findAll(text)
                    .map { match -> match.groupValues[1] }
                    .filterNot { it.startsWith("DO_") }
                    .toList()
            }.distinct()
    }

    /** The words inside the newest `event_type_allowed` body. */
    private fun serverVocabulary(): Set<String> {
        val sql =
            File(
                "../../supabase/migrations/20261212120000_s0_4a2b_restricted_commands.sql",
            ).readText()
        val body =
            Regex("function public\\.event_type_allowed.*?as \\$\\$(.*?)\\$\\$;", RegexOption.DOT_MATCHES_ALL)
                .find(sql)
                ?.groupValues
                ?.get(1)
                ?: error("event_type_allowed was not found in the migration")
        return Regex("'([A-Z][A-Z0-9_]+)'").findAll(body).map { it.groupValues[1] }.toSet()
    }

    private companion object {
        /** `@Suppress("…")` and its arguments, removed before the receipt scan. */
        val SUPPRESS = Regex("""@Suppress\([^)]*\)""")
    }
}
