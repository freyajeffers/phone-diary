package com.jeffers.phonediary.update

import android.content.Context
import android.util.Log
import java.io.File
import java.time.Instant

/**
 * Append-only record of every gate evaluation, so a refused install can be audited after the
 * fact without depending on logcat retention.
 *
 * One JSON object per line: one line per evaluated gate while the pipeline runs, then one result
 * line naming the overall verdict and the first failing gate. The file lives in the app's private
 * files directory, is capped, and rotates by renaming rather than truncating so a crash mid-write
 * cannot erase the earlier records.
 */
internal object PackageReleaseAudit {
    private const val TAG = "PD_UPDATE_AUDIT"
    private const val FILENAME = "package_release_gates.jsonl"
    private const val MAX_BYTES = 256L * 1024L

    /** Returns an audit callback that stamps every gate result with the candidate it belongs to. */
    fun auditor(
        context: Context,
        packageName: String,
        versionCode: Int,
        sha256: String,
        stagedSha256: String,
    ): (PackageReleaseGates.GateResult) -> Unit {
        val header =
            mapOf(
                "event" to "gate",
                "package" to packageName,
                "versionCode" to versionCode.toString(),
                "sha256" to sha256,
                "stagedSha256" to stagedSha256,
            )
        return { result ->
            append(
                context,
                header +
                    mapOf(
                        "gate" to result.gate.name,
                        "passed" to result.passed.toString(),
                        "reason" to result.reason,
                    ),
            )
        }
    }

    /** Records the overall verdict, including the gate that stopped the pipeline. */
    fun recordOutcome(
        context: Context,
        packageName: String,
        versionCode: Int,
        sha256: String,
        stagedSha256: String,
        evaluation: PackageReleaseGates.Evaluation,
    ) {
        val failure = evaluation.failure
        append(
            context,
            mapOf(
                "event" to "result",
                "package" to packageName,
                "versionCode" to versionCode.toString(),
                "sha256" to sha256,
                "stagedSha256" to stagedSha256,
                "allowed" to evaluation.allowed.toString(),
                "failureGate" to failure?.gate?.name,
                "failureReason" to failure?.reason,
            ),
        )
    }

    private fun append(
        context: Context,
        fields: Map<String, String?>,
    ) {
        val line =
            buildString {
                append('{')
                append(jsonString("ts")).append(':').append(jsonString(timestamp())).append(',')
                fields.entries.forEachIndexed { index, entry ->
                    if (index > 0) append(',')
                    append(jsonString(entry.key)).append(':')
                    append(jsonString(entry.value))
                }
                append('}')
            }
        Log.i(TAG, line)
        runCatching {
            val file = File(context.filesDir, FILENAME)
            if (file.exists() && file.length() > MAX_BYTES) {
                val rotated = File(context.filesDir, "$FILENAME.1")
                rotated.delete()
                if (!file.renameTo(rotated)) file.delete()
            }
            if (!file.exists()) file.createNewFile()
            file.appendText(line + "\n")
        }.onFailure {
            Log.w(TAG, "could not record release gate audit", it)
        }
    }

    private fun jsonString(value: String?): String {
        if (value == null) return "null"
        val escaped =
            value
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t")
        return "\"$escaped\""
    }

    private fun timestamp(): String = Instant.now().toString()
}
