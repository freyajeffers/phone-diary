package com.jeffers.phonediary.screens

import com.jeffers.phonediary.allMainSources
import com.jeffers.phonediary.codeOnly
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R12-AN-02: a dialog's content is never written to the log.
 *
 * A dialog shows a code, a QR, a consent sentence or a file path, and the log is the one place
 * that content outlives the window: logcat is readable by bug reporters, crash collectors and
 * anyone holding the phone with a cable. The rule is checked per dialog file rather than
 * per call site, because a log added anywhere in the file can print a dialog's state.
 */
class DialogLoggingContractTest {
    /** A dialog file, by the same test the other dialog contracts use. */
    private fun dialogFiles(): List<File> =
        allMainSources().filter { file ->
            val code = codeOnly(file.readText())
            Regex("""\b(AlertDialog|BasicAlertDialog|PdScrollableDialog|Dialog)\s*[({]""").containsMatchIn(code)
        }

    @Test
    fun `a dialog file does not log`() {
        val offenders =
            dialogFiles().filter { file ->
                val code = codeOnly(file.readText())
                Regex("""\b(?:Log\.[dviwe]|println|printStackTrace)\s*\(""").containsMatchIn(code)
            }
        assertTrue("a dialog file writes to the log: $offenders", offenders.isEmpty())
    }
}
