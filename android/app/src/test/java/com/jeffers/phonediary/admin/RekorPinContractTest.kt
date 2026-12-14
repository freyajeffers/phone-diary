package com.jeffers.phonediary.admin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The Rekor pin cannot be supplied by a caller (R9-CR-03).
 *
 * The audit's finding was concrete: `DeviceOwnerRemoteActions` took the verification key as a
 * parameter, so whoever could call it could pass their own key and sign their own proof. The fix
 * moved the key and the log id into compiled-in constants, and left one fixture-only entry point
 * so the tests can sign a SET with a key whose private half they hold.
 *
 * A test seam is only a seam while nothing in production can reach it. Kotlin's `internal` is a
 * module boundary, not an ownership boundary — `:app` compiles against `:feature-admin` — so the
 * property is enforced the way this repository enforces the other source-level ones: by reading
 * the sources.
 */
class RekorPinContractTest {
    @Test
    fun `no production source verifies against a key it supplied`() {
        val sources = mainSources()

        // The seam is declared in `RekorVerifier.kt` and may be named nowhere else in production:
        // a second reader would be a caller that chose its own log key.
        val seamReaders =
            sources
                .filter { file -> file.name != SEAM_OWNER && file.readText().contains(SEAM) }
                .map { file -> file.path }
        // The parameter shape the audit objected to: a key arriving as an argument.
        val keyParameters =
            sources
                .filter { file -> file.readText().contains(KEY_PARAMETER) }
                .map { file -> file.path }

        assertEquals("only the verifier may name the fixture seam", emptyList<String>(), seamReaders)
        assertEquals(
            "a verification key must never arrive as a parameter",
            emptyList<String>(),
            keyParameters,
        )
    }

    @Test
    fun `the compiled-in pin is a key and the id that hashes it`() {
        assertTrue(
            "the constants must agree, or the phone is pinning a log that cannot exist",
            RekorVerifier.logIdMatchesSpki(),
        )
        assertTrue(
            "the fixture seam must not be the compiled pin's only reader",
            RekorVerifier.PINNED.agrees(),
        )
    }

    /**
     * Every `src/main` Kotlin file in the `android` tree, excluding generated and build output.
     *
     * The unit-test working directory is the `:app` module, so the tree root is one level up.
     */
    private fun mainSources(): List<File> =
        File("..")
            .walkTopDown()
            .onEnter { directory -> directory.name != "build" && directory.name != ".gradle" }
            .filter { file ->
                file.isFile &&
                    file.extension == "kt" &&
                    file.path.contains("${File.separator}src${File.separator}main${File.separator}")
            }.toList()

    private companion object {
        /** The fixture-only entry point, and the file allowed to declare it. */
        const val SEAM = "refusalAgainstFixturePin"
        const val SEAM_OWNER = "RekorVerifier.kt"

        /** The audit's parameter shape: `pinnedSpkiDerBase64` as an argument to verification. */
        const val KEY_PARAMETER = "pinnedSpkiDerBase64"
    }
}
