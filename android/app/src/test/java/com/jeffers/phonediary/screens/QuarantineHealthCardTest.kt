package com.jeffers.phonediary.screens

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.data.QueueQuarantine
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.pairedHomeSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the child is told when the queue is holding rows the server refused.
 *
 * The state is a fact about their own diary, so the wording is a contract, not decoration:
 * it must say that the rows were kept, that the family was told, and never imply the child
 * can fix it by doing something. Asserted here rather than only on a screen so a copy change
 * that quietly turns "kept on this phone" into "lost" fails the JVM gate.
 */
class QuarantineHealthCardTest {
    private val pairedSource = codeOnly(pairedHomeSource())
    private val cardSource = codeOnly(mainSource("java/com/jeffers/phonediary/screens/QuarantineHealthCard.kt"))

    private fun health(
        state: String = QueueQuarantine.QUARANTINED,
        streak: Int = 1,
        letters: Int = 2,
    ) = QueueQuarantine.Health(state = state, streak = streak, letters = letters)

    @Test
    fun `a healthy queue has nothing to say`() {
        assertNull(QuarantineHealthCopy.forHealth(QueueQuarantine.Health()))
        assertNull(
            "the state is what gates the card, not the count of old letters",
            QuarantineHealthCopy.forHealth(health(state = QueueQuarantine.HEALTHY, letters = 5)),
        )
    }

    @Test
    fun `the sentence says the rows were kept and the family was told`() {
        val copy = QuarantineHealthCopy.forHealth(health())!!

        assertEquals("Some of your diary could not be sent", copy.title)
        assertTrue(copy.sentence.contains("kept"))
        assertTrue(copy.sentence.contains("instead of deleting"))
        assertTrue(copy.sentence.contains("told your family"))
        assertTrue(copy.sentence.contains("2 entries"))
        assertTrue("no round-trip advice: there is nothing for the child to do", !copy.sentence.contains("try"))
    }

    @Test
    fun `one entry reads as one, and a streak says so`() {
        val one = QuarantineHealthCopy.forHealth(health(letters = 1))!!
        assertTrue(one.sentence.contains("1 entry"))
        assertTrue("a single pass has no streak sentence", !one.sentence.contains("in a row"))

        val repeated = QuarantineHealthCopy.forHealth(health(streak = 3))!!
        assertTrue(repeated.sentence.contains("3 check-ins in a row"))
    }

    @Test
    fun `the card is drawn only for the quarantined state, and the screen draws it`() {
        assertTrue(functionBody(cardSource, "fun QuarantineHealthCard(").contains("forHealth(health) ?: return"))
        assertTrue(pairedSource.contains("QuarantineHealthCard("))
        assertTrue(pairedSource.contains("quarantineHealth()"))
    }
}
