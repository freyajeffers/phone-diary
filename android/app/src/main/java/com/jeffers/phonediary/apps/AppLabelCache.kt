package com.jeffers.phonediary.apps

import android.content.Context

/**
 * The last label seen for each installed package.
 *
 * A removal broadcast carries a package name and nothing else, and by the time it
 * arrives the package manager will no longer answer for it — so an uninstall used to be
 * recorded as `com.example.someapp`, which is the one thing a parent cannot read. The
 * inventory already resolves every installed app's label; keeping those labels makes
 * the removal readable afterwards.
 *
 * The label is remembered rather than the app's details: this is a name, not a record of
 * what the app did.
 */
internal object AppLabels {
    private const val PREFIX = "label:"

    /** Prefixed so a label can never collide with the inventory's own bookkeeping keys. */
    fun key(packageName: String): String = PREFIX + packageName

    /** The labels to store, as one map, so the whole inventory is a single edit. */
    fun remembered(entries: List<AppInventory.Entry>): Map<String, String> =
        entries
            .filter { it.label.isNotBlank() }
            .associate { key(it.packageName) to it.label }

    /**
     * What to put in an event's `label` field.
     *
     * The installed label wins: it is the one the package manager is answering with
     * now. When the package is gone, the remembered label is what it was called. Only a
     * package this phone never inventoried falls back to its name, which is at least
     * true.
     */
    fun resolve(
        packageName: String,
        installed: String?,
        remembered: String?,
    ): String {
        installed?.takeIf { it.isNotBlank() }?.let { return it }
        remembered?.takeIf { it.isNotBlank() }?.let { return it }
        return packageName
    }
}

/**
 * Where [AppLabels] are kept: the same `inventory` preferences `SyncWorker` records the
 * uploaded fingerprint in, so a phone has one place that says what was sent and what it
 * was called.
 */
internal class AppLabelCache(
    context: Context,
) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * @return how many labels were written, so a caller can log a collection that
     *         resolved nothing instead of it looking like a successful pass.
     */
    fun remember(entries: List<AppInventory.Entry>): Int {
        val labels = AppLabels.remembered(entries)
        if (labels.isEmpty()) return 0
        val editor = prefs.edit()
        labels.forEach { (key, label) -> editor.putString(key, label) }
        editor.apply()
        return labels.size
    }

    fun labelFor(packageName: String): String? = prefs.getString(AppLabels.key(packageName), null)

    companion object {
        const val PREFS = "inventory"
    }
}
