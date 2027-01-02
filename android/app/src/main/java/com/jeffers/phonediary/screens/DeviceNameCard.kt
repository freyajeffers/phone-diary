package com.jeffers.phonediary.screens

// What this phone is called.
//
// The name the family's portal shows beside this phone, and the one place a child can change
// it. A card of its own rather than a field at the bottom of another one, because the answer
// is theirs: `Build.MODEL` is the name a parent already uses ("Pixel 7a"), and a family with
// two phones of the same model needs the child to be able to say which is which.
//
// The answer to a save is a callout in its own tone and it is announced, because it arrives
// while the eye is still on the button that produced it — a sentence in the quiet ink under a
// control is a sentence nobody reads and a screen reader never mentions. Everything the press
// touches (the session, the server, the stored name, and the inventory fingerprint that has to
// be sent again) is one `runCatching`, so a failure leaves the card saying so instead of a
// button that claims it is still saving.
//
// Drawn on the Settings page.

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.jeffers.phonediary.BuildConfig
import com.jeffers.phonediary.R
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.data.ErrorText
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.defaultDeviceName
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.PdCalloutBox
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PdPrimaryButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun DeviceNameCard(enrollment: Enrollment) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(enrollment.deviceName.ifBlank { defaultDeviceName() }) }
    var saving by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }
    var saveState by remember { mutableStateOf("") }
    // The failure, as the dialog docs/18-error-surfacing.md asks for: a save that did not
    // happen is a blocking failure, while the field's own empty state is the inline case.
    // Held separately from [saveState] so the callout can keep saying what happened while
    // the dialog is up, and so dismissing it leaves the card readable rather than blank.
    var saveFailed by remember { mutableStateOf<String?>(null) }

    PdCard(title = "What this phone is called") {
        OutlinedTextField(
            value = name,
            onValueChange = { name = it.take(60) },
            label = { Text(stringResource(R.string.device_name_label)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        PdPrimaryButton(
            label = if (saving) "Saving…" else "Save name",
            enabled = name.trim().isNotEmpty(),
            loading = saving,
            onClick = {
                saving = true
                saveState = ""
                scope.launch {
                    val outcome =
                        withContext(Dispatchers.IO) {
                            runCatching {
                                val api =
                                    PhoneDiaryApi(
                                        BuildConfig.SUPABASE_URL,
                                        BuildConfig.SUPABASE_ANON_KEY,
                                    )
                                api.restoreSession(enrollment.toSession())
                                api.persistSessionTo(DeviceStore(context))
                                api.renameDevice(enrollment.deviceId, name.trim())
                                DeviceStore(context).rename(name.trim())
                                // A freshly paired phone must introduce itself again: the
                                // server may be one this device has never spoken to.
                                context
                                    .getSharedPreferences("inventory", 0)
                                    .edit()
                                    .remove("fingerprint")
                                    .remove("sent_at")
                                    .apply()
                            }
                        }
                    saved = outcome.isSuccess
                    saveFailed = outcome.exceptionOrNull()?.let { ErrorText.forRename(it) }
                    saveState =
                        outcome.fold(
                            onSuccess = { "Saved." },
                            onFailure = { ErrorText.forRename(it) },
                        )
                    saving = false
                }
            },
        )
        if (saveState.isNotBlank() && saveFailed == null) {
            PdCalloutBox(
                sentence = saveState,
                tone = if (saved) PdBadgeTone.Ok else PdBadgeTone.Bad,
                announce = true,
            )
        }
        // A rename that failed stopped what the person was doing, so it is a dialog rather
        // than the quiet sentence above; the field keeps the typed name for the next try.
        val failure = saveFailed
        if (failure != null) {
            PdErrorDialog(sentence = failure, onDismiss = { saveFailed = null })
        }
    }
}
