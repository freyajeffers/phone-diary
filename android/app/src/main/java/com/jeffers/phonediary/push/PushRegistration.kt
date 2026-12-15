package com.jeffers.phonediary.push

import kotlinx.serialization.Serializable
import java.net.URI
import java.util.UUID

/**
 * The only push registration data that may cross the device RPC boundary.
 *
 * The connector does not expose a distributor bearer secret, so the default
 * callback path leaves [authSecret] null. A distributor-specific adapter may
 * supply one only when it obtains it through a documented, authenticated API.
 */
@Serializable
data class PushRegistration(
    val distributor: String,
    val endpoint: String,
    val authSecret: String?,
    val p256dh: String?,
    val auth: String?,
    /** Connector registration instance associated with this endpoint generation. */
    val connectorInstance: String = "",
    /** Changes on every endpoint callback so stale unregistration events cannot win a race. */
    val registrationId: String = "",
    /** Set only while the current generation is awaiting server cleanup. */
    val pendingUnregistrationId: String? = null,
) {
    val hasPendingUnregistration: Boolean
        get() = pendingUnregistrationId == registrationId
}

/** Validates and maps a connector endpoint without repairing caller-provided values. */
object PushRegistrationMapper {
    fun map(
        distributor: String,
        endpoint: String,
        authSecret: String?,
        p256dh: String?,
        auth: String?,
        instance: String,
    ): PushRegistration {
        require(distributor.isNotBlank() && distributor == distributor.trim()) {
            "push distributor is invalid"
        }
        require(instance.isNotBlank() && instance == instance.trim()) {
            "push connector instance is invalid"
        }
        require(endpoint.isNotBlank() && endpoint == endpoint.trim()) {
            "push endpoint is invalid"
        }
        require(endpoint.length in 12..2048) { "push endpoint length is invalid" }

        val uri = runCatching { URI(endpoint) }.getOrNull()
        require(
            uri != null &&
                uri.scheme.equals("https", ignoreCase = true) &&
                !uri.host.isNullOrBlank() &&
                uri.userInfo == null,
        ) {
            "push endpoint must be an HTTPS URL without embedded credentials"
        }

        // R12-AN-08: an endpoint is an address a server has to fetch, not a way into the
        // phone's own network. A local distributor could otherwise register a literal
        // loopback, RFC1918 or link-local address, and the push relay would be asked to
        // call into a private network on the family's behalf. Only a DNS name on the
        // default HTTPS port is an endpoint.
        require(!isLocalLiteral(uri.host) && !isLocalhost(uri.host)) {
            "push endpoint must name a public host, not a literal IP address"
        }
        require(uri.port == -1 || uri.port == 443) {
            "push endpoint must use the standard HTTPS port"
        }

        require((p256dh == null) == (auth == null)) {
            "WebPush keys must be supplied together"
        }
        if (p256dh != null) {
            require(p256dh.length in 40..200) { "p256dh is invalid" }
            require(auth!!.length in 8..100) { "WebPush auth is invalid" }
        }
        if (authSecret != null) {
            require(authSecret.length in 8..512) { "push auth secret is invalid" }
        }

        return PushRegistration(
            distributor = distributor,
            endpoint = endpoint,
            authSecret = authSecret,
            p256dh = p256dh,
            auth = auth,
            connectorInstance = instance,
            registrationId = UUID.randomUUID().toString(),
        )
    }

    /** A host that is a literal IP address (IPv4 dotted-quad or bracketed IPv6). */
    private fun isLocalLiteral(host: String): Boolean {
        val bracketedOrIpv6 = host.startsWith("[") || host.contains(":")
        return bracketedOrIpv6 || IPV4_LITERAL.matches(host)
    }

    /** Loopback by name, which is the one hostname that is always the phone itself. */
    private fun isLocalhost(host: String): Boolean = host.equals("localhost", ignoreCase = true)

    private val IPV4_LITERAL =
        Regex(
            "^(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])" +
                "(\\.(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])){3}$",
        )
}
