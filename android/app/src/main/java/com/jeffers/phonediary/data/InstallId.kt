package com.jeffers.phonediary.data

import android.content.Context
import java.util.UUID

/**
 * A stable, opaque identifier for this installation.
 *
 * It exists for one reason: pairing is idempotent per installation. Every tap of "Pair
 * this phone" signs in a *new* anonymous account, so the server's "this account is
 * already bound" guard can never catch an impatient second tap — the result was two
 * device rows for one phone, which a parent reads as the app being broken. With this
 * value the server adopts the existing row instead.
 *
 * Deliberately not a hardware id: it says nothing about the phone, only that this app
 * installation is the same one. Cleared by uninstalling, which is correct — a
 * reinstalled app is a new installation and should get a fresh pairing.
 */
object InstallId {

    private const val PREFS = "install"
    private const val KEY = "install_id"

    fun of(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString(KEY, null)?.takeIf { it.length >= 8 }?.let { return it }
        val id = UUID.randomUUID().toString()
        prefs.edit().putString(KEY, id).apply()
        return id
    }
}
