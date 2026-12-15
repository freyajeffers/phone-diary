package com.jeffers.phonediary.update

import com.jeffers.phonediary.data.ManagedDevicePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reading the parent's pin out of a signed policy, and the clock it is measured against.
 *
 * The parse is the boundary between a document a parent edited and a decision a phone makes, so
 * the cases below are the two ways it can go wrong: reading a pin out of something that is not
 * one (which would install a build nobody approved) and refusing a pin that is one (which would
 * quietly stop updates for a family that did everything right). Both directions are asserted,
 * because only one of them is visible on the portal.
 */
class SelfUpdatePinParseTest {
    private val apk = "ab".repeat(32)
    private val signer = "4f7bdc2092c4856fec465f97c36afe703fbea2473d6328e0887e50a40b8d7723"

    private fun body(gate: String) =
        """{"rules":{"collection":{"required":["usage"]}},
           "device_owner":{"auto_update":{"enabled":true,$gate}}}"""

    private fun policy(gate: String) = ManagedDevicePolicy.fromBody(body(gate))

    private fun completeGate(
        mode: String = "parent_pinned",
        apkSha: String = apk,
        versionCode: String = "2026120801",
        signerSha: String = signer,
        expiresAt: String = "2026-12-21T16:00:00Z",
        extra: String = "",
    ) = """"release_gate":{"mode":"$mode","allowed_apk_sha256":"$apkSha",
        "allowed_version_code":$versionCode,"allowed_signer_sha256":"$signerSha",
        "expires_at":"$expiresAt"$extra}"""

    @Test
    fun `a complete gate is read out of the signed body`() {
        val pin = policy(completeGate()).selfUpdatePin
        assertEquals(apk, pin?.apkSha256)
        assertEquals(2026120801, pin?.versionCode)
        assertEquals(signer, pin?.signerSha256)
        assertEquals("2026-12-21T16:00:00Z", pin?.expiresAt)
    }

    @Test
    fun `the optional provenance fields ride along when they are the right shape`() {
        val pin = policy(completeGate(extra = ""","git_tag":"v0.28.0","rekor_log_index":148291044""")).selfUpdatePin
        assertEquals("v0.28.0", pin?.gitTag)
        assertEquals(148291044L, pin?.rekorLogIndex)
    }

    @Test
    fun `an optional field of the wrong shape is dropped rather than taking the pin with it`() {
        // A tag is provenance a parent may want to read; it is not what decides an install, so a
        // malformed one is dropped while the gate itself stays usable.
        val pin = policy(completeGate(extra = ""","git_tag":"0.28.0","rekor_log_index":-1""")).selfUpdatePin
        assertEquals(apk, pin?.apkSha256)
        assertNull(pin?.gitTag)
        assertNull(pin?.rekorLogIndex)
    }

    @Test
    fun `a policy written before the gate existed carries none, and that is not an error`() {
        assertNull(ManagedDevicePolicy.fromBody("""{"device_owner":{"auto_update":true}}""").selfUpdatePin)
        assertNull(ManagedDevicePolicy.fromBody("""{"device_owner":{"auto_update":{"enabled":true}}}""").selfUpdatePin)
    }

    @Test
    fun `a mode this build does not implement is not a pin`() {
        assertNull(policy(completeGate(mode = "server_pinned")).selfUpdatePin)
    }

    @Test
    fun `uppercase hex is normalised so a shouting portal still produces a usable pin`() {
        assertEquals(apk, policy(completeGate(apkSha = apk.uppercase())).selfUpdatePin?.apkSha256)
    }

    @Test
    fun `a digest that is not sixty-four hex characters is not a pin`() {
        assertNull(policy(completeGate(apkSha = apk.dropLast(2))).selfUpdatePin?.apkSha256)
        assertNull(policy(completeGate(signerSha = "not-a-digest")).selfUpdatePin)
    }

    @Test
    fun `a version code outside the installable range is not a pin`() {
        assertNull(policy(completeGate(versionCode = "0")).selfUpdatePin)
        assertNull(policy(completeGate(versionCode = "2147483648")).selfUpdatePin)
        // A quoted version code is read, because JSON encoders disagree about which one an
        // integer is and the validator has already refused anything that is not a number.
        assertEquals(2026120801, policy(completeGate(versionCode = "\"2026120801\"")).selfUpdatePin?.versionCode)
    }

    @Test
    fun `an expiry that is not the UTC form the phone parses is not a pin`() {
        assertNull(policy(completeGate(expiresAt = "2026-12-21 16:00:00")).selfUpdatePin)
        // The phone reads the stamp with `Instant.parse`, which wants a `Z`; an offset that
        // means the same instant is still not the spelling this contract settles on.
        assertNull(policy(completeGate(expiresAt = "2026-12-21T16:00:00+00:00")).selfUpdatePin)
    }

    // ---------------------------------------------------------------------------------
    // The clock the expiry is measured against
    // ---------------------------------------------------------------------------------
    @Test
    fun `no anchor means no trusted time`() {
        val clock = UpdateClockAnchor.project(null, bootCount = 7, elapsedMillis = 1_000, wallMillis = 42L)
        assertFalse(clock.anchored)
        assertEquals(42L, clock.nowMillis)
    }

    @Test
    fun `an anchor from an earlier boot is discarded`() {
        val anchor = SyncAnchor(bootCount = 6, elapsedMillis = 1_000, serverMillis = 1_796_745_600_000L)
        val clock = UpdateClockAnchor.project(anchor, bootCount = 7, elapsedMillis = 5_000, wallMillis = 42L)
        assertFalse(clock.anchored)
    }

    @Test
    fun `within one boot the clock advances with elapsed time and ignores the wall clock`() {
        val anchor = SyncAnchor(bootCount = 7, elapsedMillis = 1_000, serverMillis = 1_796_745_600_000L)
        // The wall clock says 1970; elapsed time says one minute has passed, and it wins.
        val clock = UpdateClockAnchor.project(anchor, bootCount = 7, elapsedMillis = 61_000, wallMillis = 42L)
        assertTrue(clock.anchored)
        assertEquals(1_796_745_660_000L, clock.nowMillis)
    }

    @Test
    fun `an anchor nothing has corroborated for a week is not trusted`() {
        val anchor = SyncAnchor(bootCount = 7, elapsedMillis = 1_000, serverMillis = 1_796_745_600_000L)
        val clock =
            UpdateClockAnchor.project(
                anchor,
                bootCount = 7,
                elapsedMillis = 1_000 + UpdateClockAnchor.MAX_AGE_MILLIS + 1,
                wallMillis = 42L,
            )
        assertFalse(clock.anchored)
    }

    @Test
    fun `a monotonic reading that went backwards is not an anchor`() {
        val anchor = SyncAnchor(bootCount = 7, elapsedMillis = 90_000, serverMillis = 1_796_745_600_000L)
        val clock = UpdateClockAnchor.project(anchor, bootCount = 7, elapsedMillis = 1_000, wallMillis = 42L)
        assertFalse(clock.anchored)
    }

    @Test
    fun `the server's own timestamp is read in both spellings Postgres emits`() {
        assertEquals(1_796_745_600_000L, UpdateClockAnchor.epochMillis("2026-12-08T16:00:00Z"))
        assertEquals(1_796_745_600_123L, UpdateClockAnchor.epochMillis("2026-12-08T16:00:00.123456+00:00"))
        assertEquals(0L, UpdateClockAnchor.epochMillis(null))
        assertEquals(0L, UpdateClockAnchor.epochMillis("yesterday"))
    }
}
