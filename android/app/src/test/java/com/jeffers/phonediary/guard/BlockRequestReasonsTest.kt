package com.jeffers.phonediary.guard

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The five answers a child can tap, and the note they become.
 *
 * The words are the feature: a chip that reads like a form field is a chip nobody taps,
 * and the label is also what the parent's "They said" column shows. So the order is read
 * from the object and the words are read from `strings.xml` — the same file the phone
 * reads — rather than from a second copy in this test that could drift from either.
 */
class BlockRequestReasonsTest {
    private val source = codeOnly(mainSource("java/com/jeffers/phonediary/guard/BlockRequestReasons.kt"))
    private val strings = readStrings()

    private fun readStrings(): Map<String, String> {
        val candidates =
            listOf(
                File("src/main/res/values/strings.xml"),
                File("android/app/src/main/res/values/strings.xml"),
            )
        val file = candidates.firstOrNull { it.isFile }
        requireNotNull(file) { "strings.xml not found from ${File("").absoluteFile}" }
        val pattern = Regex("<string name=\"([^\"]+)\">(.*?)</string>", RegexOption.DOT_MATCHES_ALL)
        return pattern
            .findAll(file.readText())
            .associate { match -> match.groupValues[1] to match.groupValues[2].trim() }
    }

    @Test
    fun `the five reasons are offered in the order the plan pins`() {
        val referenced =
            Regex("""R\.string\.(block_reason_\w+)""")
                .findAll(source)
                .map { it.groupValues[1] }
                .toList()

        assertEquals(
            listOf(
                "block_reason_homework",
                "block_reason_message",
                "block_reason_music",
                "block_reason_reading",
                "block_reason_almost_done",
            ),
            referenced,
        )
        assertEquals(referenced.size, BlockRequestReasons.presets.size)
    }

    @Test
    fun `each reason is the words a child and a parent both read`() {
        val expected =
            mapOf(
                "block_reason_homework" to "Homework",
                "block_reason_message" to "Finishing a message",
                "block_reason_music" to "Listening to music",
                "block_reason_reading" to "Reading",
                "block_reason_almost_done" to "Almost done",
            )

        for ((name, label) in expected) {
            assertEquals("strings.xml is missing or reworded $name", label, strings[name])
        }
    }

    @Test
    fun `no reason chip in strings xml is unreachable`() {
        // block_reason_label is the line above the chips, not a chip.
        val declared = strings.keys.filter { it.startsWith("block_reason_") && it != "block_reason_label" }

        assertEquals(BlockRequestReasons.presets.size, declared.size)
        for (name in declared) {
            assertTrue("$name is declared but no chip offers it", source.contains("R.string.$name"))
        }
    }

    @Test
    fun `a note is the tapped label, trimmed, and inside the server's ceiling`() {
        assertNull(BlockRequestReasons.noteFor(null))
        assertNull("an all-space note is no note", BlockRequestReasons.noteFor("   "))
        assertNull(BlockRequestReasons.noteFor("\n\t "))
        assertEquals("Homework", BlockRequestReasons.noteFor("  Homework\n"))
        assertEquals("Finishing a message", BlockRequestReasons.noteFor("Finishing a message"))
    }

    @Test
    fun `a note can never be longer than the column the server keeps`() {
        // time_requests.note is `length(note) <= 200`; past it the request is refused, not
        // shortened, so the phone trims before sending rather than after being refused.
        assertEquals(200, BlockRequestReasons.NOTE_LIMIT)
        assertEquals(BlockRequestReasons.NOTE_LIMIT, BlockRequestReasons.noteFor("x".repeat(500))?.length)
    }

    @Test
    fun `the reason line above the chips is one calm question`() {
        val label = strings["block_reason_label"] ?: error("strings.xml has no block_reason_label")

        assertFalse("the question shouts: $label", label.contains("!"))
        assertTrue("the question is blank", label.isNotBlank())
        assertTrue("the chips are optional and the line must say so", label.contains("(optional)"))
    }

    @Test
    fun `the ask button says how many minutes it asks for`() {
        val state = codeOnly(mainSource("java/com/jeffers/phonediary/guard/BlockRequestUiState.kt"))

        assertTrue(
            "the button must name the number it asks for",
            state.contains("\"Ask for \$BLOCK_REQUEST_MINUTES more minutes\""),
        )
        assertTrue(
            "the number is one constant, so the button and the request cannot disagree",
            state.contains("internal const val BLOCK_REQUEST_MINUTES = 15"),
        )
    }
}
