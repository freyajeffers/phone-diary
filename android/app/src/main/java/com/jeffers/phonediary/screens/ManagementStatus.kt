package com.jeffers.phonediary.screens

// The management state's badge and sentence, as one decision each.
//
// The state enum has five readings and each has one correct badge and one correct sentence:
// the badge must not say "managed" for a phone that is only a device admin, and the sentence
// must not say "no Device Owner controls are active" for one that is. Keeping the two `when`
// blocks out of the composable also keeps the composable under detekt's complexity ceiling,
// and makes the mapping testable without a renderer.

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.jeffers.phonediary.R
import com.jeffers.phonediary.admin.DeviceOwnerStatus
import com.jeffers.phonediary.admin.DeviceOwnerStatusReadState
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.PhoneDiarySpacing

/** The badge resource ID and tone for the phone's management state. */
internal fun managementBadge(status: DeviceOwnerStatus): Pair<Int, PdBadgeTone> =
    when (status.readState) {
        DeviceOwnerStatusReadState.CONFIRMED_OWNER -> R.string.device_owner_badge_managed to PdBadgeTone.Ok
        DeviceOwnerStatusReadState.CONFIRMED_DEVICE_ADMIN ->
            R.string.device_owner_badge_device_admin to PdBadgeTone.Neutral
        DeviceOwnerStatusReadState.CONFIRMED_UNMANAGED -> R.string.device_owner_badge_unmanaged to PdBadgeTone.Neutral
        DeviceOwnerStatusReadState.OWNER_STATUS_UNAVAILABLE ->
            R.string.device_owner_badge_unavailable to PdBadgeTone.Warn
        DeviceOwnerStatusReadState.OWNER_STATUS_PARTIAL -> R.string.device_owner_badge_partial to PdBadgeTone.Warn
    }

/** The sentence resource ID for the phone's management state. */
@StringRes
internal fun managementTextRes(status: DeviceOwnerStatus): Int =
    when (status.readState) {
        DeviceOwnerStatusReadState.CONFIRMED_OWNER -> R.string.device_owner_status_managed
        DeviceOwnerStatusReadState.CONFIRMED_DEVICE_ADMIN -> R.string.device_owner_status_device_admin
        DeviceOwnerStatusReadState.CONFIRMED_UNMANAGED -> R.string.device_owner_status_unmanaged
        DeviceOwnerStatusReadState.OWNER_STATUS_UNAVAILABLE -> R.string.device_owner_status_unavailable
        DeviceOwnerStatusReadState.OWNER_STATUS_PARTIAL -> R.string.device_owner_status_partial
    }

internal fun fieldUnavailable(
    status: DeviceOwnerStatus,
    keys: Set<String>,
): Boolean =
    status.readState == DeviceOwnerStatusReadState.OWNER_STATUS_UNAVAILABLE ||
        status.readErrors.any { error -> keys.any { key -> error == key || error.startsWith("$key:") } }

@StringRes
internal fun verifiedBlockedStateRes(
    status: DeviceOwnerStatus,
    keys: Set<String>,
    blocked: Boolean,
): Int =
    when {
        fieldUnavailable(status, keys) -> R.string.device_owner_could_not_verify
        blocked -> R.string.device_owner_state_blocked
        else -> R.string.device_owner_state_not_blocked
    }

@StringRes
internal fun hardeningProfileLabelRes(profile: ManagedDevicePolicy.HardeningProfile?): Int =
    when (profile) {
        ManagedDevicePolicy.HardeningProfile.DEV -> R.string.device_owner_hardening_dev
        ManagedDevicePolicy.HardeningProfile.STANDARD -> R.string.device_owner_hardening_standard
        ManagedDevicePolicy.HardeningProfile.STRICT -> R.string.device_owner_hardening_strict
        null -> R.string.device_owner_value_unknown
    }

internal fun updatePolicyText(rawPolicy: String): LocalizedText? {
    val trimmed = rawPolicy.trim()
    return when {
        trimmed.isEmpty() || trimmed.equals("automatic", ignoreCase = true) ->
            LocalizedText(R.string.device_owner_update_policy_automatic)
        trimmed.equals("frozen", ignoreCase = true) ->
            LocalizedText(R.string.device_owner_update_policy_frozen)
        trimmed.startsWith("windowed ", ignoreCase = true) ->
            LocalizedText(
                R.string.device_owner_update_policy_windowed,
                listOf(trimmed.removePrefix("windowed ").trim()),
            )
        else -> null
    }
}

@Composable
internal fun OwnerTechnicalDetails(status: DeviceOwnerStatus) {
    val none = stringResource(R.string.device_owner_value_none)
    val unknown = stringResource(R.string.device_owner_value_unknown)
    Column(verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xs)) {
        Text(
            text =
                stringResource(
                    R.string.device_owner_technical_restrictions,
                    status.restrictions.joinToString().ifBlank { none },
                ),
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            text =
                stringResource(
                    R.string.device_owner_technical_hardening_slug,
                    status.hardeningProfile?.name?.lowercase() ?: unknown,
                ),
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            text =
                stringResource(
                    R.string.device_owner_technical_affiliation_ids,
                    status.affiliationIds
                        .sorted()
                        .joinToString()
                        .ifBlank { none },
                ),
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            text =
                stringResource(
                    R.string.device_owner_technical_browser_bundle,
                    status.browserBundle.ifBlank { none },
                ),
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            text =
                stringResource(
                    R.string.device_owner_technical_update_policy,
                    status.updatePolicy.ifBlank { unknown },
                ),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
