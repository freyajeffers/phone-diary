package com.jeffers.phonediary.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class ProofSummaryTest {
    private val running = "b".repeat(64)
    private val other = "c".repeat(64)

    private val enrollment =
        Enrollment(
            deviceId = "d0000000-0000-4000-8000-0000000000d1",
            familyId = "f0000000-0000-4000-8000-0000000000f1",
            familyName = "Winslow household",
            deviceName = "Freya's phone",
            keyFingerprint = "fp-test-1",
            publicKeyPem = "pem",
        )

    private val rpc =
        Json
            .parseToJsonElement(
                """
                {
                  "device": {
                    "id": "d0000000-0000-4000-8000-0000000000d1",
                    "key_fingerprint": "fp-test-1",
                    "attestation_level": "strongbox",
                    "app_version": "1.0.0",
                    "apk_sha256": "$running"
                  },
                  "pinned_apk_sha256": ["$other", "$running"],
                  "sensitive_reads": [
                    {"category": "diary", "rows": 3, "created_at": "2026-12-14T18:00:00.000Z"}
                  ],
                  "pending_cosign": {"action": "reset_device", "expires_at": "2026-12-15T09:00:00Z"},
                  "deletion": {"state": "pending_deletion", "execute_after": "2026-12-17T18:00:00Z"}
                }
                """.trimIndent(),
            ).jsonObject

    @Test
    fun `apk digest hashes bytes and refuses a non-digest`() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            ApkDigest.sha256("abc".toByteArray(Charsets.UTF_8)),
        )
        assertNull(ApkDigest.sha256(java.io.File("/definitely/not/here.apk")))
    }

    @Test
    fun `pinned parity is true only when a reported digest matches a pinned one`() {
        assertEquals(true, ApkDigest.matchesPinned(running, listOf(other, running.uppercase())))
        assertEquals(false, ApkDigest.matchesPinned(running, listOf(other)))
        assertNull(ApkDigest.matchesPinned("not-a-digest", listOf(running)))
        assertNull(ApkDigest.matchesPinned(running, emptyList()))
    }

    @Test
    fun `the summary parses the RPC answer into typed facts`() {
        val summary = ProofSummary.parse(rpc)!!
        assertEquals("fp-test-1", summary.keyFingerprint)
        assertEquals("strongbox", summary.attestationLevel)
        assertEquals(running, summary.apkSha256)
        assertEquals(listOf(other, running), summary.pinnedApkSha256)
        assertEquals(true, summary.apkParity)
        assertEquals(1, summary.reads.size)
        assertEquals("diary", summary.reads[0].category)
        assertEquals(3L, summary.reads[0].rows)
        assertEquals("reset_device", summary.pending?.action)
        assertEquals("pending_deletion", summary.deletionState)
        assertEquals("2026-12-17T18:00:00Z", summary.deletionExecuteAfter)
        assertNull(summary.rekorLogIndex)
    }

    @Test
    fun `a reply with no device block is nothing to show, not a crash`() {
        assertNull(ProofSummary.parse(Json.parseToJsonElement("{}").jsonObject))
        assertNull(ProofSummary.parse(Json.parseToJsonElement("{\"device\": \"nope\"}").jsonObject))
    }

    @Test
    fun `the exported proof names the parity and every fact the card draws`() {
        val summary = ProofSummary.parse(rpc)!!
        val exported = summary.toJson(enrollment, "2026-12-14T19:00:00Z")
        assertEquals("phone-diary-device-proof", exported["kind"].toString().trim('"'))
        assertEquals("match", exported["apk_parity"].toString().trim('"'))
        assertEquals(enrollment.deviceId, exported["device"]!!.jsonObject["id"].toString().trim('"'))
        assertTrue(exported.toString().contains("\"category\":\"diary\""))
        assertTrue(exported.toString().contains("pending_deletion"))
        assertTrue(exported.toString().contains(running))
        val mismatched = summary.copy(apkSha256 = "d".repeat(64))
        assertEquals("mismatch", mismatched.toJson(enrollment, "now")["apk_parity"].toString().trim('"'))
        val unknown = summary.copy(apkSha256 = "", pinnedApkSha256 = emptyList())
        assertEquals("unverified", unknown.toJson(enrollment, "now")["apk_parity"].toString().trim('"'))
        assertFalse(exported.toString().contains("rekor_log_index"))
    }

    @Test
    fun `a rekor index is exported when one exists`() {
        val withLog = Json.parseToJsonElement(rpc.toString().dropLast(1) + ", \"rekor_log_index\": \"148291044\"}").jsonObject
        val summary = ProofSummary.parse(withLog)!!
        assertEquals("148291044", summary.rekorLogIndex)
        assertTrue(summary.toJson(enrollment, "now").toString().contains("148291044"))
    }

    @Test
    fun `the file name is safe and stamped in UTC`() {
        assertEquals(
            "phone-diary-proof-freya-s-phone-20261214-190000.json",
            ProofSummary.fileName("Freya's phone", Instant.parse("2026-12-14T19:00:00Z")),
        )
        assertEquals(
            "phone-diary-proof-phone-20261214-190000.json",
            ProofSummary.fileName("   ", Instant.parse("2026-12-14T19:00:00Z")),
        )
    }
}
