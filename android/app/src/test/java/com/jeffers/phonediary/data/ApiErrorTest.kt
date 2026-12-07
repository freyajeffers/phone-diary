package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Test

class ApiErrorTest {
    @Test
    fun `every PT code the server can send maps to a named error`() {
        val expected =
            mapOf(
                "PT400" to ApiError.VALIDATION_FAILED,
                "PT401" to ApiError.UNAUTHENTICATED,
                "PT403" to ApiError.FORBIDDEN,
                "PT404" to ApiError.NOT_FOUND,
                "PT409" to ApiError.CONFLICT_STATE,
                "PT410" to ApiError.EXPIRED,
                "PT412" to ApiError.STALE_REVISION,
                "PT413" to ApiError.PAYLOAD_TOO_LARGE,
                "PT422" to ApiError.POLICY_INVALID,
                "PT429" to ApiError.RATE_LIMITED,
            )
        expected.forEach { (code, error) -> assertEquals(code, error, ApiError.fromCode(code)) }
    }

    @Test
    fun `an unknown or missing code does not crash the client`() {
        assertEquals(ApiError.UNKNOWN, ApiError.fromCode(null))
        assertEquals(ApiError.UNKNOWN, ApiError.fromCode(""))
        assertEquals(ApiError.UNKNOWN, ApiError.fromCode("23505"))
    }

    @Test
    fun `retry policy distinguishes transient from permanent`() {
        // Retrying a stale revision or a consumed invite forever would spin.
        assertEquals(SyncAction.RETRY_LATER, ApiError.RATE_LIMITED.syncAction())
        assertEquals(SyncAction.RETRY_LATER, ApiError.UNKNOWN.syncAction())
        assertEquals(SyncAction.RE_AUTHENTICATE, ApiError.UNAUTHENTICATED.syncAction())
        assertEquals(SyncAction.DROP_AND_REPORT, ApiError.STALE_REVISION.syncAction())
        assertEquals(SyncAction.DROP_AND_REPORT, ApiError.CONFLICT_STATE.syncAction())
        assertEquals(SyncAction.DROP_AND_REPORT, ApiError.EXPIRED.syncAction())
        assertEquals(SyncAction.DROP_AND_REPORT, ApiError.PAYLOAD_TOO_LARGE.syncAction())
        assertEquals(SyncAction.SURFACE_TO_USER, ApiError.FORBIDDEN.syncAction())
        // A batch the server refuses for its content is not a phone the family removed:
        // the sync path bisects it and drops the offending row, then retries.
        assertEquals(SyncAction.RETRY_LATER, ApiError.VALIDATION_FAILED.syncAction())
        assertEquals(SyncAction.RETRY_LATER, ApiError.POLICY_INVALID.syncAction())
    }
}
