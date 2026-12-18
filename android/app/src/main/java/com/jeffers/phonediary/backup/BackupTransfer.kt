package com.jeffers.phonediary.backup

import android.content.Context
import android.net.Uri
import com.jeffers.phonediary.data.PhoneDiaryApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/*
 * The two coroutine entry points for moving a phone's settings between builds.
 *
 * Both wrap blocking work — a document read or write, AES-GCM, `SharedPreferences`
 * commits, and on either side of the move the teardown that erases this phone — so both
 * pin themselves to [Dispatchers.IO] rather than trusting the caller's dispatcher. An
 * export clears the phone after it writes, and a restore clears it before it writes;
 * neither is work for the thread drawing the screen.
 */

/**
 * Writes [uri], registers it with the server, and then clears this phone, all off the
 * caller's dispatcher.
 */
internal suspend fun exportBackup(
    context: Context,
    uri: Uri,
    api: PhoneDiaryApi,
): BackupService.Result = withContext(Dispatchers.IO) { BackupService(context).export(uri, api) }

/**
 * Restores [uri] over this phone, in the order [RestoreFlow] enforces.
 *
 * The file is read exactly once, here: the digest the server compares and the bytes
 * that are opened are the same array, so a document provider that swaps the file
 * between two reads cannot have a registered hash checked against different content.
 */
internal suspend fun restoreBackup(
    context: Context,
    uri: Uri,
    code: String,
    api: PhoneDiaryApi,
    clearExisting: Boolean,
): BackupService.Result =
    withContext(Dispatchers.IO) {
        // Read with the cap enforced *during* the read, not after it: the size check in
        // RestoreFlow runs on the array it is given, and `readBytes()` would already have grown
        // that array to whatever the file claimed to be (R12-A2-03).
        val bytes =
            context.contentResolver.openInputStream(uri)?.use { input ->
                BoundedRead.read(input, RestoreFlow.MAX_BACKUP_BYTES)
            } ?: error("could not read that file")
        val service = BackupService(context)
        RestoreFlow(
            digest = BackupService::sha256Hex,
            spend = { raw, sha256 -> RestoreGate(api).consume(raw, sha256).getOrThrow() },
            verify = service::verify,
            apply = { verified -> service.apply(verified, clearExisting) },
        ).restore(bytes, code)
    }
