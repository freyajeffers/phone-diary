package com.jeffers.phonediary.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The two structural promises the gate pipeline has to keep, checked against the source tree:
 *
 * - production evaluates with the compiled-in pins and never receives a key as a parameter (the
 *   audit's objection to a caller-supplied verification key);
 * - exactly one code path creates and commits a PackageInstaller session, and it runs the gates
 *   before committing, so a new caller cannot bypass them by calling the installer directly.
 */
class PackageReleaseGatesPinTest {
    @Test
    fun `the production gate evaluates with the compiled pins and takes no key`() {
        val gate = source("PackageReleaseGates.kt")

        assertTrue(
            "the public entry point must default to the pinned trust",
            gate.contains("evaluate(evidence, PinnedReleaseTrust, audit)"),
        )
        assertFalse("the gate must not accept a log pin", gate.contains("pin: RekorVerifier.Pin"))
        assertFalse("the gate must not accept an entry-jar pin", gate.contains("entryJarPin"))
        assertFalse("the gate must not accept a key", gate.contains("spkiDerBase64"))
        assertTrue(
            "the pinned trust is the only implementation in production",
            gate.contains("object PinnedReleaseTrust : ReleaseTrust"),
        )
    }

    @Test
    fun `no production caller supplies a trust implementation`() {
        val implementors =
            mainSources().filter { file ->
                file.name != "PackageReleaseGates.kt" && file.readText().contains("ReleaseTrust")
            }
        assertEquals("only the gate may name ReleaseTrust", emptyList<String>(), implementors.map { it.name })
    }

    @Test
    fun `only the package installer commits a session and it runs the gates first`() {
        val sessionCreators =
            mainSources()
                .filter { file ->
                    file.readText().contains("createSession")
                }.map { it.name }
                .toSet()
        assertEquals(
            "the install boundary must be the only session creator",
            setOf("SelfUpdatePackageInstaller.kt"),
            sessionCreators,
        )

        val commits =
            mainSources()
                .filter { file ->
                    file.readText().contains("session.commit(")
                }.map { it.name }
                .toSet()
        assertEquals(
            "only the install boundary may commit a session",
            setOf("SelfUpdatePackageInstaller.kt"),
            commits,
        )

        val installer = source("SelfUpdatePackageInstaller.kt")
        assertTrue(
            "submission must run the gate before commit",
            installer.indexOf("PackageReleaseGates.evaluate") < installer.indexOf("session.commit("),
        )
        assertTrue(
            "submission must stage before gating",
            installer.indexOf("SessionStaging.stageSession") < installer.indexOf("PackageReleaseGates.evaluate"),
        )

        val bridge = source("PackageInstallerBridge.kt")
        assertFalse("the bridge must not open its own session", bridge.contains("createSession"))
        assertTrue("the bridge must delegate to the gated submit", bridge.contains("SelfUpdatePackageInstaller.submit"))
    }

    @Test
    fun `a release without a proof cannot reach the commit path`() {
        // The gate is ordered: with no proof the SET gate fails before POLICY and before commit.
        // This asserts the wiring rather than re-testing the gate: submit passes the release's
        // proof straight into the evidence, with no fallback that could substitute an unchecked
        // bundle.
        val installer = source("SelfUpdatePackageInstaller.kt")
        assertTrue(installer.contains("proof = release.proof"))
        assertFalse("no fallback proof may be supplied", installer.contains("?: release.proof"))
        assertFalse(
            "the staged digest must come from staging, not from the index",
            installer.contains("stagedSha256 = release.sha256"),
        )
    }

    private fun source(name: String): String = mainSources().single { it.name == name }.readText()

    private fun mainSources(): List<File> =
        File("src/main")
            .walkTopDown()
            .filter { file ->
                file.isFile && file.extension == "kt"
            }.toList()
}
