package com.jeffers.phonediary.admin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The QR's five keys, against the vectors the portal composes its payload from.
 *
 * `contracts/zerotouch-bundle.json` is the shared file: the portal test reads it to pin what
 * it writes into a square, and this reads it to pin what a phone accepts. Two hand-written
 * lists would drift the first time someone renamed a key, and the failure would be a
 * leftover QR that scans and does nothing.
 */
class ZeroTouchBundleTest {
    private val vectors =
        Json
            .parseToJsonElement(File("../../contracts/zerotouch-bundle.json").readText())
            .jsonObject

    @Test
    fun `the extras key is the one the platform sends`() {
        // Spelled out rather than referencing DevicePolicyManager: the constant is what the
        // portal and the QR generator write, and a unit test cannot ask the framework.
        assertEquals(
            "android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE",
            ZeroTouchKeys.EXTRAS,
        )
    }

    @Test
    fun `accepted vectors parse to the bundle the QR described`() {
        val cases = vectors.getValue("accepted").jsonArray
        assertTrue("the vector file carries accepted cases", cases.isNotEmpty())
        for (case in cases) {
            val entry = case.jsonObject
            val why = entry.getValue("why").jsonPrimitive.content
            val bundle = accepted(entry.getValue("fields").jsonObject)
            val expect = entry.getValue("expect").jsonObject
            assertEquals(why, expect.getValue("portalUrl").jsonPrimitive.content, bundle.portalUrl)
            assertEquals(why, expect.getValue("supabaseUrl").jsonPrimitive.content, bundle.supabaseUrl)
            assertEquals(why, expect.getValue("token").jsonPrimitive.content, bundle.token)
            assertEquals(why, expect.getValue("nickname").jsonPrimitive.content, bundle.nickname)
            assertEquals(why, expect.getValue("profile").jsonPrimitive.content, bundle.profile)
        }
    }

    @Test
    fun `rejected vectors name the refusal and the field that is wrong`() {
        val cases = vectors.getValue("rejected").jsonArray
        assertTrue("the vector file carries rejected cases", cases.isNotEmpty())
        for (case in cases) {
            val entry = case.jsonObject
            val why = entry.getValue("why").jsonPrimitive.content
            val parsed = ZeroTouchBundle.parse(fields(entry.getValue("fields").jsonObject))
            val rejected = parsed as? ZeroTouchParse.Rejected
            // A case that stops parsing at all is a worse bug than a case that refuses the
            // wrong field: both are failures, and the message says which.
            assertTrue("$why: expected a refusal", rejected != null)
            assertEquals(
                "$why: reason",
                entry.getValue("reason").jsonPrimitive.content,
                rejected?.reason?.name,
            )
            assertEquals(
                "$why: field",
                entry.getValue("field").jsonPrimitive.content,
                rejected?.field,
            )
        }
    }

    @Test
    fun `a refusal never carries the token`() {
        val token = "Gx7vQ2mB9rT4sK1pL8nC3dF6hJ0wY5zA2bE4uM7iP9q"
        // A token with an extra character is the near-miss a copy-paste produces; the
        // refusal names the key, and the credential stays out of the message and the log.
        val parsed =
            ZeroTouchBundle.parse(
                mapOf(
                    ZeroTouchKeys.PORTAL_URL to "https://portal.example.test",
                    ZeroTouchKeys.SUPABASE_URL to "https://backend.example.test",
                    ZeroTouchKeys.TOKEN to "$token!",
                    ZeroTouchKeys.NICKNAME to "Casey",
                ),
            )
        val rejected = parsed as ZeroTouchParse.Rejected
        assertEquals(ZeroTouchRefusal.BAD_TOKEN, rejected.reason)
        assertEquals(ZeroTouchKeys.TOKEN, rejected.field)
        assertTrue("the message says the field, not the value", !rejected.toString().contains(token))
    }

    @Test
    fun `a staged bundle round-trips through its own codec`() {
        val bundle = accepted(firstAcceptedFields())
        val restored = ZeroTouchBundle.fromJson(bundle.toJson())
        assertEquals(bundle, restored)
    }

    @Test
    fun `a payload that is not a bundle parses to null rather than a half-default`() {
        assertNull(ZeroTouchBundle.fromJson("{\"token\":\"short\"}"))
        assertNull(ZeroTouchBundle.fromJson("not json at all"))
        assertNull(ZeroTouchBundle.fromJson("{}"))
    }

    @Test
    fun `a bundle older than the token life is stale`() {
        val bundle = accepted(firstAcceptedFields())
        val staged = 1_000_000L
        assertEquals(false, bundle.isStale(staged + 14 * 60_000L, staged))
        assertEquals(true, bundle.isStale(staged + 16 * 60_000L, staged))
    }

    private fun firstAcceptedFields(): JsonObject =
        vectors
            .getValue("accepted")
            .jsonArray
            .first()
            .jsonObject
            .getValue("fields")
            .jsonObject

    private fun accepted(case: JsonObject): ZeroTouchBundle {
        val parsed = ZeroTouchBundle.parse(fields(case))
        return (parsed as ZeroTouchParse.Accepted).bundle
    }

    /** A JSON `null` means "the key was there and was not text", which is not an absence. */
    private fun fields(case: JsonObject): Map<String, String?> =
        case.entries.associate { (name, value) ->
            name to (if (value is JsonNull) null else runCatching { value.jsonPrimitive.content }.getOrNull())
        }
}
