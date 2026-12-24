package com.jeffers.phonediary.data

import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.mainSourceInAnyModule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * A session that exists but can never be renewed.
 *
 * The phone-returns-to-setup symptom has more than one cause, and one of them is a stored
 * session with no refresh token: it works for an hour, then every call is a 401 that no
 * retry can fix, and the screen says nothing useful. These pin the three places that used
 * to let such a session through quietly:
 *
 *  * pairing, which wrote it to `device.json` (now [DeviceStore.savePaired] refuses);
 *  * a refresh answer that omits the token, which used to erase the stored one
 *    ([DeviceStore.updateSession] now keeps it);
 *  * the sync pass, which used to run on it and file the eventual failure under a value
 *    that meant something else ([ApiError.syncProblem] now names it).
 */
@RunWith(RobolectricTestRunner::class)
class UnusableSessionTest {
    @get:Rule
    val storage = StorageRule()

    private val context
        get() =
            androidx.test.core.app
                .ApplicationProvider
                .getApplicationContext<android.content.Context>()

    private fun enrollment(
        access: String = "access-token",
        refresh: String? = "refresh-token",
    ) = Enrollment(
        deviceId = "device-1",
        familyId = "family-1",
        keyFingerprint = "fingerprint",
        publicKeyPem = "public-key",
        wrappedPrivateKey = "wrapped-key",
        accessToken = access,
        refreshToken = refresh,
    )

    private fun store() =
        DeviceStore(
            context,
            wrapSecret = { bytes, aad -> "$aad|" + b64(bytes) },
            unwrapSecret = { stored, aad ->
                require(stored.startsWith("$aad|")) { "ciphertext was written for a different slot" }
                decode(stored.substringAfter('|'))
            },
            keystoreAvailable = { true },
        )

    private fun b64(bytes: ByteArray): String =
        java.util.Base64
            .getEncoder()
            .encodeToString(bytes)

    private fun decode(text: String): ByteArray =
        java.util.Base64
            .getDecoder()
            .decode(text)

    @Test
    fun `a tokenless stored session never reads as a healthy enrollment`() {
        // What a legacy record or a dropped refresh ciphertext leaves behind: an access
        // token, no way to renew it.
        store().save(enrollment(refresh = null))
        val loaded = store().load()!!

        assertEquals("missing_refresh_token", loaded.toSession().missingToken())
        assertEquals(
            ApiError.AUTH_SESSION_UNUSABLE,
            loaded.toSession().unusableException()?.error,
        )
    }

    @Test
    fun `the stored problem has its own value, distinct from expiry and removal`() {
        val stored = SyncProblem.SESSION_UNUSABLE

        assertEquals("SESSION_UNUSABLE", stored)
        assertTrue(SyncProblem.isBlocking(stored))
        assertEquals(
            "a session problem is not device removal",
            "DEVICE_UNKNOWN",
            SyncProblem.kind(SyncProblem.DEVICE_UNKNOWN),
        )
        assertEquals(
            "a session problem is not expiry",
            "REAUTH_REQUIRED",
            SyncProblem.kind(SyncProblem.REAUTH_REQUIRED),
        )

        val text = SyncProblem.sentence(stored, "Winslow House", 0, 0)
        assertTrue(text, text.contains("could not be kept up to date"))
        assertTrue("the sentence must say who cannot be reached", text.contains("Winslow House"))
        assertTrue("and what to do", text.contains("Pair it again"))
    }

    @Test
    fun `the error maps to the session problem, not to a network retry`() {
        assertEquals(SyncProblem.SESSION_UNUSABLE, ApiError.AUTH_SESSION_UNUSABLE.syncProblem())
        assertEquals(SyncAction.SURFACE_TO_USER, ApiError.AUTH_SESSION_UNUSABLE.syncAction())
        // A network failure is the case this must stay distinguishable from.
        assertNull(ApiError.UNKNOWN.syncProblem())
        assertEquals(SyncAction.RETRY_LATER, ApiError.UNKNOWN.syncAction())
        // And the neighbours keep their own values.
        assertEquals(SyncProblem.REAUTH_REQUIRED, ApiError.UNAUTHENTICATED.syncProblem())
        assertEquals(SyncProblem.DEVICE_UNKNOWN, ApiError.FORBIDDEN.syncProblem())
    }

    /**
     * The sync pass, the refresh worker and the pairing save are where this used to leak.
     * They need a Context, WorkManager and a network to run, so what is checked is that
     * each one consults the shared predicate before using the session.
     */
    @Test
    fun `every path that uses a stored session checks it first`() {
        val worker = mainSource("java/com/jeffers/phonediary/sync/SyncWorker.kt")
        val load = worker.indexOf("val enrollment = store.load() ?: return ListenableWorker.Result.success()")
        val check = worker.indexOf("enrollment.toSession().missingToken()", load)
        val restore = worker.indexOf("api.restoreSession(enrollment.toSession())", load)
        assertTrue("the sync pass must load the enrollment", load >= 0)
        assertTrue("and refuse an unusable session before restoring it", check in (load + 1)..<restore)

        val refreshLoad = worker.indexOf("val enrollment = store.load() ?: return@withContext Result.success()")
        val refreshGuard = worker.indexOf("enrollment.toSession().missingToken()", refreshLoad)
        val refreshCall = worker.indexOf("api.refreshSession()", refreshLoad)
        assertTrue("the refresh worker must load the enrollment", refreshLoad >= 0)
        assertTrue(
            "the refresh worker must check missingToken before refreshing",
            refreshGuard in (refreshLoad + 1)..<refreshCall,
        )

        val pairing = mainSource("java/com/jeffers/phonediary/pairing/EnrollmentService.kt")
        assertEquals(
            "pairing must save through the guard, never the plain writer",
            0,
            Regex("DeviceStore\\(context\\)\\.save\\(").findAll(pairing).count(),
        )
        // pair() and rePair() are the two writers here: recovery saves from its own decision
        // object (RecoveryAttempt), and every write goes through a guarded writer. rePair
        // uses the authoritative replacement so a concurrent sync generation cannot make
        // its just-confirmed binding a silent no-op.
        assertEquals(
            "pairing saves its enrollment through the guard",
            1,
            Regex("DeviceStore\\(context\\)\\.savePaired\\(").findAll(pairing).count(),
        )
        assertEquals(
            "re-pairing persists authoritatively through the guard",
            1,
            Regex("replaceEnrollmentAuthoritatively\\(").findAll(pairing).count(),
        )

        // Recovery writes from its own decision object, and only through guarded writers:
        // savePaired for a phone with nothing stored, applyRecovery for the ordinary case
        // (both refuse a session that cannot be renewed). Never the plain whole-document save.
        val attempt = mainSourceInAnyModule("java/com/jeffers/phonediary/data/RecoveryAttempt.kt")
        assertEquals(
            "recovery must never write the plain whole-document save",
            0,
            Regex("store\\.save\\(").findAll(attempt).count(),
        )
        assertTrue("recovery saves a first record through the guard", attempt.contains("store.savePaired("))
        assertTrue("and re-binds an existing one in place", attempt.contains("store.applyRecovery("))

        val screen = mainSource("java/com/jeffers/phonediary/screens/OnboardingScreen.kt")
        assertTrue(
            "the pairing screen must show the sentence for the unusable-session error",
            screen.contains("ErrorText.forPairing"),
        )
    }

    @Test
    fun `the pairing refusal leaves the existing enrollment untouched`() {
        val file = File(context.noBackupFilesDir, "device.json")
        store().save(enrollment("old-access", "old-refresh"))
        val before = file.readText()

        val refused =
            runCatching { store().savePaired(enrollment("new-access", null)) }.exceptionOrNull()

        assertEquals(ApiError.AUTH_SESSION_UNUSABLE, (refused as ApiException).error)
        assertEquals("the previous pairing must survive a refused one", before, file.readText())
    }
}
