package com.jeffers.phonediary.media

import org.junit.Assert.assertNull
import org.junit.Test

class QrPairingAndCheckInCameraTest {
    @Test
    fun pairingCodeAcceptsOnlyBoundedAllowedUris() {
        assertNull(QrPairingAndCheckInCamera.extractPairingCode("https://evil.example/pair?code=abc123"))
        assertNull(QrPairingAndCheckInCamera.extractPairingCode("phonediary://other?code=abc123"))
    }
}
