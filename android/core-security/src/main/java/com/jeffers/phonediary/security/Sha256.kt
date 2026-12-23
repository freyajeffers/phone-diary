package com.jeffers.phonediary.security

import java.security.MessageDigest

/**
 * SHA-256 in the one form every caller in this app wants: lowercase hex.
 *
 * There were five copies of this three-line function (the backup, the F-Droid index reader,
 * the unenroller, the policy acceptance and the device export), each with its own idea of
 * case and separator. A digest is compared as text, so a copy that formatted it differently
 * is a check that silently never matches. One home, two overloads, and the callers that
 * still have their own copy are left alone until a card touches them.
 */
object Sha256 {
    fun hex(bytes: ByteArray): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .joinToString(separator = "") { byte -> "%02x".format(byte) }

    fun hex(text: String): String = hex(text.toByteArray(Charsets.UTF_8))
}
