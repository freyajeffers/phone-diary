package com.jeffers.phonediary.apps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * The client half of the signed-inventory wire format.
 *
 * `AppInventory.canonicalBatchSha256` must produce exactly the bytes
 * `public.canonical_device_app_batch_sha256` produces on the server, because the
 * server recomputes the digest from the list it received and refuses a proof that
 * does not cover it. The expected values below were produced by the SQL function
 * itself (in a migrated database), so a change to either side fails here or in
 * `19_app_inventory` rather than silently refusing every real upload.
 */
class AppInventoryDigestTest {
    private val device = "dddddddd-0000-0000-0000-000000000091"

    private fun entry(
        packageName: String,
        label: String,
        versionName: String = "",
        isSystem: Boolean = false,
        quarantined: Boolean = false,
    ) = AppInventory.Entry(packageName, label, versionName, isSystem, quarantined)

    @Test
    fun `the batch digest matches the server's canonical function`() {
        val apps =
            listOf(
                entry("com.example.game", "Game", "3.0"),
                entry("com.example.chat", "Chat", "1.2"),
            )
        assertEquals(
            "83955bff59eb7848416c867f84e3df16fda6bd31194b01d7a757b99e9e9452a7",
            AppInventory.canonicalBatchSha256(device, apps),
        )
        assertEquals(
            "de262e0b4cf2af7d44d09f6ea6145ba3b07bf11ea63c15e011d22b9baac7fa20",
            AppInventory.canonicalBatchSha256(device, listOf(entry("com.example.chat", "Chat", "1.2"))),
        )
    }

    @Test
    fun `the digest does not depend on the order the apps were collected in`() {
        val a = entry("com.example.game", "Game", "3.0")
        val b = entry("com.example.chat", "Chat", "1.2")
        assertEquals(
            AppInventory.canonicalBatchSha256(device, listOf(a, b)),
            AppInventory.canonicalBatchSha256(device, listOf(b, a)),
        )
    }

    @Test
    fun `every field the upload sends is covered`() {
        val base = entry("com.example.chat", "Chat", "1.2")
        val digest = AppInventory.canonicalBatchSha256(device, listOf(base))
        assertNotEquals(digest, AppInventory.canonicalBatchSha256(device, listOf(base.copy(label = "Renamed"))))
        assertNotEquals(digest, AppInventory.canonicalBatchSha256(device, listOf(base.copy(versionName = "1.3"))))
        assertNotEquals(digest, AppInventory.canonicalBatchSha256(device, listOf(base.copy(isSystem = true))))
        assertNotEquals(digest, AppInventory.canonicalBatchSha256(device, listOf(base.copy(quarantined = true))))
        assertNotEquals(digest, AppInventory.canonicalBatchSha256("another-device", listOf(base)))
        // A different app removed or added is a different list.
        assertNotEquals(digest, AppInventory.canonicalBatchSha256(device, emptyList()))
    }

    @Test
    fun `truncation counts Unicode code points like PostgreSQL's left()`() {
        // 119 ASCII characters plus one emoji: 120 code points, 121 UTF-16 code units.
        // `take(120)` would cut the surrogate pair; PostgreSQL keeps the emoji whole.
        val label = "a".repeat(119) + "\uD83D\uDE00"
        assertEquals(
            "2b50c422b217b7059ae7a371ef5c2e3b146b519c0f20f0425bd06c13a222426b",
            AppInventory.canonicalBatchSha256(device, listOf(entry("com.example.chat", label, "1.2"))),
        )
    }

    @Test
    fun `an empty label falls back to the package name, as the server stores it`() {
        assertEquals(
            AppInventory.canonicalBatchSha256(device, listOf(entry("com.example.chat", "", "1.2"))),
            AppInventory.canonicalBatchSha256(device, listOf(entry("com.example.chat", "com.example.chat", "1.2"))),
        )
    }

    @Test
    fun `prefix-sharing package names sort by code point like Postgres C collation`() {
        // Under ICU en-US, '|' sorts before 's', so gm|... precedes gms|...; under C collation
        // and Kotlin's String.sorted(), 's' (0x73) precedes '|' (0x7c), so gms|... comes first.
        val apps =
            listOf(
                entry("com.google.android.gm", "Gmail", "1.0", isSystem = true),
                entry("com.google.android.gms", "Google Play services", "2.0", isSystem = true),
            )
        assertEquals(
            "950a3ffac46adf4562c628a4d18e2f111156d030f48eaa950b7125f50a971a83",
            AppInventory.canonicalBatchSha256(device, apps),
        )
    }
}
