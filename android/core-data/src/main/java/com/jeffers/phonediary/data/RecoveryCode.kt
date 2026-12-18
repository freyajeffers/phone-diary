package com.jeffers.phonediary.data

/**
 * A parent code that reconnects this install to an existing device row.
 *
 * New recovery codes are the same shape as pairing codes: eight symbols from
 * [PairingCode.ALPHABET], issued by `rpc_create_device_recovery_code_v1`. The two kinds of
 * code are therefore indistinguishable by looking, and the setup screen resolves that by
 * trying pairing first and falling back to recovery when the server says no such code
 * exists (see OnboardingScreen) - never by guessing from the characters.
 *
 * Two older forms stay valid until they expire, because a code is spent by hashing what was
 * issued: hex tokens of eighteen or twenty characters from earlier hosted recovery RPCs.
 * Nothing issues them any more, and a hex token cannot be a pairing code (pairing codes
 * never contain 0, 1, I or O), so a legacy code goes straight to recovery.
 */
object RecoveryCode {
    /** The length of a code issued now: the same eight as a pairing code. */
    const val LENGTH = 8

    /** Lengths only a legacy hex token has. */
    val LEGACY_LENGTHS = setOf(18, 20)

    private const val HEX = "ABCDEF0123456789"

    /** Uppercases and drops the separators people type; what the server hashes. */
    fun normalize(raw: String): String = raw.uppercase().filter { it in 'A'..'Z' || it in '0'..'9' }

    /**
     * The code to send, or null when no server could have issued it: eight symbols of the
     * pairing alphabet (current), or a hex token of a legacy length.
     */
    fun toSendable(raw: String): String? {
        val code = normalize(raw)
        val current = code.length == PairingCode.LENGTH && code.all { c -> c in PairingCode.ALPHABET }
        val legacy = code.length in LEGACY_LENGTHS && code.all { c -> c in HEX }
        return code.takeIf { current || legacy }
    }

    /** True for a hex token of a legacy length: recovery is the only thing it can be. */
    fun isLegacyOnly(code: String): Boolean = normalize(code).length in LEGACY_LENGTHS
}
