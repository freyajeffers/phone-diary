package com.jeffers.phonediary.admin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The date a child's phone stops being managed, read out of the signed policy.
 *
 * The one thing this must never do is show a date it could not read. A child reading "this
 * phone stops being managed on [garbage]" is being told something the family never signed,
 * and a date is a promise: an unreadable value has to fall back to "not set", not to
 * whatever the JSON happened to contain.
 */
class GraduationDisclosureTest {
    @Test
    fun `a date in the policy is the date that is shown`() {
        assertEquals("2027-06-30", GraduationDisclosure.fromPolicyBody("""{"graduation_at":"2027-06-30"}"""))
        assertEquals(
            "2027-06-30T00:00:00Z",
            GraduationDisclosure.fromPolicyBody("""{"rules":{},"graduation_at":"2027-06-30T00:00:00Z"}"""),
        )
    }

    @Test
    fun `no date, no promise`() {
        assertNull(GraduationDisclosure.fromPolicyBody(null))
        assertNull(GraduationDisclosure.fromPolicyBody(""))
        assertNull(GraduationDisclosure.fromPolicyBody("""{"rules":{}}"""))
        assertNull(GraduationDisclosure.fromPolicyBody("""{"graduation_at":null}"""))
        assertNull(GraduationDisclosure.fromPolicyBody("""{"graduation_at":"   "}"""))
    }

    @Test
    fun `a value that is not a date is not shown as one`() {
        assertNull(GraduationDisclosure.fromPolicyBody("""{"graduation_at":"when she is ready"}"""))
        assertNull(GraduationDisclosure.fromPolicyBody("""{"graduation_at":"2027-13-45"}"""))
        assertNull(GraduationDisclosure.fromPolicyBody("""{"graduation_at":1748736000}"""))
        // A body that is not JSON at all is not a policy; nothing is displayed from it.
        assertNull(GraduationDisclosure.fromPolicyBody("not json"))
    }
}
