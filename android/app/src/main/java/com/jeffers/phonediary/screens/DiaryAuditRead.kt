package com.jeffers.phonediary.screens

// The audit's reading half: what the card asks the store, off the main thread.
//
// One function so the card, a retry and a future export job all read the same way. The
// database is opened through the app-wide encrypted store and read on IO: it is a disk read
// of every row, which is not something a frame can wait for.
//
// The device key is this phone's own public key from the enrollment -- passed in, never read
// from the rows being checked, so a receipt cannot vouch for itself.

import android.content.Context
import com.jeffers.phonediary.data.DiaryAudit
import com.jeffers.phonediary.data.DiaryAuditStore
import com.jeffers.phonediary.data.Enrollment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The audit of this phone's store, read on IO. */
internal suspend fun readAudit(
    context: Context,
    enrollment: Enrollment,
): Result<DiaryAudit.Report> =
    withContext(Dispatchers.IO) {
        runCatching {
            DiaryAuditStore(context).report(
                now = System.currentTimeMillis(),
                deviceKeyPem = enrollment.publicKeyPem,
            )
        }
    }
