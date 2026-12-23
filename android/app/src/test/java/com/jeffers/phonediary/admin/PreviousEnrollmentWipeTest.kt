package com.jeffers.phonediary.admin

import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.pairedHomeSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R9-AN-01: a managed phone cannot re-pair itself.
 *
 * The audit's point was not that the action was easy to press; it was that pressing it left
 * the handset in a state nobody could fix from the phone. Device Owner survives the wipe, so
 * the phone would keep a policy it could no longer fetch, a suspended app list it could no
 * longer change, and a family it could no longer reach — and the child could trigger it
 * during a pause. Re-pairing a managed phone is a parent action (`unenroll_device_owner`,
 * signed and verified), so the screen must not offer it at all.
 */
class PreviousEnrollmentWipeTest {
    @Test
    fun `an unmanaged phone may still pair again`() {
        assertTrue(DeviceOwnerPairing.rePairAllowed(isDeviceOwner = false))
    }

    @Test
    fun `a managed phone may not pair again`() {
        assertFalse(DeviceOwnerPairing.rePairAllowed(isDeviceOwner = true))
    }

    @Test
    fun `the sentence names where the action does live`() {
        assertTrue(DeviceOwnerPairing.MANAGED_SENTENCE.contains("portal"))
    }

    /**
     * The gate has to be at the wipe, not only at the drawing.
     *
     * A screen that hides the button is a courtesy; the composition root is the only place
     * that clears `DeviceStore`, `PolicyStore`, `BonusStore` and `UsageLedger`, so a stale
     * screen, a deep link or a later refactor that draws the action again must still find
     * the decision made for it.
     */
    @Test
    fun `the wipe is gated on the same decision`() {
        val root = mainSource("java/com/jeffers/phonediary/screens/MainScreen.kt")

        assertTrue(
            "MainScreen must ask DeviceOwnerPairing before offering the re-pair callback",
            root.contains("DeviceOwnerPairing.rePairAllowed(DeviceOwnerGuard.isOwner(appContext))"),
        )
        assertTrue(
            "a managed phone gets no callback, so no wipe can run from the screen",
            root.contains("} else {\n                        null\n                    },"),
        )
    }

    /** The screen draws the action from the callback, so a null callback is the absence itself. */
    @Test
    fun `the screen only draws the action the caller offered`() {
        // The action moved to the Settings page in the tab split; the rule is about the
        // screen, so the whole home is read rather than the file it used to be in.
        val screen = pairedHomeSource()

        assertTrue(screen.contains("onPairAgain: (() -> Unit)? = null"))
        assertTrue(screen.contains("if (blocking && rePair != null)"))
        assertTrue(screen.contains("if (confirming && rePair != null)"))
    }
}
