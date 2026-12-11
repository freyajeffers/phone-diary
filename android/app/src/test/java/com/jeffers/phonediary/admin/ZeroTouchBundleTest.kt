package com.jeffers.phonediary.admin

import com.jeffers.phonediary.data.DiaryEnvironment
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * The QR's five keys, against the vectors the portal composes its payload from.
 *
 * `contracts/zerotouch-bundle.json` is the shared file: the portal test reads it to pin what
 * it writes into a square, and this reads it to pin what a phone accepts. Two hand-written
 * lists would drift the first time someone renamed a key, and the failure would be a
 * leftover QR that scans and does nothing.
 *
 * Since R12-A1-03 the phone also compares the square's two URLs with the ones its own build
 * was *compiled* for, so each case states the environment to install before parsing. The
 * contract's `pinned_rejected` cases are the ones the portal cannot judge — it is the server,
 * so "somebody else's server" is not a thing it can see — and they live beside the shared
 * rejections rather than in this file, because the same file is what the QR generator will be
 * checked against.
 */
class ZeroTouchBundleTest {
    private val vectors =
        Json
            .parseToJsonElement(File("../../contracts/zerotouch-bundle.json").readText())
            .jsonObject

    private val production = vectors.getValue("compiled").jsonObject

    /**
     * Every case is parsed against the build it was composed for. The default is the
     * production build; a bench case carries its own `compiled` block.
     */
    @Before
    fun installTheCompiledBackend() {
        compiled(production)
    }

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
            // A bench square is only valid for a bench build: install the environment the
            // case was composed for before asking the phone what it makes of it.
            compiled(entry["compiled"]?.jsonObject ?: production)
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

    /**
     * The rule the portal cannot apply: a square is only this build's square.
     *
     * Before R12-A1-03 any HTTPS host was acceptable, so a QR photographed off a parent's
     * screen and redrawn by anyone else pointed the enrolment — this app's backend key and
     * the device's identity — at a server of their choosing.
     */
    @Test
    fun `a well-formed square for another server is refused`() {
        val cases = vectors.getValue("pinned_rejected").jsonArray
        assertTrue("the contract carries the pinning cases", cases.isNotEmpty())
        for (case in cases) {
            val entry = case.jsonObject
            val why = entry.getValue("why").jsonPrimitive.content
            compiled(entry.getValue("compiled").jsonObject)
            val parsed = ZeroTouchBundle.parse(fields(entry.getValue("fields").jsonObject))
            val rejected = parsed as? ZeroTouchParse.Rejected
            assertTrue("$why: expected a refusal", rejected != null)
            assertEquals("$why: reason", entry.getValue("reason").jsonPrimitive.content, rejected?.reason?.name)
            assertEquals("$why: field", entry.getValue("field").jsonPrimitive.content, rejected?.field)
        }
    }

    @Test
    fun `a host written with a capital and a trailing slash is the same server`() {
        // Both spellings reach the same host, and a hand-edited generator should not produce
        // a square that a phone refuses for a difference the network does not have.
        compiled(production)
        val fields =
            mapOf(
                ZeroTouchKeys.PORTAL_URL to "HTTPS://Portal.Freyajeffers.Rocks/",
                ZeroTouchKeys.SUPABASE_URL to "https://uwkvafirzncltapkbnjx.supabase.co",
                ZeroTouchKeys.TOKEN to "Gx7vQ2mB9rT4sK1pL8nC3dF6hJ0wY5zA2bE4uM7iP9q",
                ZeroTouchKeys.NICKNAME to "Casey's phone",
            )
        val parsed = ZeroTouchBundle.parse(fields) as ZeroTouchParse.Accepted
        assertEquals("case is folded, not the path", "HTTPS://Portal.Freyajeffers.Rocks/", parsed.bundle.portalUrl)
    }

    @Test
    fun `a build with no compiled portal still pins the backend`() {
        // A developer build that passed -PpdSupabaseUrl but no -PpdPortalUrl. The portal
        // address cannot be compared with a value this build does not have, so it keeps the
        // shape rule — while the backend, which is where the key and the identity go, stays
        // exclusive. Refusing every square here would make the field unusable in development;
        // accepting a foreign backend would be the P0 again.
        DiaryEnvironment.install(
            url = "https://uwkvafirzncltapkbnjx.supabase.co",
            anonKey = "test-anon-key",
            portalUrl = "",
        )
        val fields =
            mapOf(
                ZeroTouchKeys.PORTAL_URL to "https://portal.freyajeffers.rocks",
                ZeroTouchKeys.SUPABASE_URL to "https://uwkvafirzncltapkbnjx.supabase.co",
                ZeroTouchKeys.TOKEN to "Gx7vQ2mB9rT4sK1pL8nC3dF6hJ0wY5zA2bE4uM7iP9q",
                ZeroTouchKeys.NICKNAME to "Casey's phone",
            )
        assertTrue(
            "a well-formed portal is accepted when the build compiled none",
            ZeroTouchBundle.parse(fields) is ZeroTouchParse.Accepted,
        )
        assertTrue(
            "a cleartext portal on a non-loopback host is still refused",
            ZeroTouchBundle.parse(fields + (ZeroTouchKeys.PORTAL_URL to "http://portal.example.test")) is
                ZeroTouchParse.Rejected,
        )
        assertTrue(
            "the backend is still this build's backend",
            ZeroTouchBundle.parse(fields + (ZeroTouchKeys.SUPABASE_URL to "https://other.supabase.co")) is
                ZeroTouchParse.Rejected,
        )
    }

    @Test
    fun `a staged bundle knows whether its backend is still this build's`() {
        compiled(production)
        val bundle = accepted(firstAcceptedFields())
        assertTrue(bundle.namesCompiledBackend())

        // The build changed under the staged token (a debug build over a release, or the
        // reverse): the address it would send the identity to is no longer one this APK
        // trusts, and the worker refuses before spending it.
        compiled(production.withUrl("supabaseUrl", "https://other.supabase.co"))
        assertEquals(false, bundle.namesCompiledBackend())
    }

    @Test
    fun `a refusal never carries the token`() {
        val token = "Gx7vQ2mB9rT4sK1pL8nC3dF6hJ0wY5zA2bE4uM7iP9q"
        // A token with an extra character is the near-miss a copy-paste produces; the
        // refusal names the key, and the credential stays out of the message and the log.
        val parsed =
            ZeroTouchBundle.parse(
                mapOf(
                    ZeroTouchKeys.PORTAL_URL to "https://portal.freyajeffers.rocks",
                    ZeroTouchKeys.SUPABASE_URL to "https://uwkvafirzncltapkbnjx.supabase.co",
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

    /** What this "build" was compiled for: the pin the parser compares a square against. */
    private fun compiled(environment: JsonObject) {
        DiaryEnvironment.install(
            url = environment.getValue("supabaseUrl").jsonPrimitive.content,
            anonKey = "test-anon-key",
            portalUrl = environment.getValue("portalUrl").jsonPrimitive.content,
        )
    }

    private fun JsonObject.withUrl(
        name: String,
        value: String,
    ): JsonObject =
        JsonObject(
            toMutableMap().apply {
                put(name, kotlinx.serialization.json.JsonPrimitive(value))
            },
        )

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
