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
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory

private fun numeric(address: String) = InetAddress.getByName(address)
private fun fixtureRoute(prefix: String, type: Int = RouteInfo.RTN_UNICAST): RouteInfo {
    val pieces = prefix.split('/')
    return RouteInfo(IpPrefix(numeric(pieces[0]), pieces[1].toInt()), "tun0", type)
}
private class ProbeSockets : SocketFactory() {
    val attempts = Collections.synchronizedList(mutableListOf<InetAddress>())
    override fun createSocket(): Socket = object : Socket() {
        override fun connect(endpoint: SocketAddress, timeout: Int) {
            attempts += (endpoint as InetSocketAddress).address
            throw SocketTimeoutException()
        }
    }
    override fun createSocket(host: String, port: Int): Socket = error("Hostname socket is forbidden")
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = error("DNS socket")
    override fun createSocket(host: InetAddress, port: Int): Socket = error("Unbounded socket")
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = error("Unbounded socket")
}

fun main() {
    val ipv4 = numeric("192.0.2.10")
    val ipv6 = numeric("2001:db8::10")
    for (sdk in listOf(24, 28, 29, 32, 33, 36)) {
        Build.VERSION.SDK_INT = sdk
        val sockets = ProbeSockets()
        val properties = LinkProperties("tun0", listOf(fixtureRoute("0.0.0.0/0"),
            fixtureRoute("::/0", RouteInfo.RTN_UNREACHABLE)))
        val ipv6Only = Network(sockets) { listOf(ipv6) }
        val manager = ConnectivityManager(ipv6Only, properties)
        val context = Context(manager)
        // Android itself adds this unreachable IPv6 default with the VPN interface.
        // It must be rejected before connect, even where getType is unavailable.
        check(TunnelInternet.check(context) { true } == "unknown")
        check(sockets.attempts.isEmpty())
        manager.activeNetwork = Network(sockets) { listOf(ipv6, ipv4) }
        check(TunnelInternet.check(context) { true } == "https")
        check(sockets.attempts == listOf(ipv4)) { "API $sdk tried an unreachable address family" }
        sockets.attempts.clear()
        manager.properties = LinkProperties("tun0", listOf(fixtureRoute("0.0.0.0/0", RouteInfo.RTN_UNREACHABLE),
            fixtureRoute("::/0")))
        check(TunnelInternet.check(context) { true } == "https")
        check(sockets.attempts == listOf(ipv6))
        sockets.attempts.clear()

        manager.capabilities = NetworkCapabilities(vpn = false)
        check(TunnelInternet.check(context) { true } == "unknown")
        check(sockets.attempts.isEmpty())
        if (sdk >= 29) {
            manager.capabilities = NetworkCapabilities(ownerUid = 999)
            check(TunnelInternet.check(context) { true } == "unknown")
            check(sockets.attempts.isEmpty())
        }
        manager.capabilities = NetworkCapabilities()
        manager.properties = properties
        manager.activeNetwork = Network(sockets) {
            manager.properties = LinkProperties("tun0", emptyList())
            listOf(ipv4)
        }
        check(TunnelInternet.check(context) { true } == "unknown")
        check(sockets.attempts.isEmpty()) { "LinkProperties changed during DNS but connect still ran" }

        if (sdk >= 33) {
            manager.properties = LinkProperties("tun0", listOf(fixtureRoute("0.0.0.0/0"),
                fixtureRoute("192.0.2.0/24", RouteInfo.RTN_THROW)))
            manager.activeNetwork = Network(sockets) { listOf(ipv4) }
            check(TunnelInternet.check(context) { true } == "unknown")
            check(sockets.attempts.isEmpty())
        }
    }
    deliveryChecks(ipv4)
    overlappingRequestChecks(ipv4)
    println("Android API 24–36 VPN ownership, route guards, delayed Internet delivery and bounded callers passed")
}

private fun deliveryChecks(address: InetAddress) {
    for (sdk in listOf(24, 28, 29, 32, 33, 36)) {
        Build.VERSION.SDK_INT = sdk
        for (change in listOf("network", "routes", "transport", "owner", "lost", "guard", "guard-error")) {
            if (change == "owner" && sdk < 29) continue
            val sockets = ProbeSockets()
            val owned = AtomicBoolean(true)
            val throws = AtomicBoolean(false)
            val network = Network(sockets) { host -> check(host == "example.com"); listOf(address) }
            val manager = ConnectivityManager(network,
                LinkProperties("tun0", listOf(fixtureRoute("0.0.0.0/0"))))
            val observation = TunnelInternet.observe(Context(manager)) {
                check(!throws.get())
                owned.get()
            }
            check(observation.currentResult() == "https")
            check(sockets.attempts == listOf(address))
            when (change) {
                "network" -> manager.activeNetwork = Network(sockets) { listOf(address) }
                "routes" -> manager.properties = LinkProperties("tun0", emptyList())
                "transport" -> manager.capabilities = NetworkCapabilities(vpn = false)
                "owner" -> manager.capabilities = NetworkCapabilities(ownerUid = 999)
                "lost" -> manager.activeNetwork = null
                "guard" -> owned.set(false)
                "guard-error" -> throws.set(true)
            }
            check(observation.currentResult() == "unknown") { "API $sdk delivered a stale $change result" }
            check(sockets.attempts == listOf(address)) { "Delivery unexpectedly started another probe" }
        }
    }
}

private fun overlappingRequestChecks(address: InetAddress) {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val resolverExited = CountDownLatch(1)
    val firstReturned = CountDownLatch(1)
    val first = AtomicReference<TunnelInternetObservation>()
    val owned = AtomicBoolean(true)
    val resolutions = AtomicInteger()
    val replies = AtomicInteger()
    val sockets = ProbeSockets()
    val context = Context(ConnectivityManager(Network(sockets) {
        resolutions.incrementAndGet()
        entered.countDown()
        try {
            while (true) try {
                check(release.await(5, TimeUnit.SECONDS))
                break
            } catch (_: InterruptedException) { }
            listOf(address)
        } finally { resolverExited.countDown() }
    }, LinkProperties("tun0", listOf(fixtureRoute("0.0.0.0/0")))))
    TunnelInternet.submit(context, owned::get) { first.set(it); firstReturned.countDown() }
    try {
        check(entered.await(2, TimeUnit.SECONDS))
        // Every overlapping caller returns immediately, without queueing DNS or
        // spawning a waiting thread. Even another Activity uses the same admission.
        repeat(100) {
            val response = AtomicReference<TunnelInternetObservation>()
            TunnelInternet.submit(context, { error("Rejected work must not run") }) {
                replies.incrementAndGet()
                response.set(it)
            }
            check(checkNotNull(response.get()).currentResult() == "unknown")
        }
        check(resolutions.get() == 1 && replies.get() == 100)
        owned.set(false)
        check(firstReturned.await(2, TimeUnit.SECONDS)) { "A stale caller waited for uninterruptible DNS" }
        check(first.get().currentResult() == "unknown")
        check(sockets.attempts.isEmpty())
    } finally {
        release.countDown()
        check(resolverExited.await(2, TimeUnit.SECONDS))
    }
}
