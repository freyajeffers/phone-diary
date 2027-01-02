package com.jeffers.phonediary.security

import java.security.MessageDigest

/**
 * SHA-256 in the one form every caller in this app wants: lowercase hex.
 *
 * Callers across modules previously kept local copies of this three-line function, each with
 * its own idea of case and separator. A digest is compared as text, so a copy that formatted it
 * differently is a check that silently never matches. One home, two overloads, shared by all
 * one-shot lowercase-hex callers across the Android modules.
 */
object Sha256 {
    fun hex(bytes: ByteArray): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .joinToString(separator = "") { byte -> "%02x".format(byte) }

    fun hex(text: String): String = hex(text.toByteArray(Charsets.UTF_8))
}
