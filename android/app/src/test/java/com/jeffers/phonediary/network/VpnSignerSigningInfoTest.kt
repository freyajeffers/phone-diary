package com.jeffers.phonediary.network

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.content.pm.SigningInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * R12-AN-03, through the real platform read: what [VpnSigner.signerDigests] makes of the
 * signing information an installed package carries.
 *
 * [VpnSignerTest] pins the decision given a list of digests. This one pins the list: that a
 * rotated app contributes only its *current* signer so a pin can follow the rotation, that a
 * co-signed app contributes every certificate rather than the last one, and that a package
 * with nothing to read is a refusal rather than a pass. The package is installed into
 * Robolectric's package manager with a real `SigningInfo`, so the platform classes under test
 * are the ones the phone runs.
 */
@RunWith(RobolectricTestRunner::class)
class VpnSignerSigningInfoTest {
    private lateinit var context: Context
    private val packageName = "com.example.vpn"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    private fun certificate(seed: String): Signature = Signature(seed.toByteArray())

    private fun digestOf(seed: String): String = VpnSigner.sha256(seed.toByteArray())

    /** Installs [packageName] carrying [info], the way the platform would hand it back. */
    private fun install(info: SigningInfo) {
        val packageInfo =
            PackageInfo().apply {
                packageName = this@VpnSignerSigningInfoTest.packageName
                signingInfo = info
            }
        shadowOf(context.packageManager).installPackage(packageInfo)
    }

    private fun signingInfo(
        signers: List<Signature>,
        history: List<Signature>? = null,
    ): SigningInfo =
        SigningInfo().also { info ->
            val shadow = shadowOf(info)
            shadow.setSignatures(signers.toTypedArray())
            // An empty array is not "no history": the shadow treats a non-null array as a
            // rotation history and returns it as such. Only a real history is set.
            history?.let { shadow.setPastSigningCertificates(it.toTypedArray()) }
        }

    @Test
    fun `a single signed package reports exactly its certificate`() {
        install(signingInfo(listOf(certificate("current"))))

        assertEquals(listOf(digestOf("current")), VpnSigner.signerDigests(context, packageName))
    }

    @Test
    fun `a rotated package reports its current signer, not the history`() {
        // old -> new: the history is oldest first, current last. A policy updated to the new
        // key must accept the app; one still naming the old key must not silently accept an
        // APK that only the old key signed.
        val old = certificate("old")
        val current = certificate("new")
        install(signingInfo(listOf(current), history = listOf(old, current)))
        assertEquals(listOf(old, current), signingHistoryOf(packageName))

        val digests = VpnSigner.signerDigests(context, packageName)

        assertEquals(listOf(digestOf("new")), digests)
        assertFalse("the retired key must not survive the history", digestOf("old") in digests)
        assertTrue(VpnSigner.verdict(digestOf("new"), digests).accepted)
        assertFalse(VpnSigner.verdict(digestOf("old"), digests).accepted)
    }

    /** The platform's rotation history as the fixture left it, to prove the case is the one meant. */
    private fun signingHistoryOf(packageName: String): List<Signature> =
        context.packageManager
            .getPackageInfo(
                packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            ).signingInfo
            ?.signingCertificateHistory
            ?.toList()
            .orEmpty()

    @Test
    fun `a co-signed package reports every certificate and is refused`() {
        // Two independent signers. Keeping only the last certificate would accept this
        // package whenever the pinned key happens to be the last one, which is exactly the
        // co-signed build the pin exists to stop.
        val pinned = certificate("pinned")
        val other = certificate("other")
        install(signingInfo(listOf(pinned, other)))

        val digests = VpnSigner.signerDigests(context, packageName)

        assertEquals(setOf(digestOf("pinned"), digestOf("other")), digests.toSet())
        assertEquals(2, digests.size)
        val verdict = VpnSigner.verdict(digestOf("pinned"), digests)
        assertFalse("a co-signed VPN must not be accepted by matching one of its signers", verdict.accepted)
        assertEquals(VpnSigner.REASON_NOT_SINGLE, verdict.reason)
    }

    @Test
    fun `two different certificates are two different digests`() {
        // Guards the digest itself: a truncated or constant hash would make every pin match.
        assertNotEquals(digestOf("pinned"), digestOf("other"))
    }

    @Test
    fun `a package with no signing information is refused, not trusted`() {
        install(signingInfo(emptyList()))

        assertEquals(emptyList<String>(), VpnSigner.signerDigests(context, packageName))
        assertEquals(
            VpnSigner.REASON_NOT_INSTALLED,
            VpnSigner.verdict(digestOf("pinned"), VpnSigner.signerDigests(context, packageName)).reason,
        )
    }

    @Test
    fun `an absent package is refused, not trusted`() {
        assertEquals(emptyList<String>(), VpnSigner.signerDigests(context, "com.example.absent"))
    }

    @Test
    fun `a mismatched certificate is refused even when the package is installed`() {
        install(signingInfo(listOf(certificate("someone-else"))))

        val digests = VpnSigner.signerDigests(context, packageName)

        assertEquals(listOf(digestOf("someone-else")), digests)
        val verdict = VpnSigner.verdict(digestOf("pinned"), digests)
        assertFalse(verdict.accepted)
        assertEquals(VpnSigner.REASON_MISMATCH, verdict.reason)
    }

    @Test
    fun `a single-signer package with no certificate is refused, not read as empty-and-fine`() {
        // A package that answers with a signing info but no certificate must not be treated
        // as "nothing to compare, so nothing wrong".
        assertNull(VpnSigner.currentSigners(emptyList(), multiSigner = false))
        assertNull(VpnSigner.currentSigners(emptyList(), multiSigner = true))
    }

    @Test
    fun `a co-signed package keeps every signer so none can be dropped`() {
        val first = certificate("first")
        val second = certificate("second")

        assertEquals(listOf(first, second), VpnSigner.currentSigners(listOf(first, second), multiSigner = true))
        assertEquals(
            listOf(second),
            VpnSigner.currentSigners(listOf(first, second), multiSigner = false),
        )
    }
}
