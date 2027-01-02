package com.jeffers.phonediary.data

import com.jeffers.phonediary.screens.formatUpdateStatus
import com.jeffers.phonediary.ui.UserErrorMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.UnknownHostException

class UserErrorMapperTest {
    @Test
    fun `default mapper never leaks raw throwable message or diagnostic tokens`() {
        val raw = RuntimeException("PT404 SQLITE_CONSTRAINT_UNIQUE /data/user/0/secret.db")
        val mapped = UserErrorMapper.Default.message(raw, fallback = "Could not load.")
        assertEquals("Could not load.", mapped)
        assertFalse(mapped.contains("PT404"))
        assertFalse(mapped.contains("SQLITE_CONSTRAINT_UNIQUE"))
        assertFalse(mapped.contains("secret.db"))

        val detail =
            UserErrorMapper.Default.messageForDetail(
                detail = "clear_device_owner_rejected",
                fallback = "Could not complete the change.",
            )
        assertEquals("Could not complete the change.", detail)
        assertFalse(detail.contains("clear_device_owner_rejected"))
    }

    @Test
    fun `ErrorText forExport never interpolates raw non-API exception messages`() {
        val raw = IllegalStateException("PT500 internal_storage_corrupt /data/user/0/diary.db")
        val sentence = ErrorText.forExport(raw)
        assertFalse(sentence.contains("PT500"))
        assertFalse(sentence.contains("internal_storage_corrupt"))
        assertFalse(sentence.contains("diary.db"))
        assertTrue(sentence.isNotBlank())

        val rateLimited =
            ErrorText.forExport(
                ApiException(ApiError.RATE_LIMITED, "PT429 too many requests", rawCode = "PT429"),
            )
        assertFalse(rateLimited.contains("PT429"))
        assertTrue(rateLimited.contains("minute", ignoreCase = true))
    }

    @Test
    fun `ErrorTextUserErrorMapper maps ApiException, IOException, and detail tokens safely`() {
        val apiMsg =
            ErrorTextUserErrorMapper.message(
                ApiException(ApiError.UNAUTHENTICATED, "JWT expired raw_secret", rawCode = "PT401"),
            )
        assertFalse(apiMsg.contains("PT401"))
        assertFalse(apiMsg.contains("JWT"))
        assertFalse(apiMsg.contains("raw_secret"))

        val offlineMsg =
            ErrorTextUserErrorMapper.message(UnknownHostException("api.internal.example"))
        assertFalse(offlineMsg.contains("api.internal.example"))

        val ioMsg = ErrorTextUserErrorMapper.message(IOException("EACCES /storage/emulated/0"))
        assertFalse(ioMsg.contains("EACCES"))
        assertFalse(ioMsg.contains("/storage"))

        val unknownMsg =
            ErrorTextUserErrorMapper.message(
                RuntimeException("raw_snake_case_failure"),
                fallback = "Could not read your diary.",
            )
        assertEquals("Could not read your diary.", unknownMsg)
        assertFalse(unknownMsg.contains("raw_snake_case_failure"))

        val unknownDetail =
            ErrorTextUserErrorMapper.messageForDetail(
                detail = "PT503_UNKNOWN_INTERNAL_TOKEN",
                fallback = "Could not finish.",
            )
        assertEquals("Could not finish.", unknownDetail)
        assertFalse(unknownDetail.contains("PT503"))
        assertFalse(unknownDetail.contains("UNKNOWN_INTERNAL_TOKEN"))
    }

    @Test
    fun `formatUpdateStatus maps failed status detail through UserErrorMapper`() {
        val status =
            UpdateStatusState(
                outcome = UpdateStatusOutcome.FAILED,
                checkedAtEpochMillis = 0L,
                versionCode = 0,
                detail = "PT500_APK_VERIFY_FAIL: signature mismatch at /tmp/update.apk",
            )
        val formatted = formatUpdateStatus(status)
        assertTrue(formatted.startsWith("failed"))
        assertFalse(formatted.contains("PT500"))
        assertFalse(formatted.contains("APK_VERIFY_FAIL"))
        assertFalse(formatted.contains("/tmp/update.apk"))
    }
}
