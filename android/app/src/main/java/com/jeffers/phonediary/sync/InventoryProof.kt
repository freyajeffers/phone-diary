package com.jeffers.phonediary.sync

import android.util.Log
import com.jeffers.phonediary.apps.AppInventory
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.data.encodedPrivateKey
import com.jeffers.phonediary.security.Ed25519
import com.jeffers.phonediary.security.HardwareDeviceKeys
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/**
 * The proof a phone sends with an inventory report: its signature over the
 * canonical batch digest, the fingerprint of the key that signed, the digest
 * itself and how many rows it covers.
 *
 * The server recomputes [AppInventory.canonicalBatchSha256] from the list it
 * received, refuses the batch when the digest differs, and stamps the signature
 * on every device_apps row it writes. Without this object the inventory guard
 * (20261220020000, bound to the proof by 20261221010000) refuses the write, so a
 * phone that cannot sign has to be told apart from one that can.
 *
 * Best-effort, like [attachDeviceProof]: a legacy enrollment whose key cannot be
 * read returns null and the report goes unsigned. The server then refuses it with
 * a clear signature error rather than accepting an unauthenticated inventory.
 */
fun inventoryProof(
    enrollment: Enrollment,
    apps: List<AppInventory.Entry>,
): JsonObject? {
    if (apps.isEmpty()) return null
    val digest = AppInventory.canonicalBatchSha256(enrollment.deviceId, apps)
    val signed =
        runCatching {
            // The Keystore-held P-256 identity is the one the server registered for an
            // enrollment that has it; the software Ed25519 key is the legacy path.
            if (enrollment.hardwareKeyAlias.isNotBlank()) {
                HardwareDeviceKeys.sign(enrollment.hardwareKeyAlias, digest.toByteArray())
            } else {
                val pkcs8 = enrollment.encodedPrivateKey()
                if (pkcs8 == null) {
                    null
                } else {
                    val private = Ed25519.keyFactory().generatePrivate(PKCS8EncodedKeySpec(pkcs8))
                    Ed25519.signature().run {
                        initSign(private)
                        update(digest.toByteArray())
                        sign()
                    }
                }
            }
        }.onFailure { error ->
            Log.w("PD_INVENTORY", "inventory proof unavailable: ${error.message}", error)
        }.getOrNull() ?: return null

    return buildJsonObject {
        put("proof_signature", Base64.getEncoder().encodeToString(signed))
        put("device_key_fingerprint", enrollment.keyFingerprint)
        put("signed_payload_sha256", digest)
        put("signed_row_count", apps.size)
    }
}
