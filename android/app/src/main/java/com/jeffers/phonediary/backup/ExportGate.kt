package com.jeffers.phonediary.backup

import com.jeffers.phonediary.data.CustodyLatch
import com.jeffers.phonediary.data.PersonFacing

/**
 * Whether an export may run at all (R9-SM-05).
 *
 * An export is the one operation that both copies everything and then erases the phone — the
 * diary, the receipt and the pairing all leave at once, and the file it writes is readable by
 * whoever holds the backup key. For an ordinary family that is a migration the phone's owner is
 * entitled to perform: it is how a debug build becomes a release build, and refusing it would
 * strand a diary on an uninstallable install.
 *
 * A family that has latched split custody has made a stronger promise: no single party, the
 * server included, can take the child's history. Under that promise an export needs the
 * parents' co-signature, and the phone must refuse rather than proceed on its owner's say-so.
 * The co-signing flow itself is `W12-02C`; until it lands no caller can pass `authorized`, so a
 * latched family cannot export — a refusal the parent can see and act on, which is the right
 * end of the trade while the other half is missing.
 */
object ExportGate {
    /** Refused because the family latched custody and no co-signature was presented. */
    const val CUSTODY_LATCHED: String = "custody_latched"

    /** @return the stable refusal code, or null when the export may proceed. */
    fun refusal(
        latched: Boolean,
        authorized: Boolean,
    ): String? = if (latched && !authorized) CUSTODY_LATCHED else null

    /** What the person holding the phone is told. */
    const val SENTENCE: String =
        "This family keeps a second signature on exports, so a parent has to approve this one " +
            "from the portal before the phone can hand over the diary."
}

/**
 * An export refused by the family's own custody rule.
 *
 * [PersonFacing] because the refusal happens before anything is written or cleared: the screen
 * can say why in the same voice as the rest of the card, and the person can go and ask.
 */
class CustodyRefused(
    reason: String,
) : Exception(ExportGate.SENTENCE),
    PersonFacing {
    /** The stable code the screen and the log carry; the sentence above is for people. */
    val code: String = reason

    /** The latch as this build reads it, for callers that want to check before offering the card. */
    companion object {
        fun latched(): Boolean = CustodyLatch.latched()
    }
}
