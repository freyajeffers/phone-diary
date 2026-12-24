package com.jeffers.phonediary.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * R9-AN-07: the usage bucket cap is a loss, and a loss is reported.
 *
 * `todayBuckets()` sorted by foreground time and took the first
 * [SyncLimits.MAX_USAGE_BUCKETS] with nothing saying the rest existed, so a family
 * with more apps than the cap read a complete-looking day. The count travels in the
 * envelope's `usage_truncated_package_count` field: the buckets keep their wire shape,
 * because the server's ingest reads the array and a synthetic bucket would be a
 * package that was never in front.
 */
class UsageTruncationTest {
    private fun bucket(
        packageName: String,
        seconds: Int,
    ) = UsageBucket(
        localDate = "2026-12-23",
        packageName = packageName,
        foregroundSeconds = seconds,
    )

    @Test
    fun `a day under the cap reports no truncation`() {
        val capped = UsageCollector.capToLimit(List(3) { bucket("com.example.app$it", 60 - it) })

        assertEquals(3, capped.buckets.size)
        assertEquals(0, capped.truncatedPackageCount)
    }

    @Test
    fun `a day over the cap keeps the busiest and counts the rest`() {
        val all = (0 until SyncLimits.MAX_USAGE_BUCKETS + 7).map { bucket("com.example.app$it", 10_000 - it) }

        val capped = UsageCollector.capToLimit(all)

        assertEquals(SyncLimits.MAX_USAGE_BUCKETS, capped.buckets.size)
        assertEquals("every dropped package is counted, not just the first", 7, capped.truncatedPackageCount)
        assertEquals("the busiest app is kept", "com.example.app0", capped.buckets.first().packageName)
    }

    @Test
    fun `exactly the cap is not truncation`() {
        val all = (0 until SyncLimits.MAX_USAGE_BUCKETS).map { bucket("com.example.app$it", 10) }

        assertEquals(0, UsageCollector.capToLimit(all).truncatedPackageCount)
    }

    @Test
    fun `the envelope carries the count only when there is one`() {
        val truncated =
            SyncEnvelope(
                cycleId = "cycle",
                usage = listOf(bucket("com.example.app", 30)),
                usageTruncatedPackageCount = 4,
            )
        val encoded = SyncJson.encodeToString(SyncEnvelope.serializer(), truncated)
        assertEquals(
            4,
            Json
                .parseToJsonElement(encoded)
                .jsonObject["usage_truncated_package_count"]
                ?.jsonPrimitive
                ?.content
                ?.toInt(),
        )

        val whole = SyncJson.encodeToString(SyncEnvelope.serializer(), SyncEnvelope(cycleId = "c"))
        assertNull(
            "an untruncated day does not send the field at all",
            Json.parseToJsonElement(whole).jsonObject["usage_truncated_package_count"],
        )
    }

    @Test
    fun `the count is a sibling of the array, so no reader can mistake it for a bucket`() {
        val envelope =
            Json
                .parseToJsonElement(
                    """{"cycle_id":"c","usage":[{"local_date":"2026-12-23","package_name":"a","foreground_seconds":1}],"usage_truncated_package_count":2}""",
                ).jsonObject

        assertEquals(1, (envelope["usage"] as JsonArray).size)
        assertEquals("2", envelope["usage_truncated_package_count"]?.jsonPrimitive?.content)
    }
}
