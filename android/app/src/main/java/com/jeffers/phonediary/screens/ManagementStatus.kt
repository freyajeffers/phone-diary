package com.jeffers.phonediary.screens

// The management state's badge and sentence, as one decision each.
//
// The state enum has five readings and each has one correct badge and one correct sentence:
// the badge must not say "managed" for a phone that is only a device admin, and the sentence
// must not say "no Device Owner controls are active" for one that is. Keeping the two `when`
// blocks out of the composable also keeps the composable under detekt's complexity ceiling,
// and makes the mapping testable without a renderer.

import com.jeffers.phonediary.admin.DeviceOwnerStatus
import com.jeffers.phonediary.admin.DeviceOwnerStatusReadState
import com.jeffers.phonediary.ui.PdBadgeTone

/** The badge for the phone's management state. */
internal fun managementBadge(status: DeviceOwnerStatus): Pair<String, PdBadgeTone> =
    when (status.readState) {
        DeviceOwnerStatusReadState.CONFIRMED_OWNER -> "managed" to PdBadgeTone.Ok
        DeviceOwnerStatusReadState.CONFIRMED_DEVICE_ADMIN -> "device admin" to PdBadgeTone.Neutral
        DeviceOwnerStatusReadState.CONFIRMED_UNMANAGED -> "not managed" to PdBadgeTone.Neutral
        DeviceOwnerStatusReadState.OWNER_STATUS_UNAVAILABLE -> "could not verify" to PdBadgeTone.Warn
        DeviceOwnerStatusReadState.OWNER_STATUS_PARTIAL -> "partly verified" to PdBadgeTone.Warn
    }

/** The sentence for the phone's management state. */
internal fun managementText(status: DeviceOwnerStatus): String =
    when (status.readState) {
        DeviceOwnerStatusReadState.CONFIRMED_OWNER ->
            "This phone is managed by Phone Diary. The controls below are visible to you and are recorded in the phone's receipt."
        DeviceOwnerStatusReadState.CONFIRMED_DEVICE_ADMIN ->
            "This phone is managed by Phone Diary as a device administrator, " +
                "not as Device Owner. This phone cannot release itself; " +
                "management is removed by whoever holds it."
        DeviceOwnerStatusReadState.CONFIRMED_UNMANAGED ->
            "This phone is not managed by Phone Diary. No Device Owner controls are active."
        DeviceOwnerStatusReadState.OWNER_STATUS_UNAVAILABLE ->
            "Phone management could not be verified because the Android Device Policy service is unavailable."
        DeviceOwnerStatusReadState.OWNER_STATUS_PARTIAL ->
            "Phone management is present, but some Android policy state could not be verified. Controls remain closed until the state can be read completely."
    }
