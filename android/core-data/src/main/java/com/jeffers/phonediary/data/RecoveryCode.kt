package com.jeffers.phonediary.data

/**
 * A parent recovery code is intentionally distinct from an eight-character pairing code.
 * It is normally a 20-hex-character bearer token. Older hosted recovery RPCs issued
 * 18-character tokens; those remain valid and are accepted so an emergency recovery code
 * can be consumed after the client is updated. The server binds either form to one device.
 */
object RecoveryCode {
    const val LENGTH = 20
    private const val LEGACY_LENGTH = 18

    fun normalize(raw: String): String = raw.uppercase().filter { it in 'A'..'F' || it in '0'..'9' }

    fun toSendable(raw: String): String? =
        normalize(raw).takeIf { it.length == LENGTH || it.length == LEGACY_LENGTH }
}
