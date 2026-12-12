package com.jeffers.phonediary.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The sentences a child reads after the family's rules change.
 *
 * Two failure modes are worth more than the happy path: announcing a rule that did not
 * change (the child goes looking for a difference that is not there), and describing a
 * change in a field name rather than in the words the family uses.
 */
class PolicyChangeSummaryTest {
    private fun body(
        apps: String = "[]",
        ownerFields: String = "",
        bedtime: String? = null,
    ): String {
        // Bedtime belongs *inside* device_owner — the real document keeps it there, and a
        // helper that put it beside the block would test a shape no phone ever receives.
        val trimmed = ownerFields.trim()
        val fields = trimmed.removePrefix("{").removeSuffix("}").takeIf(String::isNotBlank)
        val parts = listOfNotNull(fields, bedtime?.let { "\"bedtime\":$it" })
        val owner = parts.joinToString(",", prefix = "{", postfix = "}")
        return "{\"rules\":{\"apps\":$apps,\"exceptions\":[{\"kind\":\"emergency_calling\"}]},\"device_owner\":$owner}"
    }

    @Test
    fun `an unchanged policy says nothing`() {
        val same = body(apps = """[{"package":"com.example.game","daily_budget_seconds":1800}]""")
        assertEquals(emptyList<String>(), PolicyChangeSummary.describe(same, same))
    }

    @Test
    fun `a first policy explains itself rather than listing every rule`() {
        val sentences =
            PolicyChangeSummary.describe(
                null,
                body(bedtime = """{"start":"21:00","end":"07:00"}"""),
            )
        assertEquals("The family's rules are now on this phone.", sentences.first())
        assertTrue(sentences.any { it.contains("Bedtime is 21:00 to 07:00") })
    }

    @Test
    fun `a moved bedtime is named with the new time`() {
        val before = body(bedtime = """{"start":"21:00","end":"07:00"}""")
        val after = body(bedtime = """{"start":"21:30","end":"07:00"}""")
        assertEquals(listOf("Bedtime moved to 21:30 to 07:00."), PolicyChangeSummary.describe(before, after))
    }

    @Test
    fun `turning bedtime off is a sentence, not a silence`() {
        val before = body(bedtime = """{"start":"21:00","end":"07:00"}""")
        assertEquals(listOf("Bedtime was turned off."), PolicyChangeSummary.describe(before, body()))
    }

    @Test
    fun `a new limit names the app the child calls it`() {
        val before = body()
        val after = body(apps = """[{"package":"com.example.chat","daily_budget_seconds":1800}]""")
        assertEquals(
            listOf("Messages now has 30 minutes a day."),
            PolicyChangeSummary.describe(before, after, labelOf = { "Messages" }),
        )
    }

    @Test
    fun `a changed limit and a lifted limit are different sentences`() {
        val before = body(apps = """[{"package":"com.example.chat","daily_budget_seconds":1800}]""")
        val changed = body(apps = """[{"package":"com.example.chat","daily_budget_seconds":3600}]""")
        val lifted = body()

        assertEquals(
            listOf("Messages now has 60 minutes a day."),
            PolicyChangeSummary.describe(before, changed, labelOf = { "Messages" }),
        )
        assertEquals(
            listOf("Messages is no longer limited."),
            PolicyChangeSummary.describe(before, lifted, labelOf = { "Messages" }),
        )
    }

    @Test
    fun `new-app quarantine and debugging are described in a family's words`() {
        val before = body(ownerFields = "{\"lock_debugging\":true,\"quarantine\":{\"enabled\":true}}")
        val after = body(ownerFields = "{\"lock_debugging\":false,\"quarantine\":{\"enabled\":false}}")
        val sentences = PolicyChangeSummary.describe(before, after)
        assertTrue(sentences.contains("Debugging is allowed again."))
        assertTrue(sentences.contains("Newly installed apps no longer wait for approval."))
    }

    @Test
    fun `a long list of changes is capped so the notice stays a notice`() {
        val before =
            body(
                ownerFields = "{\"lock_debugging\":true,\"lock_tethering\":true,\"auto_update\":true,\"hardening_profile\":\"standard\"}",
                bedtime = "{\"start\":\"21:00\",\"end\":\"07:00\"}",
            )
        val after =
            body(
                ownerFields = "{\"lock_debugging\":false,\"lock_tethering\":false,\"auto_update\":false,\"hardening_profile\":\"strict\"}",
            )
        val sentences = PolicyChangeSummary.describe(before, after)
        assertEquals(PolicyChangeSummary.MAX_SENTENCES, sentences.size)
        for (sentence in sentences) {
            assertTrue(sentence.endsWith("."))
            assertTrue(sentence.length > 15)
        }
    }

    @Test
    fun `limits are read from the document as seconds, and a missing budget is not a limit`() {
        val budgets =
            PolicyChangeSummary.budgets(
                body(apps = """[{"package":"com.example.a","daily_budget_seconds":600},{"package":"com.example.b"}]"""),
            )
        assertEquals(mapOf("com.example.a" to 600), budgets)
        assertEquals(emptyMap<String, Int>(), PolicyChangeSummary.budgets("not json"))
    }
}
