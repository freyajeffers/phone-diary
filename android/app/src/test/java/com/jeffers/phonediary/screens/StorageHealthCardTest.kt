package com.jeffers.phonediary.screens

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.db.StorageState
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.pairedHomeSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Contract for the child-facing explanation when encrypted local storage is unavailable. */
class StorageHealthCardTest {
    private val pairedSource = codeOnly(pairedHomeSource())
    private val cardSource = codeOnly(mainSource("java/com/jeffers/phonediary/screens/StorageHealthCard.kt"))
    private val mainScreenSource = codeOnly(mainSource("java/com/jeffers/phonediary/screens/MainScreen.kt"))

    @Test
    fun `paired home reads storage state and shows the corrupted store card`() {
        assertTrue(pairedSource.contains("DiaryDatabase.state()"))
        assertTrue(pairedSource.contains("StorageState.CORRUPTED_OR_WIPED"))
        assertTrue(pairedSource.contains("StorageHealthCard("))
        assertTrue(functionBody(cardSource, "fun StorageHealthCard(").contains("StorageHealthCopy.forState"))
    }

    @Test
    fun `only the corrupted state has child-facing recovery copy`() {
        val copy = StorageHealthCopy.forState(StorageState.CORRUPTED_OR_WIPED)
        assertEquals("Your diary needs attention", copy?.title)
        assertEquals(
            "This phone's encrypted diary stays locked because its hardware Keystore key is missing or unreadable.",
            copy?.sentence,
        )
        assertEquals(
            "The app will not overwrite a locked diary. Sync still works, your family can still see " +
                "the copy already on the server, and pairing this phone again will restore local storage.",
            copy?.detail,
        )
        assertEquals("Pair this phone again", copy?.actionLabel)
        assertEquals(null, StorageHealthCopy.forState(StorageState.READY))
    }

    @Test
    fun `recovery action has the shared touch target and preserves managed-phone re-pair safety`() {
        assertTrue(cardSource.contains("minimumTouchTarget()"))
        assertTrue(cardSource.contains("repair()"))
        assertTrue(mainScreenSource.contains("DeviceOwnerPairing.rePairAllowed"))
        assertTrue(mainScreenSource.contains("PushEndpointCleanup.prepareForIdentityClear"))
    }
}
