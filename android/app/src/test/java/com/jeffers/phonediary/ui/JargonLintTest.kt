package com.jeffers.phonediary.ui

import com.jeffers.phonediary.admin.DeviceOwnerStatus
import com.jeffers.phonediary.admin.DeviceOwnerStatusReadState
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.data.UpdateStatusOutcome
import com.jeffers.phonediary.data.UpdateStatusState
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.screens.PlainLanguageCopy
import com.jeffers.phonediary.screens.formatProofReadLine
import com.jeffers.phonediary.screens.formatUpdateStatus
import com.jeffers.phonediary.screens.verifiedAppList
import com.jeffers.phonediary.screens.verifiedBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.ZoneOffset
import java.util.Locale

/**
 * Automated jargon-lint and plain-language copy registry tests for Android primary UI copy.
 *
 * Mirrors `portal/test/jargon-lint.test.mjs`: verifies that the Android asset copy of
 * `contracts/plain-language-copy.json` stays byte-for-byte identical, that shared formatters
 * emit human-readable copy, that primary copy outside `TechnicalDetailsDisclosure` is free of
 * raw booleans, ISO timestamps, package IDs, and internal jargon, and that negative controls
 * fail when jargon is injected.
 */
class JargonLintTest {
    private val forbiddenPrimaryPatterns: List<Pair<String, Regex>> =
        listOf(
            "raw boolean literal" to Regex("""\b(true|false)\b""", RegexOption.IGNORE_CASE),
            "raw ISO-8601 timestamp" to Regex("""\b\d{4}-\d{2}-\d{2}T\d{2}:\d{2}"""),
            "raw Android package ID" to Regex("""\b(?:com|org|net)\.[a-z][a-z0-9_]*\.[a-z][a-z0-9_.]*\b"""),
            "raw snake_case enum" to
                Regex(
                    """\b(?:publish_policy|delete_family|unenroll_device_owner|reset_device|screen_text|dead_letters|bonus_time|lost_mode)\b""",
                ),
            "build-system jargon" to
                Regex("""debug and a release build|divergent device|Moving to another build""", RegexOption.IGNORE_CASE),
        )

    private fun findJargonViolations(text: String): List<String> =
        forbiddenPrimaryPatterns.mapNotNull { (label, regex) ->
            regex.find(text)?.let { match -> "$label: ${match.value}" }
        }

    /**
     * Strips `TechnicalDetailsDisclosure(...) { ... }` blocks from Kotlin source so primary UI
     * assertions only inspect copy shown outside technical disclosures.
     */
    private fun stripTechnicalDisclosures(source: String): String {
        val marker = "TechnicalDetailsDisclosure"
        val out = StringBuilder()
        var idx = 0
        while (idx < source.length) {
            val hit = source.indexOf(marker, idx)
            if (hit < 0) {
                out.append(source.substring(idx))
                break
            }
            out.append(source.substring(idx, hit))
            val openBrace = source.indexOf('{', hit)
            if (openBrace < 0) break
            var depth = 0
            var pos = openBrace
            while (pos < source.length) {
                when (source[pos]) {
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            pos++
                            break
                        }
                    }
                }
                pos++
            }
            idx = pos
        }
        return out.toString()
    }

    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(5) {
            if (File(dir, "contracts/plain-language-copy.json").isFile) return dir
            dir = dir.parentFile ?: return dir
        }
        return dir
    }

    @Test
    fun `android asset catalog is byte-for-byte identical to contracts plain-language-copy json`() {
        val root = repoRoot()
        val contractFile = File(root, "contracts/plain-language-copy.json")
        val assetFile = File(root, "android/app/src/main/assets/plain-language-copy.json")
        assertTrue("contracts/plain-language-copy.json must exist", contractFile.isFile)
        assertTrue("android/app/src/main/assets/plain-language-copy.json must exist", assetFile.isFile)
        val contractText = contractFile.readText(Charsets.UTF_8)
        val assetText = assetFile.readText(Charsets.UTF_8)
        assertEquals("Android asset catalog must match contracts/plain-language-copy.json", contractText, assetText)

        val parsed = PlainLanguageCopy.parseCatalog(contractText)
        listOf(
            "commandKinds",
            "commandStates",
            "sensitiveReadCategories",
            "custodyActions",
            "updateOutcomes",
            "auditTables",
            "hardeningProfiles",
            "attestationLevels",
        ).forEach { section ->
            val entries = parsed[section]
            assertTrue("section $section must be present and non-empty", !entries.isNullOrEmpty())
        }
    }

    @Test
    fun `plain language formatters emit human-friendly copy without jargon`() {
        assertEquals("Yes", PlainLanguageCopy.yesNo(true))
        assertEquals("No", PlainLanguageCopy.yesNo(false))

        val formattedIso =
            PlainLanguageCopy.formatIsoTimestamp(
                iso = "2026-12-21T16:00:00Z",
                zone = ZoneOffset.UTC,
                locale = Locale.US,
            )
        assertTrue("formatted ISO timestamp should contain year", formattedIso.contains("2026"))
        assertEquals(emptyList<String>(), findJargonViolations(formattedIso))

        val formattedEpoch =
            PlainLanguageCopy.formatEpochTimestamp(
                epochMillis = 1_766_332_800_000L,
                zone = ZoneOffset.UTC,
                locale = Locale.US,
            )
        assertEquals(emptyList<String>(), findJargonViolations(formattedEpoch))

        assertEquals("Phone Diary", PlainLanguageCopy.formatAppName("com.jeffers.phonediary"))
        assertEquals("Chat", PlainLanguageCopy.formatAppName("com.example.chat"))
        assertEquals(
            "Phone Diary, Chat",
            PlainLanguageCopy.formatAppList(listOf("com.jeffers.phonediary", "com.example.chat")),
        )

        assertEquals("Check for app update", PlainLanguageCopy.commandKindLabel("check_update"))
        assertEquals("Applied", PlainLanguageCopy.commandStateLabel("applied"))
        assertEquals("Screen text", PlainLanguageCopy.sensitiveReadCategoryLabel("screen_text"))
        assertEquals("Updating phone limits", PlainLanguageCopy.custodyActionLabel("publish_policy"))
        assertEquals("Up to date", PlainLanguageCopy.updateOutcomeLabel("NO_UPDATE"))
        assertEquals("Set-aside record", PlainLanguageCopy.auditTableLabel("dead_letters"))
        assertEquals("Strict", PlainLanguageCopy.hardeningProfileLabel("strict"))
        assertEquals("Dedicated security chip", PlainLanguageCopy.attestationLevelLabel("strongbox"))
    }

    @Test
    fun `device owner and proof primary formatters stay free of jargon`() {
        val status =
            DeviceOwnerStatus(
                isOwner = true,
                isDeviceAdmin = true,
                restrictions = emptyList(),
                uninstallBlocked = true,
                userControlDisabled = false,
                suspendedPackages = listOf("com.example.chat"),
                hiddenPackages = listOf("com.jeffers.phonediary"),
                lockTaskPackages = emptyList(),
                privateDns = "",
                vpn = "",
                frpAccounts = 0,
                readState = DeviceOwnerStatusReadState.CONFIRMED_OWNER,
            )
        val uninstallText = verifiedBoolean(status, setOf("uninstall_block"), status.uninstallBlocked)
        val userControlText = verifiedBoolean(status, setOf("user_control"), status.userControlDisabled)
        val suspendedText = verifiedAppList(status, setOf("suspended"), status.suspendedPackages, "none")
        val updateText =
            formatUpdateStatus(
                UpdateStatusState(
                    outcome = UpdateStatusOutcome.AWAITING_PARENT_PIN,
                    checkedAtEpochMillis = 1_766_332_800_000L,
                    versionCode = 2026041701,
                ),
            )
        val readLine = formatProofReadLine("screen_text", 3L, "2026-12-21T16:00:00Z")

        assertEquals("Yes", uninstallText)
        assertEquals("No", userControlText)
        assertEquals("Chat", suspendedText)
        assertTrue(readLine.startsWith("Screen text"))

        listOf(uninstallText, userControlText, suspendedText, updateText, readLine).forEach { line ->
            assertEquals("primary formatted line must be jargon-free: $line", emptyList<String>(), findJargonViolations(line))
        }
    }

    @Test
    fun `cited android screens isolate technical details and avoid jargon in primary copy`() {
        val ownerSource = codeOnly(mainSource("java/com/jeffers/phonediary/screens/DeviceOwnerStatusScreen.kt"))
        assertTrue("DeviceOwnerStatusScreen must use TechnicalDetailsDisclosure", ownerSource.contains("TechnicalDetailsDisclosure"))
        assertFalse("DeviceOwnerStatusScreen must not use ISO_LOCAL_DATE_TIME", ownerSource.contains("ISO_LOCAL_DATE_TIME"))
        assertFalse("DeviceOwnerStatusScreen must not format booleans with value.toString()", ownerSource.contains("value.toString()"))
        val ownerPrimary = stripTechnicalDisclosures(ownerSource)
        assertFalse("Hardening profile belongs in TechnicalDetailsDisclosure", ownerPrimary.contains("Hardening profile:"))
        assertFalse("Browser managed bundle belongs in TechnicalDetailsDisclosure", ownerPrimary.contains("Browser managed bundle:"))

        val proofSource = codeOnly(mainSource("java/com/jeffers/phonediary/screens/ProofAndPrivacyCard.kt"))
        assertTrue("ProofAndPrivacyCard must use TechnicalDetailsDisclosure", proofSource.contains("TechnicalDetailsDisclosure"))
        val proofPrimary = stripTechnicalDisclosures(proofSource)
        assertFalse("Security chip key belongs in TechnicalDetailsDisclosure", proofPrimary.contains("Security chip key:"))
        assertFalse("Running build hash belongs in TechnicalDetailsDisclosure", proofPrimary.contains("Running build:"))
        assertFalse("Rekor URL belongs in TechnicalDetailsDisclosure", proofPrimary.contains("search.sigstore.dev"))

        val transferSource = codeOnly(mainSource("java/com/jeffers/phonediary/screens/TransferBackupFlow.kt"))
        assertEquals(
            "TransferBackupFlow must not contain build-system jargon",
            emptyList<String>(),
            findJargonViolations(transferSource).filter { it.startsWith("build-system jargon") },
        )

        val auditParts = codeOnly(mainSource("java/com/jeffers/phonediary/screens/DiaryAuditParts.kt"))
        assertTrue("DiaryAuditParts must use TechnicalDetailsDisclosure", auditParts.contains("TechnicalDetailsDisclosure"))
        val auditPrimary = stripTechnicalDisclosures(auditParts)
        assertFalse("Raw table/rowId badge must not appear in primary row", auditPrimary.contains("\${row.table} \${row.rowId}"))
    }

    @Test
    fun `negative controls fail on raw booleans, ISO timestamps, package IDs, and snake_case enums`() {
        val booleanHits = findJargonViolations("Phone Diary uninstall blocked: true")
        assertTrue("must catch raw boolean literal", booleanHits.any { it.startsWith("raw boolean literal") })

        val isoHits = findJargonViolations("Last update check: installed at 2026-04-01T14:30:00")
        assertTrue("must catch raw ISO-8601 timestamp", isoHits.any { it.startsWith("raw ISO-8601 timestamp") })

        val pkgHits = findJargonViolations("Suspended apps: com.example.chat")
        assertTrue("must catch raw Android package ID", pkgHits.any { it.startsWith("raw Android package ID") })

        val enumHits = findJargonViolations("Waiting on a second signature for publish_policy")
        assertTrue("must catch raw snake_case enum", enumHits.any { it.startsWith("raw snake_case enum") })

        val buildJargonHits = findJargonViolations("A debug and a release build cannot install over each other.")
        assertTrue("must catch build-system jargon", buildJargonHits.any { it.startsWith("build-system jargon") })
    }
}
