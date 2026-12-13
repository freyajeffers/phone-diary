package com.jeffers.phonediary.sync

import android.content.Context
import com.jeffers.phonediary.data.PhoneDiaryApi

/** What this phone can actually read, every cycle. */
internal suspend fun reportCapabilities(
    api: PhoneDiaryApi,
    context: Context,
) {
    // Permissions change without the app being opened, and a parent staring at a silent
    // location card needs the phone to say "I am not allowed" rather than nothing at all.
    com.jeffers.phonediary.device.CapabilityReporter
        .report(api, context)
}
