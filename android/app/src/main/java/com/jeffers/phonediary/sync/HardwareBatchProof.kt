package com.jeffers.phonediary.sync

import android.util.Log
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.DeviceProof
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.SyncEnvelope
import com.jeffers.phonediary.data.SyncJson
import com.jeffers.phonediary.security.HardwareDeviceKeys
import java.security.MessageDigest
import java.util.Base64

/** Adds a hardware-held signature without making a legacy enrollment fail closed. */
fun attachDeviceProof(
    envelope: SyncEnvelope,
    store: DeviceStore,
): SyncEnvelope {
    val enrollment = store.load() ?: return envelope
    if (enrollment.hardwareKeyAlias.isBlank() || envelope.events.isEmpty()) return envelope
    return runCatching {
        val bytes =
            SyncJson
                .encodeToString(
                    kotlinx.serialization.builtins.ListSerializer(DeviceEvent.serializer()),
                    envelope.events,
                ).toByteArray()
        val batchSha = MessageDigest.getInstance("SHA-256").digest(bytes)
        val batchShaHex = batchSha.joinToString("") { "%02x".format(it) }
        val signingBytes = batchShaHex.toByteArray()
        val signature = HardwareDeviceKeys.sign(enrollment.hardwareKeyAlias, signingBytes)
        envelope.copy(
            proof =
                DeviceProof(
                    deviceKeyFingerprint = enrollment.keyFingerprint,
                    batchSha256 = batchShaHex,
                    proofSignature = Base64.getEncoder().encodeToString(signature),
                    algorithm = HardwareDeviceKeys.ALGORITHM,
                ),
        )
    }.getOrElse { error ->
        Log.w("PD_SYNC", "hardware batch proof unavailable; sending legacy batch", error)
        envelope
    }
}
