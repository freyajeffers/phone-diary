package com.jeffers.phonediary.comms

import org.junit.Assert.assertEquals
import org.junit.Test

class SmsLogCollectorTest {
    @Test
    fun crisisAddressesAreDroppedByDigitsOnly() {
        assertEquals(true, SmsLogCollector.isCrisisAddress("988"))
        assertEquals(true, SmsLogCollector.isCrisisAddress("741741"))
        assertEquals(false, SmsLogCollector.isCrisisAddress("+1 555 0100"))
        assertEquals(true, SmsLogCollector.isCrisisAddress("1-800-273-8255"))
    }

    @Test
    fun verificationCodesAreRedactedInBothDirections() {
        assertEquals(
            "Your [REDACTED_VERIFICATION_CODE] is ready",
            SmsLogCollector.redactOtp("Your code 123456 is ready"),
        )
        assertEquals(
            "[REDACTED_VERIFICATION_CODE]",
            SmsLogCollector.redactOtp("123456 is your verification code"),
        )
    }
}
