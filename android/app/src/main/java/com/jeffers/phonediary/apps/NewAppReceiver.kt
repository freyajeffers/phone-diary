package com.jeffers.phonediary.apps

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * An app arrived. On a managed phone it waits for a parent before it can be opened.
 *
 * `PACKAGE_ADDED` is also sent for an update to an already-installed app; that is an update,
 * not a new arrival, and re-approving every app on every Play update would turn the
 * quarantine into a nuisance a parent clicks past. Only a genuinely new install is caught.
 *
 * The receiver is exported because the broadcast comes from the system process, and the
 * action is protected — no third-party app can send it.
 */
class NewAppReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action != Intent.ACTION_PACKAGE_ADDED) return
        if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
        val packageName = intent.data?.schemeSpecificPart ?: return
        runCatching { QuarantineController.onPackageAdded(context.applicationContext, packageName) }
    }
}
