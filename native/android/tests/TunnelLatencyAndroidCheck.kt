package shop.pushok.flow

import android.content.Context
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.os.Build
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory

private fun ip(value: String) = InetAddress.getByName(value)
private fun route(prefix: String, type: Int = RouteInfo.RTN_UNICAST) = prefix.split('/').let {
    RouteInfo(IpPrefix(ip(it[0]), it[1].toInt()), "tun0", type)
}
private class ProbeSockets : SocketFactory() {
    val attempts = Collections.synchronizedList(mutableListOf<InetAddress>())
    override fun createSocket(): Socket = object : Socket() {
        override fun connect(endpoint: SocketAddress, timeout: Int) {
            val address = endpoint as InetSocketAddress
            check(!address.isUnresolved && address.port == 443 && timeout in 1..1500)
            attempts += address.address
        }
    }
    override fun createSocket(host: String, port: Int): Socket = error("Hostname socket")
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = error("DNS socket")
    override fun createSocket(host: InetAddress, port: Int): Socket = error("Unbounded socket")
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = error("Unbounded socket")
}
private fun unavailable(observation: TunnelLatencyObservation) {
    check(observation.currentResult().toPlatform()["status"] == "unavailable")
    check(observation.currentResult().durationMs == null && observation.currentResult().ipFamily == null)
}

fun main() {
    val v4 = ip("192.0.2.10")
    val v6 = ip("2001:db8::10")
    for (sdk in listOf(24, 28, 29, 32, 33, 36)) {
        Build.VERSION.SDK_INT = sdk
        val sockets = ProbeSockets()
        val properties = LinkProperties("tun0", listOf(route("0.0.0.0/0"), route("::/0", RouteInfo.RTN_UNREACHABLE)))
        val network = Network(sockets) { host -> check(host == "pushok.shop"); listOf(v6, v4) }
        val manager = ConnectivityManager(network, properties)
        val context = Context(manager)
        val successful = TunnelLatency.measure(context) { true }
        check(successful.currentResult().ipFamily == "ipv4")
        check(sockets.attempts == listOf(v4))
        sockets.attempts.clear()

        // Delivery has its own network check: a completed sample can wait in the UI queue.
        manager.activeNetwork = Network(sockets) { listOf(v4) }
        unavailable(successful)
        manager.activeNetwork = network
        manager.properties = LinkProperties("tun0", emptyList())
        unavailable(successful)
        manager.properties = properties
        manager.capabilities = NetworkCapabilities(vpn = false)
        unavailable(successful)
        unavailable(TunnelLatency.measure(context) { true })
        if (sdk >= 29) {
            manager.capabilities = NetworkCapabilities(ownerUid = 999)
            unavailable(TunnelLatency.measure(context) { true })
        }
        manager.capabilities = NetworkCapabilities()
        unavailable(TunnelLatency.measure(context) { false })
        check(sockets.attempts.isEmpty())

        manager.activeNetwork = Network(sockets) { listOf(v6) }
        unavailable(TunnelLatency.measure(context) { true })
        check(sockets.attempts.isEmpty())
        manager.properties = LinkProperties("tun0", listOf(route("0.0.0.0/0", RouteInfo.RTN_UNREACHABLE), route("::/0")))
        check(TunnelLatency.measure(context) { true }.currentResult().ipFamily == "ipv6")
        check(sockets.attempts == listOf(v6))
        sockets.attempts.clear()

        manager.properties = properties
        manager.activeNetwork = Network(sockets) {
            manager.properties = LinkProperties("tun0", emptyList())
            listOf(v4)
        }
        unavailable(TunnelLatency.measure(context) { true })
        check(sockets.attempts.isEmpty()) { "Routes changed during DNS, but a connect followed" }
        manager.properties = properties
        manager.activeNetwork = Network(sockets) {
            manager.activeNetwork = Network(sockets) { listOf(v4) }
            listOf(v4)
        }
        unavailable(TunnelLatency.measure(context) { true })
        check(sockets.attempts.isEmpty()) { "A replaced Network was used after DNS" }
        manager.activeNetwork = null
        unavailable(TunnelLatency.measure(context) { true })
        if (sdk >= 33) {
            manager.properties = LinkProperties("tun0", listOf(route("0.0.0.0/0"),
                route("192.0.2.0/24", RouteInfo.RTN_THROW)))
            manager.activeNetwork = network
            unavailable(TunnelLatency.measure(context) { true })
            check(sockets.attempts.isEmpty())
        }
    }
    overlappingRequestChecks(v4)
    println("Android API 24–36 owned VPN latency, route changes, delayed delivery and bounded callers passed")
}

private fun overlappingRequestChecks(address: InetAddress) {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val firstReturned = CountDownLatch(1)
    val first = AtomicReference<TunnelLatencyObservation>()
    val second = AtomicReference<TunnelLatencyObservation>()
    val owned = AtomicBoolean(true)
    val resolutions = AtomicInteger()
    val sockets = ProbeSockets()
    val context = Context(ConnectivityManager(Network(sockets) {
        resolutions.incrementAndGet()
        entered.countDown()
        while (true) try { check(release.await(5, TimeUnit.SECONDS)); break } catch (_: InterruptedException) { }
        listOf(address)
    }, LinkProperties("tun0", listOf(route("0.0.0.0/0")))))
    TunnelLatency.submit(context, owned::get) { first.set(it); firstReturned.countDown() }
    try {
        check(entered.await(2, TimeUnit.SECONDS))
        TunnelLatency.submit(context, { true }) { second.set(it) }
        unavailable(checkNotNull(second.get()))
        check(resolutions.get() == 1)
        owned.set(false)
        check(firstReturned.await(2, TimeUnit.SECONDS))
        unavailable(first.get())
        check(sockets.attempts.isEmpty())
    } finally {
        release.countDown()
    }
}
