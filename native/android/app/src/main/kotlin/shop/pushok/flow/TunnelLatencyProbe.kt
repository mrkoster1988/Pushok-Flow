package shop.pushok.flow

import java.net.InetAddress
import java.net.InetSocketAddress
import javax.net.SocketFactory

/** Only fixed public metadata crosses the bridge; failed observations contain no measurements. */
internal class TunnelLatencyResult private constructor(val durationMs: Long?, val ipFamily: String?) {
    companion object {
        val unavailable = TunnelLatencyResult(null, null)

        fun success(durationMs: Long, ipFamily: String): TunnelLatencyResult =
            if (durationMs in 0..3_000L && ipFamily in setOf("ipv4", "ipv6"))
                TunnelLatencyResult(durationMs, ipFamily) else unavailable
    }

    fun toPlatform(): Map<String, Any?> = mapOf(
        "schemaVersion" to 1,
        "status" to if (durationMs == null) "unavailable" else "ok",
        "kind" to "tcp_connect",
        "target" to "pushok_shop",
        "durationMs" to durationMs,
        "ipFamily" to ipFamily,
    )
}

/** A short TCP connect observation; DNS time, failed candidates and cleanup are not TCP latency. */
internal class TunnelLatencyProbe(
    private val pool: BoundedNetworkPool = sharedPool,
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    companion object {
        private const val HOST = "pushok.shop"
        private const val PORT = 443
        private const val MAX_ADDRESSES = 4
        private const val CONNECT_MS = 1_500
        private val sharedPool = BoundedNetworkPool("flow-tcp-latency", workers = 1)
    }

    private class ObsoleteProbe : Exception()

    fun measure(
        current: () -> Boolean,
        routes: TunnelInternetPolicy.Routes,
        resolve: (String) -> List<InetAddress>,
        sockets: SocketFactory,
        timeoutMs: Long = 3_000L,
    ): TunnelLatencyResult {
        require(timeoutMs in 1..3_000L)
        val call = pool.newCall<TunnelLatencyResult>(elapsedMs() + timeoutMs, elapsedMs)
        fun ensureCurrent() { if (!current()) throw ObsoleteProbe() }
        return try {
            val result = call.run(::ensureCurrent) { active ->
                ensureCurrent()
                active.check()
                val resolved = resolve(HOST)
                active.check()
                ensureCurrent()
                val candidates = TunnelInternetPolicy.candidates(resolved, routes).take(MAX_ADDRESSES)
                for (address in candidates) {
                    active.check()
                    ensureCurrent()
                    try {
                        // The supplied no-argument factory is bound to the captured VPN.
                        // Connecting to InetAddress cannot trigger another DNS lookup.
                        val socket = sockets.createSocket()
                        active.setAbort { socket.close() }
                        try {
                            ensureCurrent()
                            val timeout = active.timeout(CONNECT_MS)
                            val started = elapsedMs()
                            socket.connect(InetSocketAddress(address, PORT), timeout)
                            val finished = elapsedMs()
                            active.check()
                            ensureCurrent()
                            return@run TunnelLatencyResult.success(finished - started,
                                if (address.address.size == 16) "ipv6" else "ipv4")
                        } finally {
                            // A socket created after cancellation is also closed; its worker
                            // retains its admission permit until this cleanup completes.
                            try { socket.close() } finally { active.setAbort(null) }
                        }
                    } catch (obsolete: ObsoleteProbe) {
                        throw obsolete
                    } catch (bounded: BoundedNetworkFailure) {
                        throw bounded
                    } catch (_: Exception) {
                        // Only another address approved by these same VPN routes may follow.
                    }
                }
                TunnelLatencyResult.unavailable
            }
            if (current()) result else TunnelLatencyResult.unavailable
        } catch (_: Exception) {
            TunnelLatencyResult.unavailable
        } finally {
            call.cancel()
        }
    }
}
