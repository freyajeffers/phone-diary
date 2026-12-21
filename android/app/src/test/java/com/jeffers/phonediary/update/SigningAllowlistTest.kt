package com.jeffers.phonediary.update

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `tools/signing-allowlist.json` is the file the release scripts, the watcher pin and the
 * portal are all checked against; this map is the copy the phone compiles in. A test is the
 * only thing that keeps two sources of one digest equal, and a digest that drifts here is a
 * phone that refuses every real update (or trusts one it should not).
 */
class SigningAllowlistTest {
    private fun allowlistFile(): File {
        // Unit tests run with the module directory as the working directory.
        val candidates =
            listOf(
                File("../../tools/signing-allowlist.json"),
                File("../tools/signing-allowlist.json"),
                File("tools/signing-allowlist.json"),
            )
        return candidates.firstOrNull { it.isFile }
            ?: error("tools/signing-allowlist.json not found from ${File(".").absolutePath}")
    }

    private fun appBuildFile(): File {
        val candidates =
            listOf(
                File("build.gradle.kts"),
                File("app/build.gradle.kts"),
                File("android/app/build.gradle.kts"),
            )
        return candidates.firstOrNull { it.isFile }
            ?: error("app/build.gradle.kts not found from ${File(".").absolutePath}")
    }

    /** `"package": "digest"` pairs, enough to read this file without a JSON dependency. */
    private fun parsePackages(text: String): Map<String, String> =
        Regex("\"([a-z][a-z0-9_.]*)\"\\s*:\\s*\"([0-9a-f]{64})\"")
            .findAll(text)
            .associate { it.groupValues[1] to it.groupValues[2] }

    @Test
    fun `the compiled map is exactly the checked-in allowlist`() {
        val file = parsePackages(allowlistFile().readText())
        assertTrue("the allowlist file declares no packages", file.isNotEmpty())
        assertEquals(file, SigningAllowlist.trustedSigners)
    }

    /**
     * The release build's signing block must not read a certificate from anywhere else: the
     * allowlist is the only statement of who signs this app, and a second constant in the
     * build script is a pin that can disagree with it.
     */
    @Test
    fun `the build script does not carry its own signer pin`() {
        val build = appBuildFile().readText()
        assertFalse(
            "app/build.gradle.kts must not hardcode a signer digest; SigningAllowlist owns it",
            Regex("[0-9a-f]{64}").containsMatchIn(build),
        )
    }

    @Test
    fun `this build trusts its own package and nothing else for it`() {
        assertEquals(
            "4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723",
            SigningAllowlist.trustedSigner(SigningAllowlist.OWN_PACKAGE),
        )
        assertNull(SigningAllowlist.trustedSigner("com.example.not-this-app"))
    }
}
