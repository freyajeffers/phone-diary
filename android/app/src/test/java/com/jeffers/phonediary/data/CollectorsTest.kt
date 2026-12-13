package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextSnapshotCollectorTest {
    @Test fun firstSnapshotIsDue() {
        assertTrue(ContextSnapshotDecision.isDue(0L, 1L))
    }

    @Test fun intervalIsClampedAndDueUsesMilliseconds() {
        assertFalse(ContextSnapshotDecision.isDue(1_000L, 60_000L, 1L))
        assertTrue(ContextSnapshotDecision.isDue(1_000L, 61_000L, 60L))
        assertFalse(ContextSnapshotDecision.isDue(1_000L, 3_600_999L, 3601L))
    }
}

class CommsMetadataCollectorTest {
    private val hash = "a".repeat(64)

    @Test fun validRowContainsOnlyMetadata() {
        val decision = CommsMetadataCollector.decide(hash, "incoming", "2026-12-09T20:00:00Z", 12, "com.example.phone")
        assertTrue(decision is CommsMetadataCollector.Decision.Accepted)
        val row = (decision as CommsMetadataCollector.Decision.Accepted).row
        assertFalse(row.containsKey("body"))
        assertFalse(row.containsKey("number"))
        assertEquals("incoming", row["direction"]?.toString()?.trim('"'))
    }

    @Test fun malformedPeerAndDurationAreRejected() {
        assertTrue(CommsMetadataCollector.decide("A".repeat(64), "incoming", "now", 0) is CommsMetadataCollector.Decision.Rejected)
        assertTrue(CommsMetadataCollector.decide(hash, "incoming", "now", 86_401) is CommsMetadataCollector.Decision.Rejected)
    }

    @Test fun permissionVocabularyIsExplicit() {
        assertEquals("granted", CommsMetadataCollector.permissionState(true))
        assertEquals("denied", CommsMetadataCollector.permissionState(false))
    }
}
