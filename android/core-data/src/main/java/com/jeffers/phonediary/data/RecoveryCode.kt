package com.jeffers.phonediary.data

/**
 * A parent recovery code is intentionally distinct from an eight-character pairing code.
 * It is a 20-hex-character bearer token, normalized only for human separators; it never
 * selects a device on its own because the server binds it to an existing device row.
 */
object RecoveryCode {
    const val LENGTH = 20

    fun normalize(raw: String): String = raw.uppercase().filter { it in 'A'..'F' || it in '0'..'9' }

    fun toSendable(raw: String): String? = normalize(raw).takeIf { it.length == LENGTH }
}
