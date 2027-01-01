package com.jeffers.phonediary.sync

import com.jeffers.phonediary.security.Sha256

/**
 * Decides whether [com.jeffers.phonediary.device.DeviceInfo] needs to be uploaded
 * on the current sync cycle: immediately when any field changed (e.g. OS update),
 * or once every [REFRESH_INTERVAL_MS] (24 hours) as a freshness heartbeat.
 */
internal object DeviceInfoSyncDecision {
    const val REFRESH_INTERVAL_MS = 24L * 60L * 60L * 1_000L

    fun fingerprint(info: Map<String, String>): String {
        val canonical =
            info.entries
                .sortedBy { it.key }
                .joinToString("\n") { (k, v) -> "$k=$v" }
        return Sha256.hex(canonical)
    }

    fun shouldUpload(
        previousFingerprint: String?,
        currentFingerprint: String,
        lastSentAtMs: Long,
        nowMs: Long,
        refreshIntervalMs: Long = REFRESH_INTERVAL_MS,
    ): Boolean {
        if (previousFingerprint != currentFingerprint) return true
        return lastSentAtMs <= 0L || nowMs - lastSentAtMs >= refreshIntervalMs
    }
}
