package com.jeffers.phonediary.db

import com.jeffers.phonediary.security.Sha256

/**
 * The receipt line's own digest: `sha256(recorded_at, type, label)`, U+0000 between fields.
 *
 * One function for the writer and the audit, because a digest computed in two places is a
 * check that agrees with itself and nobody else. The separator is the NUL that no label can
 * contain, so two different rows cannot join into the same text.
 */
object CaptureDigest {
    fun of(row: CaptureRow): String = Sha256.hex(row.recordedAt.toString() + "\u0000" + row.type + "\u0000" + row.label)

    /** What a receipt digest covers, in the words the audit shows beside it. */
    const val COVERS: String = "recorded_at, type and label joined by U+0000, as UTF-8"
}
