package com.jeffers.phonediary.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.allMainSources
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.mainSourceInAnyModule
import com.jeffers.phonediary.pairing.EnrollmentService
import com.jeffers.phonediary.screens.shouldPollEnrollment
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files

/**
 * What a re-pair must forget.
 *
 * Pairing binds this phone to a family, and a phone can be paired again into a different
 * one. A pause, a queue of undelivered events, or the child's own capture receipt from the
 * previous family are all facts about that family: leaving them behind keeps a stranger's
 * app blocked, uploads one household's diary into another's page, or shows the child a
 * receipt for a family they are no longer in.
 *
 * `EnrollmentService.pair` cannot be called from a JVM test — it signs in, enrolls over the
 * network and wraps a Keystore key — so these pin the two halves that can be checked
 * without a phone: each store's `clear()` really empties it, and the pairing source wipes
 * only after the new enrollment is durably saved. The order is the invariant that matters:
 * a failed pairing must leave the previous enrollment whole, and a push wake-up must not
 * start a sync between the save and the wipe.
 */
@RunWith(RobolectricTestRunner::class)
class PreviousEnrollmentWipeTest {
    @get:Rule
    val storage = StorageRule()

    private fun event(id: String) =
        DeviceEvent(
            eventId = id,
            eventType = "SCREEN_TEXT",
            observedAt = "2026-11-30T00:00:00Z",
            payload = JsonObject(emptyMap()),
        )

    @Test
    fun `queued events from the previous family are dropped`() {
        val store = EventStore(storage.database)
        store.append(event("old-family-event"))
        assertEquals(1, store.size())

        store.clear()

        assertEquals(0, store.size())
    }

    @Test
    fun `the child's receipt from the previous family is dropped`() {
        val log = CaptureLog(storage.database)
        log.record("NOTIFICATION_POSTED", "messages", 1_700_000_000_000L)
        assertEquals(1, log.all().size)

        log.clear()

        assertTrue(log.all().isEmpty())
    }

    @Test
    fun `pairing wipes before the new enrollment is saved`() {
        val source = mainSourceInAnyModule("java/com/jeffers/phonediary/pairing/EnrollmentService.kt")
        val saved = source.indexOf("DeviceStore(context).savePaired(enrollment)")
        assertTrue("the new enrollment must be saved during pairing", saved >= 0)

        val wipes =
            listOf(
                "PolicyStore(context).clear()",
                "BonusStore(context).clear()",
                "UsageLedger(context).clear()",
                "PauseStore(context).clear()",
                "EventStore(context).clear()",
                "ScreenScreenshotStore(context).clear()",
                "CaptureLog.forContext(context).clear()",
                "SplitCustodyStore(context).clearCustody()",
            )
        val wipeHelper = source.indexOf("private fun clearPreviousFamilyStores")
        assertTrue("pairing must invoke the wipe helper before saving", source.indexOf("clearPreviousFamilyStores(context)") < saved)
        assertTrue("the wipe helper must exist", wipeHelper >= 0)
        for (wipe in wipes) {
            assertTrue("$wipe must run in the wipe helper", source.indexOf(wipe, wipeHelper) >= 0)
        }

        assertTrue(
            "old push cleanup must be prepared before saving the replacement",
            source.indexOf("PushEndpointCleanup.prepareForIdentityClear(context, previous)") < saved,
        )

        // Registration at the end: a push wake-up can start a sync immediately, so it must
        // not be able to run before the wipe or before the new enrollment is durable.
        val registered = source.indexOf("UnifiedPushRegistrar.registerIfAvailable(context)")
        assertTrue("push registration must still happen during pairing", registered > saved)
        assertTrue("the wipe helper call must precede push registration", source.indexOf("clearPreviousFamilyStores(context)") < registered)
    }

    /**
     * A re-pair must not leave the previous family's record in the file's blocks.
     *
     * `AtomicFileStore.writeText` renames a staged document over the old one, which releases the
     * old inode without touching it. The alias here is a hard link to that inode: it survives the
     * rename, so what it reads afterwards is exactly what a filesystem-level reader would find
     * where the previous enrollment used to be. With the plain rename it is still the old JSON;
     * with [AtomicFileStore.replaceErasingOld] it is the zeroed file `SecureErase` left behind.
     */
    @Test
    fun `a re-pair erases the previous device's record instead of renaming over it`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = fakeStore(context)
        val file = File(context.noBackupFilesDir, "device.json")
        store.save(enrollment("device-old"))
        val before = file.readBytes()

        val alias = File(context.noBackupFilesDir, "device.json-as-found")
        Files.createLink(alias.toPath(), file.toPath())
        try {
            store.save(enrollment("device-new"))

            assertTrue("the new enrollment must be readable", file.readText().contains("device-new"))
            val leftover = alias.readBytes()
            assertEquals("erasure overwrites the file rather than shortening it", before.size, leftover.size)
            assertTrue("the previous family's record must be gone", leftover.all { byte -> byte == 0.toByte() })
        } finally {
            alias.delete()
        }
    }

    /** The control: an ordinary save is the same record, and keeps the cheap atomic rename. */
    @Test
    fun `an ordinary save of the same device keeps the previous inode untouched`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = fakeStore(context)
        val file = File(context.noBackupFilesDir, "device.json")
        store.save(enrollment("device-one"))
        val before = file.readBytes()

        val alias = File(context.noBackupFilesDir, "device.json-as-found")
        Files.createLink(alias.toPath(), file.toPath())
        try {
            store.save(enrollment("device-one").copy(lastSyncAtEpochMillis = 42))

            assertTrue("the same phone's newer record must be readable", file.readText().contains("42"))
            assertNotEquals("a token rotation must not pay for an erase", 0, alias.readBytes().size)
            assertTrue(
                "the previous document is only released, not rewritten",
                alias.readBytes().contentEquals(before),
            )
        } finally {
            alias.delete()
        }
    }

    @Test
    fun `hardware-backed enrollment preserves device json bak across same-device saves`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = fakeStore(context)
        val backup = File(context.noBackupFilesDir, "device.json.bak")
        val hardwareEnrollment =
            enrollment("device-hardware").copy(
                hardwareKeyAlias = "phone_diary_device_sync_v1",
                wrappedPrivateKey = "",
            )

        store.save(hardwareEnrollment)
        store.save(hardwareEnrollment.copy(lastSyncAtEpochMillis = 42L))

        assertTrue("hardware-backed enrollment must preserve its backup", backup.exists())
    }

    private fun fakeStore(context: Context) =
        DeviceStore(
            context,
            wrapSecret = { bytes, domain -> "wrapped:$domain:${bytes.size}" },
            unwrapSecret = { _, _ -> ByteArray(0) },
            isSealed = { value -> value.startsWith("wrapped:") },
        )

    @Test
    fun `a re-pair erases any backup copy instead of retaining the previous household's file`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = fakeStore(context)
        val backup = File(context.noBackupFilesDir, "device.json.bak")
        store.save(enrollment("device-one", familyId = "family-1"))
        store.save(enrollment("device-one", familyId = "family-1").copy(lastSyncAtEpochMillis = 10))
        assertTrue("an ordinary same-device save may keep a sealed backup", backup.exists())

        store.save(enrollment("device-one", familyId = "family-2"))

        assertFalse("switching households must erase device.json.bak", backup.exists())
    }

    @Test
    fun `migrating a legacy plaintext key never copies the plaintext key into device json bak`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = fakeStore(context)
        val file = File(context.noBackupFilesDir, "device.json")
        val backup = File(context.noBackupFilesDir, "device.json.bak")
        file.parentFile?.mkdirs()
        file.writeText(
            """
            {"deviceId":"device-legacy","familyId":"family-1","keyFingerprint":"fp",
            "publicKeyPem":"pem","privateKeyPkcs8Base64":"AQIDBA==","accessToken":"plain-token"}
            """.trimIndent().replace("\n", ""),
        )

        store.save(enrollment("device-legacy", familyId = "family-1"))

        assertFalse("legacy plaintext enrollment must not be copied into device.json.bak", backup.exists())
    }

    @Test
    fun `updateSession ignores older refresh responses with different tokens`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = fakeStore(context)
        store.save(
            enrollment("device-one").copy(
                accessToken = "newer-access",
                refreshToken = "newer-refresh",
                expiresAtEpochSeconds = 2_000L,
            ),
        )

        store.updateSession(
            accessToken = "stale-access",
            refreshToken = "stale-refresh",
            expiresAt = 1_500L,
        )
        val afterStale = store.load()
        assertEquals(2_000L, afterStale?.expiresAtEpochSeconds)

        store.updateSession(
            accessToken = "rotated-access",
            refreshToken = "rotated-refresh",
            expiresAt = 2_500L,
        )
        val afterFresh = store.load()
        assertEquals(2_500L, afterFresh?.expiresAtEpochSeconds)
    }

    @Test
    fun `bindGraduationAtOnce persists once and refuses subsequent overwrites`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = fakeStore(context)
        store.save(enrollment("device-one"))

        assertTrue(store.bindGraduationAtOnce("2028-06-01"))
        assertFalse(store.bindGraduationAtOnce("2030-01-01"))
        assertEquals("2028-06-01", store.load()?.graduationAt)
    }

    @Test
    fun `cross-family re-enrollment clears family stores even when deviceId is reused`() {
        val prior = enrollment("device-shared", familyId = "family-a")
        val sameFamily = enrollment("device-shared", familyId = "family-a")
        val otherFamily = enrollment("device-shared", familyId = "family-b")

        assertFalse(EnrollmentService.shouldClearFamilyStores(prior, sameFamily))
        assertTrue(EnrollmentService.shouldClearFamilyStores(prior, otherFamily))
        assertTrue(EnrollmentService.shouldClearFamilyStores(null, sameFamily))
    }

    @Test
    fun `the custody meta is cleared inside the same household-change guard`() {
        // The latch and pinned keys live in SQLCipher meta, which the store clears above
        // cannot reach. They must be dropped by the same branch that drops the family stores,
        // and only there: a same-device, same-family re-pair is continuity.
        val source = mainSourceInAnyModule("java/com/jeffers/phonediary/pairing/EnrollmentService.kt")
        val saved = source.indexOf("DeviceStore(context).savePaired(enrollment)")
        val helper = source.indexOf("private fun clearPreviousFamilyStores")
        assertTrue("the wipe helper must exist", helper >= 0)
        assertTrue(
            "the custody clear must run in the wipe helper",
            source.indexOf("SplitCustodyStore(context).clearCustody()", helper) >= 0,
        )
        val guard = source.lastIndexOf("if (previous != null && shouldClearFamilyStores(previous, enrollment))", helper)
        assertTrue(
            "the wipe helper call must be inside the household-change guard",
            guard >= 0 && source.indexOf("clearPreviousFamilyStores(context)", guard) >= 0,
        )
    }

    @Test
    fun `pair-again suppresses enrollment polling while onboarding is intentionally shown`() {
        assertTrue(shouldPollEnrollment(rePairing = false))
        assertFalse(shouldPollEnrollment(rePairing = true))
    }

    /**
     * Recovery is continuity, and it speaks to the server that can say why it refused.
     *
     * The old consume entry point raised for every unusable code, so the phone could only
     * show an HTTP status. v2 answers `{ok:false, code, reason}` and the client turns that
     * into a typed refusal. What must not change: recovery never runs the pairing wipe, so
     * the local policy, diary and acknowledgements survive it.
     */
    @Test
    fun `recovery consumes through v2 and applies in place instead of re-pairing`() {
        val source = mainSourceInAnyModule("java/com/jeffers/phonediary/pairing/EnrollmentService.kt")
        val recover = source.indexOf("fun recover(")
        assertTrue("the recovery entry point must exist", recover >= 0)
        val pair = source.indexOf("fun pair(")
        assertTrue("pair() must still be there to compare against", pair in 0 until recover)

        assertTrue(
            "recovery must go through the shared recovery decision",
            source.indexOf("recoverExistingDevice(", recover) >= 0,
        )

        // The wipe helper is pairing's, and recovery must not reach it inside its own
        // body. The window ends at the next function definition, not at a fixed name:
        // rePair legitimately clears on a family change and must not be read as recovery.
        val recoverEnd = source.indexOf("\n    fun ", recover + 1)
        assertTrue("recovery is followed by the next function", recoverEnd > recover)
        val recoverBody = source.substring(recover, recoverEnd)
        assertTrue(
            "recovery must not run the pairing wipe",
            !recoverBody.contains("clearPreviousFamilyStores(context)"),
        )
        for (wipe in listOf("PolicyStore(context).clear()", "EventStore(context).clear()", "PauseStore(context).clear()")) {
            assertTrue("$wipe must not be reachable from recovery", !recoverBody.contains(wipe))
        }

        // The decision itself: it consumes through the answering entry point, carries a
        // refusal as its typed value, and re-binds through the in-place mutation.
        val attempt = mainSourceInAnyModule("java/com/jeffers/phonediary/data/RecoveryAttempt.kt")
        val decision = attempt.indexOf("fun recoverExistingDevice(")
        assertTrue("the decision must exist", decision >= 0)
        assertTrue(
            "it consumes through the answering entry point",
            attempt.indexOf("api.consumeDeviceRecovery(", decision) >= 0,
        )
        assertTrue(
            "a refusal envelope must be carried as its typed value rather than read as success",
            attempt.indexOf("RecoveryOutcome.Refused", decision) >= 0,
        )
        assertTrue(
            "an existing record is re-bound in place",
            attempt.indexOf("store.applyRecovery(", decision) >= 0,
        )
    }

    /**
     * The hard constraint of the recovery workflow: the agent never holds a privileged
     * session, and a device has no service-role credential to use.
     *
     * Checked over every main source, not only the recovery files: a secret key added
     * anywhere in the app would ship in the APK, and the recovery path is where it would be
     * reached for.
     */
    @Test
    fun `no service-role credential exists anywhere in the app`() {
        val offenders =
            allMainSources().filter { file ->
                val code = codeOnly(file.readText())
                code.contains("SERVICE_ROLE") ||
                    code.contains("service_role") ||
                    code.contains("sb_secret_") ||
                    code.contains("serviceRoleKey")
            }
        assertTrue("no main source may name a service-role credential: $offenders", offenders.isEmpty())
    }

    /**
     * The recovery path uses the device's own session: the stored one when renewable, or a
     * fresh anonymous account. Never a parent sign-in.
     */
    @Test
    fun `the recovery path never signs in as a parent`() {
        val source = mainSourceInAnyModule("java/com/jeffers/phonediary/pairing/EnrollmentService.kt")
        val recover = source.indexOf("fun recover(")
        val recoverEnd = source.indexOf("fun privateKeyOf(", recover)
        val recovery = source.substring(recover, recoverEnd)
        assertTrue(
            "recovery may only use the device session or an anonymous one",
            !recovery.contains("signInWithPassword") &&
                !recovery.contains("magic"),
        )
        assertTrue(
            "and it does reuse this phone's stored session before signing in again",
            recovery.contains("previous") && recovery.contains("signInAnonymously()"),
        )
    }

    private fun enrollment(
        deviceId: String,
        familyId: String = "family-1",
    ) = Enrollment(
        deviceId = deviceId,
        familyId = familyId,
        familyName = "The Jeffers",
        deviceName = "Phone",
        keyFingerprint = "fingerprint",
        publicKeyPem = "pem",
        wrappedPrivateKey = "wrapped:private",
    )
}
