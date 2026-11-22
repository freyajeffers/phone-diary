package com.jeffers.phonediary.guard

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import com.jeffers.phonediary.data.PolicyStore

/**
 * Applies the verified policy to what is actually on screen.
 *
 * Privacy posture: this service declares `canRetrieveWindowContent="false"`, so
 * it receives the foreground package name and nothing else. It cannot read
 * messages, text fields, or screen contents — a platform-enforced limit, not a
 * promise in a document.
 *
 * Enforcement is local and immediate because it has to be: a budget must be
 * applied the moment an app opens, and a sync is at best fifteen minutes away.
 * The ledger here is the authority for "used today".
 *
 * Two races are handled explicitly, because both happen in practice:
 *  - an app's own launch sequence can start another activity *after* the block
 *    screen appears, putting the app back on top. So a repeat window change for
 *    a managed package re-checks whether the block screen is still showing.
 *  - time must stop accruing while the block screen is up, or a child who
 *    leaves the screen open keeps "using" the app.
 */
class AppGuardService : AccessibilityService() {

    private lateinit var policy: PolicyStore
    private lateinit var ledger: UsageLedger

    private var currentPackage: String? = null
    private var enteredAtMillis: Long = 0
    private var lastBlockAtMillis: Long = 0

    override fun onServiceConnected() {
        super.onServiceConnected()
        policy = PolicyStore(applicationContext)
        ledger = UsageLedger(applicationContext)
        Log.i(TAG, "guard connected; managed=${policy.rules().keys}")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return

        // Our own screens are not usage; they also end the previous app's turn.
        if (pkg == applicationContext.packageName) {
            flushCurrent()
            currentPackage = null
            return
        }
        if (pkg == SYSTEM_UI) return

        if (pkg == currentPackage) {
            // Same app, new window: it may have raced back on top of the block.
            enforce(pkg, allowWhileShowing = true)
            return
        }

        flushCurrent()
        currentPackage = pkg
        enteredAtMillis = SystemClock.elapsedRealtime()
        enforce(pkg, allowWhileShowing = false)
    }

    private fun flushCurrent() {
        val pkg = currentPackage ?: return
        val elapsed = ((SystemClock.elapsedRealtime() - enteredAtMillis) / 1000).toInt()
        ledger.addSeconds(pkg, elapsed)
        currentPackage = pkg
        enteredAtMillis = SystemClock.elapsedRealtime()
    }

    private fun enforce(pkg: String, allowWhileShowing: Boolean) {
        val budget = policy.rules()[pkg] ?: return
        val used = ledger.secondsToday(pkg)
        if (used < budget) return

        val now = SystemClock.elapsedRealtime()
        if (BlockState.showing && !allowWhileShowing) return
        if (now - lastBlockAtMillis < RELAUNCH_GUARD_MILLIS) return
        if (BlockState.showing) {
            // The app is on top again while our screen is still alive: re-block.
            Log.i(TAG, "re-blocking $pkg after a launch race")
        }

        lastBlockAtMillis = now
        block(pkg, budget, used)
    }

    private fun block(pkg: String, budgetSeconds: Int, usedSeconds: Int) {
        Log.i(TAG, "blocking $pkg (used=${usedSeconds}s budget=${budgetSeconds}s)")
        val intent = Intent(this, BlockActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(BlockActivity.EXTRA_PACKAGE, pkg)
            putExtra(BlockActivity.EXTRA_BUDGET_SECONDS, budgetSeconds)
            putExtra(BlockActivity.EXTRA_USED_SECONDS, usedSeconds)
        }
        startActivity(intent)
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "PD_GUARD"
        private const val SYSTEM_UI = "com.android.systemui"

        /** Brief enough to win a launch race, long enough not to spin. */
        private const val RELAUNCH_GUARD_MILLIS = 1_200L
    }
}

/**
 * Whether the block screen is currently resumed. The service needs this to tell
 * "the app is on top and unbocked" from "our screen is on top, leave it alone".
 */
object BlockState {
    @Volatile
    var showing: Boolean = false
}
