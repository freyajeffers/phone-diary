package com.jeffers.phonediary.dns

import android.content.Intent
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.DomainAllowanceStore
import com.jeffers.phonediary.data.DomainFilterEngine
import com.jeffers.phonediary.data.EventStore
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.data.WebFilterPolicy
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local-only Android [VpnService] that inspects ONLY DNS queries on-device.
 *
 * Structural privacy guarantee:
 *   - The TUN interface routes ONLY the single virtual DNS address (`10.111.222.1/32`).
 *   - No HTTP/HTTPS, TCP, or application payloads ever enter the VPN tunnel.
 *   - Blocked domains receive an immediate local `NXDOMAIN` response and a visible child
 *     notification with a "Request access" action.
 *   - Allowed queries are forwarded via a protected UDP socket (`protect()`) to the active
 *     network's upstream DNS resolver (never through a third-party proxy).
 */
class LocalDnsVpnService : VpnService() {
    @Volatile
    private var tunInterface: ParcelFileDescriptor? = null

    @Volatile
    private var workerThread: Thread? = null

    @Volatile
    private var activePolicy: WebFilterPolicy = WebFilterPolicy()

    @Volatile
    private var approvedDomains: Set<String> = emptySet()

    private val running = AtomicBoolean(false)
    private val lastBlockedNoticeMs = ConcurrentHashMap<String, Long>()

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        if (intent?.action == ACTION_STOP) {
            stopTunnel()
            stopSelf()
            return START_NOT_STICKY
        }

        reloadRules()
        if (!activePolicy.enabled) {
            stopTunnel()
            stopSelf()
            return START_NOT_STICKY
        }

        if (!running.get()) {
            startTunnel()
        }
        return START_STICKY
    }

    override fun onRevoke() {
        CaptureLog.forContext(this).record(
            "WEB_FILTER_VPN_REVOKED",
            "Local DNS domain filter VPN permission was revoked",
        )
        stopTunnel()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopTunnel()
        super.onDestroy()
    }

    private fun reloadRules() {
        activePolicy = PolicyStore(this).webFilterPolicy()
        approvedDomains = DomainAllowanceStore(this).approvedDomains()
    }

    private fun startTunnel() {
        if (VpnService.prepare(this) != null) {
            Log.w(TAG, "VPN consent not granted; skipping tunnel start")
            return
        }
        val builder =
            Builder()
                .setSession("Phone Diary DNS Filter")
                .setMtu(TUN_MTU)
                .addAddress(VPN_CLIENT_ADDRESS, VPN_PREFIX_LENGTH)
                .addDnsServer(VPN_DNS_ADDRESS)
                // Route ONLY the virtual DNS IP into TUN so non-DNS / HTTPS traffic bypasses VPN.
                .addRoute(VPN_DNS_ADDRESS, SINGLE_HOST_PREFIX)

        runCatching { builder.addDisallowedApplication(packageName) }

        val pfd = runCatching { builder.establish() }.getOrNull()
        if (pfd == null) {
            Log.w(TAG, "VpnService.Builder.establish() returned null")
            return
        }
        tunInterface = pfd
        running.set(true)
        CaptureLog.forContext(this).record(
            "WEB_FILTER_VPN_STARTED",
            "Local DNS domain filter active (${activePolicy.categories.size} categories)",
        )
        val thread = Thread({ runPacketLoop(pfd) }, "pd-local-dns-vpn")
        thread.isDaemon = true
        workerThread = thread
        thread.start()
    }

    private fun stopTunnel() {
        running.set(false)
        workerThread?.interrupt()
        workerThread = null
        runCatching { tunInterface?.close() }
        tunInterface = null
    }

    private fun runPacketLoop(pfd: ParcelFileDescriptor) {
        val input = FileInputStream(pfd.fileDescriptor)
        val output = FileOutputStream(pfd.fileDescriptor)
        val buffer = ByteArray(MAX_PACKET_BYTES)
        while (running.get() && !Thread.currentThread().isInterrupted) {
            val read = runCatching { input.read(buffer) }.getOrDefault(-1)
            if (read <= 0) {
                if (!running.get()) break
                continue
            }
            val query = DnsPacketCodec.parseIpv4UdpDnsQuery(buffer, read) ?: continue
            val responseDns =
                when (val decision = DomainFilterEngine.evaluate(query.domain, activePolicy, approvedDomains)) {
                    is DomainFilterEngine.Decision.Allow -> forwardUpstream(query.dnsPayload)
                    is DomainFilterEngine.Decision.Block -> {
                        recordBlockedEvent(decision)
                        DnsPacketCodec.buildNxdomainDnsPayload(query.dnsPayload)
                    }
                }
            if (responseDns != null && responseDns.isNotEmpty()) {
                val responsePacket = DnsPacketCodec.buildIpv4UdpResponse(query, responseDns)
                runCatching { output.write(responsePacket) }
            }
        }
    }

    private fun forwardUpstream(dnsPayload: ByteArray): ByteArray? {
        val upstream = resolveUpstreamDns()
        return runCatching {
            DatagramSocket().use { socket ->
                if (!protect(socket)) return null
                socket.soTimeout = UPSTREAM_TIMEOUT_MS
                val request = DatagramPacket(dnsPayload, dnsPayload.size, upstream, DNS_PORT)
                socket.send(request)
                val responseBuffer = ByteArray(MAX_DNS_RESPONSE_BYTES)
                val responsePacket = DatagramPacket(responseBuffer, responseBuffer.size)
                socket.receive(responsePacket)
                responseBuffer.copyOf(responsePacket.length)
            }
        }.getOrNull()
    }

    private fun resolveUpstreamDns(): InetAddress {
        val cm = getSystemService(ConnectivityManager::class.java)
        val linkProps = cm?.getLinkProperties(cm.activeNetwork)
        val networkDns =
            linkProps
                ?.dnsServers
                ?.firstOrNull { addr -> addr is Inet4Address && addr.hostAddress != VPN_DNS_ADDRESS }
        return networkDns ?: InetAddress.getByName(FALLBACK_UPSTREAM_DNS)
    }

    private fun recordBlockedEvent(decision: DomainFilterEngine.Decision.Block) {
        val now = System.currentTimeMillis()
        val previous = lastBlockedNoticeMs.put(decision.domain, now)
        if (previous != null && now - previous < BLOCK_DEBOUNCE_MS) return

        runCatching {
            val event =
                DeviceEvent(
                    eventId = UUID.randomUUID().toString(),
                    eventType = EVENT_DOMAIN_BLOCKED,
                    observedAt = Instant.ofEpochMilli(now).toString(),
                    payload =
                        buildJsonObject {
                            put("domain", decision.domain)
                            put("reason", decision.reason)
                            if (decision.category != null) put("category", decision.category)
                        },
                )
            EventStore(this).append(event)
        }
        BlockedDomainNotifier.notifyBlocked(this, decision.domain, decision.reason)
    }

    companion object {
        const val ACTION_START_OR_RELOAD = "com.jeffers.phonediary.dns.ACTION_START_OR_RELOAD"
        const val ACTION_STOP = "com.jeffers.phonediary.dns.ACTION_STOP"
        const val EVENT_DOMAIN_BLOCKED = "DOMAIN_BLOCKED"

        private const val TAG = "LocalDnsVpnService"
        private const val VPN_CLIENT_ADDRESS = "10.111.222.2"
        private const val VPN_DNS_ADDRESS = "10.111.222.1"
        private const val VPN_PREFIX_LENGTH = 30
        private const val SINGLE_HOST_PREFIX = 32
        private const val TUN_MTU = 1500
        private const val MAX_PACKET_BYTES = 4096
        private const val MAX_DNS_RESPONSE_BYTES = 2048
        private const val DNS_PORT = 53
        private const val UPSTREAM_TIMEOUT_MS = 3000
        private const val BLOCK_DEBOUNCE_MS = 30_000L
        private const val FALLBACK_UPSTREAM_DNS = "1.1.1.1"
    }
}
