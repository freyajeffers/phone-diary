package com.jeffers.phonediary.screens

// One row's details: everything the row has, for the person who wants to check it themselves.
//
// This is the manual-verification half of the audit. The collapsed row is a sentence and two
// badges -- enough to skim. Expanded, nothing is kept back: every column of the table with its
// stored value, every key of the payload verbatim (an unknown key included, and marked as
// one), each hash in full beside the exact bytes it covers, and the chain links with what the
// numbers should compute to.
//
// A hash is shown whole on purpose. A truncated hash cannot be checked by anyone, and this
// block exists for the case where the reader does not trust the app that shortened it.

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.jeffers.phonediary.data.DiaryAudit
import com.jeffers.phonediary.db.ChainLink
import com.jeffers.phonediary.ui.PhoneDiarySpacing

/**
 * Everything the row has: its problems, its hashes with what they cover, its chain, its key,
 * every column, and every payload key.
 *
 * The hash lines are the manual-verification path. Each is the full hex value beside the
 * sentence naming the exact bytes it covers, so a person with a copy of the database can
 * recompute one instead of believing it -- and the whole block is inside a
 * [SelectionContainer], because a hash that cannot be copied out cannot be compared with
 * anything. Text is not selectable in Compose by default; that container is what makes the
 * long-press-and-copy a reader expects from a number actually work.
 */
@Composable
internal fun AuditDetails(row: DiaryAudit.RowReport) {
    Column(verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xs)) {
        row.problems.forEach { problem ->
            Text("! $problem", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xs)) {
                Text("Technical verification details", style = MaterialTheme.typography.titleSmall)
                Text("Record: ${row.table} ${row.rowId}", style = MaterialTheme.typography.bodySmall)
                HashLine("sha256", row.computedHash, row.hashCovers)
                row.storedHash?.let { stored ->
                    HashLine(
                        "stored",
                        stored,
                        if (stored == row.computedHash) {
                            "matches the value above"
                        } else {
                            "does not match the value above"
                        },
                    )
                }
                row.link?.let { link ->
                    HashLine("link", link, ChainLink.COVERS)
                    HashLine("previous", row.previousLink ?: "(start of the chain)", "the link this one chains from")
                    row.expectedLink?.let { expected ->
                        HashLine("expected", expected, "what the numbers above compute to")
                    }
                }
                if (row.keyId.isNotEmpty()) {
                    Text("key: ${row.keyId}", style = MaterialTheme.typography.bodySmall)
                }
                Text("Every column", style = MaterialTheme.typography.labelMedium)
                row.columns.forEach { (name, value) -> DetailLine(name, value) }
                if (row.payload.isNotEmpty()) {
                    Text("Every payload key", style = MaterialTheme.typography.labelMedium)
                    row.payload.forEach { (name, value) ->
                        DetailLine(name, value, unknown = name in row.unknownKeys)
                    }
                }
            }
        }
    }
}

/** One `name: value` line of a detail block, with the name its own focus stop. */
@Composable
private fun DetailLine(
    name: String,
    value: String,
    unknown: Boolean = false,
) {
    Column {
        Text(
            if (unknown) "$name (not a key this app writes)" else name,
            style = MaterialTheme.typography.labelSmall,
        )
        Text(
            value.ifBlank { "(empty)" },
            modifier = Modifier.padding(start = PhoneDiarySpacing.Sm),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/** A named hash: the full value, and the exact bytes it was computed over. */
@Composable
private fun HashLine(
    name: String,
    value: String,
    covers: String,
) {
    Column {
        Text(name, style = MaterialTheme.typography.labelSmall)
        Text(value, style = MaterialTheme.typography.bodySmall)
        Text("covers: $covers", style = MaterialTheme.typography.labelSmall)
    }
}
