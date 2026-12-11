package com.jeffers.phonediary.admin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.LocalDate

/**
 * The date a child's phone stops being managed, read out of the signed policy.
 *
 * `graduation_at` is the family's own promise to the child, so it is displayed from the
 * *signed* body rather than from a local copy: a value that is going to be shown as a
 * commitment must be the one the family signed. R10-ADV8-05 owns making it immutable and
 * Rekor-anchored; this only reads it, and reads nothing when it cannot.
 *
 * A date this cannot read is not shown as a date. `toString`-ing whatever a body held would
 * put an unparseable string in the one place a child is told when their phone stops being
 * watched, so an unreadable or absent value answers null and the screen says plainly that
 * no date is set.
 */
object GraduationDisclosure {
    /** The body's `graduation_at`, when it is a real date; null otherwise. */
    fun fromPolicyBody(body: String?): String? {
        if (body.isNullOrBlank()) return null
        val element = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val raw =
            runCatching { element[FIELD]?.jsonPrimitive?.content }.getOrNull()?.trim()
                ?: return null
        if (!DATE.matches(raw)) return null
        // Shape is not enough: 2027-13-45 matches a `\d{2}` pattern and is not a day. The
        // calendar is the authority on whether a date is a date.
        val day = raw.substringBefore('T').substringBefore(' ')
        return raw.takeIf { runCatching { LocalDate.parse(day) }.isSuccess }
    }

    /**
     * YYYY-MM-DD, optionally with a time and a zone.
     *
     * `const` pieces rather than one long literal: the time part alone is wider than this
     * repository's line limit, and a wrapped regex literal is how a bracket goes missing.
     */
    private val DATE = Regex("^" + DAY + TIME + "$")

    private const val DAY = """\d{4}-\d{2}-\d{2}"""

    private const val TIME =
        """(?:[T ][0-9]{2}:[0-9]{2}""" +
            """(?::[0-9]{2}(?:\.[0-9]+)?)?(?:Z|[+-][0-9]{2}:[0-9]{2})?)?"""

    private const val FIELD = "graduation_at"
}
