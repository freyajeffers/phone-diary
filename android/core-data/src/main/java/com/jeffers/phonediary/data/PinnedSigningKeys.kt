package com.jeffers.phonediary.data

import java.util.Base64

/**
 * The policy signing keys this build was compiled with.
 *
 * The pin used to be established at run time: the first policy a phone accepted taught it a
 * key id and a PEM, and every later policy was compared against that. The comparison was of
 * the *id* — and the PEM that was actually used to verify was the one in the delivery — so a
 * server that kept the id and swapped the key material was believed. Both paths had the hole
 * (HTTPS and the sneakernet bundle, because they share [PolicyAcceptance]), which is what made
 * it a P0 rather than a curiosity.
 *
 * A compile-time pin is the only version of this that survives a compromised server: the key
 * is in the APK, so the server cannot substitute it, and it cannot be re-established by a
 * restore, a wipe, or a re-enrolment either. [PolicyAcceptance] therefore asks this object
 * first and never falls back to the delivery's own PEM for a key id it already holds.
 *
 * ## The wire form
 *
 * `:app` embeds `BuildConfig.PINNED_SIGNING_KEYS`, a single string of `keyId:base64(PEM)`
 * pairs separated by commas — one string because a `buildConfigField` is one string, and
 * base64 because a PEM's newlines cannot survive there. [parse] refuses anything it cannot
 * read rather than keeping a partial map: half a pin list is a list nobody can reason about.
 *
 * A build with no pins (a developer build, or a release built before a key was registered)
 * keeps the trust-on-first-use behaviour for the *first* policy only. That is stated plainly
 * here because it is the one case where a delivery's key is still believed — and it is
 * visible, not implied: [pinned] answers false.
 */
object PinnedSigningKeys {
    @Volatile
    private var keys: Map<String, String> = emptyMap()

    /** The PEM for [keyId], or null when this build did not pin it. */
    fun publicKeyPem(keyId: String): String? = keys[keyId]

    /** True when this build carries at least one pin, which makes the pin list exclusive. */
    fun pinned(): Boolean = keys.isNotEmpty()

    /** The ids this build pinned, for diagnostics that never print key material. */
    fun keyIds(): Set<String> = keys.keys.toSet()

    /** The pins as a map, for a verifier that has to try each id. Ids to PEMs. */
    fun all(): Map<String, String> = keys

    /**
     * Installs the pins. Called once at process start; a second call replaces the first
     * rather than adding to it, so a test can clear the pins with an empty map.
     */
    fun install(pinned: Map<String, String>) {
        keys =
            pinned
                .filterKeys { id -> id.isNotBlank() }
                .filterValues { pem -> pem.contains("PUBLIC KEY") }
    }

    /**
     * Reads the compiled-in form. An unreadable entry is dropped and the rest kept — a single
     * typo in a build property must not silently unpin every other key — while an entry that
     * claims a PEM but does not decode is refused outright.
     */
    fun parse(encoded: String): Map<String, String> =
        encoded
            .split(',')
            .mapNotNull { entry -> entry.trim().takeIf { it.isNotEmpty() } }
            .mapNotNull { entry ->
                val id = entry.substringBefore(':', "").trim()
                val payload = entry.substringAfter(':', "").trim()
                if (id.isEmpty() || payload.isEmpty()) return@mapNotNull null
                val pem =
                    runCatching { String(Base64.getDecoder().decode(payload), Charsets.UTF_8) }
                        .getOrNull()
                        ?: return@mapNotNull null
                pem.takeIf { it.contains("PUBLIC KEY") }?.let { id to it }
            }.toMap()
}
