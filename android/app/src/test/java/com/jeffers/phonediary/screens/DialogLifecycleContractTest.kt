package com.jeffers.phonediary.screens

import com.jeffers.phonediary.allMainSources
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R12-AN-02: the dialog lifecycle rules a source scan can hold.
 *
 * The window defences are tested where they run (`DialogWindowGuardTest`), but two of this
 * card's rules are structural rather than behavioural: no dialog may be constructed from an
 * application context, and a dialog's open flag may not outlive the screen that owns it. Both
 * are visible in the source, and neither would fail a render test that only checked the dialog
 * looked right.
 */
class DialogLifecycleContractTest {
    private fun dialogFiles(): List<File> =
        allMainSources().filter { file ->
            Regex("""\b(AlertDialog|BasicAlertDialog|Dialog)\s*[({]""").containsMatchIn(codeOnly(file.readText()))
        }

    /** The text of the brace-delimited block that starts at [start] (a `{` index). */
    private fun block(
        code: String,
        start: Int,
    ): String {
        var depth = 0
        for (index in start until code.length) {
            when (code[index]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return code.substring(start, index + 1)
                }
            }
        }
        return code.substring(start)
    }

    @Test
    fun `no dialog is constructed from the application context`() {
        // A dialog remembers its context; one built from the application context keeps it for
        // the life of the process, and has no activity token to put its window under. The
        // guard refuses it at show time, and this refuses to let it be written at all.
        val offenders =
            dialogFiles().filter { file ->
                Regex("""applicationContext|getApplication\s*\(""").containsMatchIn(codeOnly(file.readText()))
            }
        assertTrue("a dialog is built from an application context: $offenders", offenders.isEmpty())
    }

    @Test
    fun `the secure dialog helper checks the window before trusting it`() {
        val helper = codeOnly(mainSource("java/com/jeffers/phonediary/screens/SecureDialogs.kt"))
        assertTrue(
            "overlay hiding without a token check trusts whatever window it is handed",
            helper.contains("DialogWindowGuard.harden("),
        )
        assertTrue(
            "a window that fails the check must dismiss via onSecurityFailure instead of hiding rootView",
            helper.contains("onSecurityFailure") && !helper.contains("View.GONE"),
        )
        assertTrue("the screenshot half is the dialog properties", helper.contains("SecureFlagPolicy.SecureOn"))
    }

    @Test
    fun `the open flag of a dialog is cleared when the screen stops`() {
        val helper = codeOnly(mainSource("java/com/jeffers/phonediary/screens/SecureDialogs.kt"))
        assertTrue("the flag must survive a rotation", helper.contains("rememberSaveable"))
        // ON_STOP, not repeatOnLifecycle: its block is suspended when the lifecycle leaves
        // STARTED, so code after it never runs on the way to the background.
        assertTrue("and be cleared on the way to the background", helper.contains("Lifecycle.Event.ON_STOP"))
        assertTrue(
            "a suspended block cannot clear the flag",
            !helper.contains("repeatOnLifecycle"),
        )
    }

    @Test
    fun `no dialog is gated on a flag kept in plain remember`() {
        // The shape that re-shows after state loss:
        //   var open by remember { mutableStateOf(false) }
        //   if (open) { AlertDialog(...) }
        // A flag from `rememberDialogOpenState()` reads as `val open = state.isOpen`, so it
        // never matches the first pattern. Only flags whose branch actually shows a dialog
        // count: a checkbox or an inline sheet is not a window that outlives its screen.
        val offending =
            dialogFiles().flatMap { file ->
                val code = codeOnly(file.readText())
                Regex("""(?:var|val)\s+(\w+)\s+by\s+remember\s*\{\s*mutableStateOf\s*\(\s*(?:true|false)\s*\)""")
                    .findAll(code)
                    .filter { match ->
                        val flag = match.groupValues[1]
                        Regex("""if\s*\(\s*$flag\s*\)\s*\{""").findAll(code).any { gate ->
                            Regex("""\b(AlertDialog|BasicAlertDialog|Dialog)\s*[({]""")
                                .containsMatchIn(block(code, gate.range.last))
                        }
                    }.map { "${file.name}: ${it.groupValues[1]}" }
                    .toList()
            }
        assertTrue("a dialog flag kept in plain remember re-shows after state loss: $offending", offending.isEmpty())
    }
}
