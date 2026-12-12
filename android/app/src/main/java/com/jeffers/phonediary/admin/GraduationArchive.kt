package com.jeffers.phonediary.admin

import java.security.MessageDigest

/**
 * The four documents a graduation writes, and the check that they were written intact.
 *
 * A graduation is the one moment the system hands the family's own records to a child and then
 * gives the phone back, which means the export cannot be a best-effort side effect: a cancelled
 * or truncated write must stop the hand-back rather than produce a folder with two files in it.
 * The Android side of that is SAF (`ACTION_CREATE_DOCUMENT`), and SAF answers "written" without
 * necessarily meaning it — so after writing, every document is read back and hashed, and the
 * manifest the family keeps is recomputed from those bytes.
 *
 * This object holds the naming, the manifest format and the verdict, so a unit test can prove
 * the check catches a missing file and a corrupted one without an activity, a device, or a
 * document provider.
 */
object GraduationArchive {
    const val POLICY_HISTORY = "policy_history.json"
    const val CONSENT_RECEIPTS = "consent_receipts.json"
    const val UNENROLL_REPORT = "unenroll_report.json"
    const val MANIFEST = "MANIFEST.sha256"

    /** The three content documents, in the order a reader would open them. */
    val DOCUMENTS: List<String> = listOf(POLICY_HISTORY, CONSENT_RECEIPTS, UNENROLL_REPORT)

    private const val HEX_SHA256 = "^[0-9a-f]{64}$"

    data class Document(
        val name: String,
        val content: String,
    )

    sealed interface Verdict {
        data object Ok : Verdict

        data class Missing(
            val name: String,
        ) : Verdict

        data class Corrupt(
            val name: String,
        ) : Verdict
    }

    /**
     * The three documents, named. A blank body is kept rather than dropped: "no policy history"
     * is a fact about the phone, and a file that is absent cannot say it.
     */
    fun documents(
        policyHistory: String,
        consentReceipts: String,
        unenrollReport: String,
    ): List<Document> =
        listOf(
            Document(POLICY_HISTORY, policyHistory),
            Document(CONSENT_RECEIPTS, consentReceipts),
            Document(UNENROLL_REPORT, unenrollReport),
        )

    /**
     * `sha256sum`'s own format — hex, two spaces, name — so the manifest can be checked by the
     * tools a person already has. Sorted by name so two phones with the same content produce
     * the same file.
     */
    fun manifest(documents: List<Document>): String =
        documents
            .sortedBy { it.name }
            .joinToString(separator = "\n", postfix = "\n") { "${sha256(it.content)}  ${it.name}" }

    /**
     * Reads the documents back from the destination and compares them to what was meant to be
     * written. A name that is missing is reported before its content, because "the file is not
     * there" and "the file is wrong" send a parent to two different places.
     */
    fun verify(
        documents: List<Document>,
        readBack: Map<String, String>,
    ): Verdict {
        for (document in documents.sortedBy { it.name }) {
            val written = readBack[document.name] ?: return Verdict.Missing(document.name)
            if (sha256(written) != sha256(document.content)) return Verdict.Corrupt(document.name)
        }
        return Verdict.Ok
    }

    /** True when a manifest line could have been written by [manifest]. */
    fun manifestLineIsWellFormed(line: String): Boolean {
        val parts = line.split("  ")
        return parts.size == 2 && Regex(HEX_SHA256).matches(parts[0]) && parts[1].isNotBlank()
    }

    fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
