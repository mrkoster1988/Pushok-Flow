package shop.pushok.flow

import com.wireguard.config.Config
import com.wireguard.config.InetAddresses
import java.io.ByteArrayInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

private val v4 = ManagedEndpointCandidate("primary", 10, 4, "8.8.8.8", 51820)
private val v6 = ManagedEndpointCandidate("alternate", 2, 6, "2606:4700:4700::1111", 51820)
private fun fixtureConfig() = Config.parse(ByteArrayInputStream(("[Interface]\n" +
    "PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=\n" +
    "Address = 10.77.0.2/32, fd77::2/128\nDNS = 1.1.1.1, 2606:4700:4700::1111\n" +
    "MTU = 1420\nListenPort = 51822\nExcludedApplications = org.example.direct\n" +
    "[Peer]\nPublicKey = AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI=\n" +
    "PresharedKey = AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM=\n" +
    "Endpoint = vpn.example.invalid:51820\nAllowedIPs = 0.0.0.0/0, ::/0\nPersistentKeepalive = 25\n").toByteArray()))

private class RouteSocket(private val onConnect: (InetSocketAddress) -> Unit = {}) : DatagramSocket(null as SocketAddress?) {
    var boundToNetwork = false
    var target: InetSocketAddress? = null
    val closed = CountDownLatch(1)
    override fun connect(address: SocketAddress) {
        check(boundToNetwork) { "Endpoint socket was not network-bound before connect" }
        target = address as InetSocketAddress
        check(!target!!.isUnresolved)
        onConnect(target!!)
    }
    override fun getLocalAddress(): InetAddress = target?.address?.let {
        if (it.address.size == 4) InetAddress.getByAddress(byteArrayOf(10, 0, 0, 2))
        else ManagedWireGuardEndpoints.address("2a01:4f8::2", 6)
    } ?: InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0))
    override fun send(packet: DatagramPacket) { error("Route selection must never send a payload") }
    override fun close() { super.close(); closed.countDown() }
}

private fun onlyEndpointChanges() {
    val original = fixtureConfig()
    for (candidate in listOf(v4, v6)) {
        val selected = ManagedWireGuardEndpoints.apply(original, candidate)
        check(selected.`interface` === original.`interface`)
        val previous = original.peers.single()
        val actual = selected.peers.single()
        check(actual.publicKey == previous.publicKey && actual.preSharedKey == previous.preSharedKey)
        check(actual.allowedIps == previous.allowedIps && actual.persistentKeepalive == previous.persistentKeepalive)
        check(actual.endpoint.get().port == candidate.port)
        check(actual.endpoint.get().host.removePrefix("[").removeSuffix("]") == candidate.address)
        val resolved = actual.endpoint.get().resolved.get().host.removePrefix("[").removeSuffix("]")
        check(InetAddresses.parse(resolved) == ManagedWireGuardEndpoints.address(candidate.address, candidate.family))
        check(original.peers.single().endpoint.get().host == "vpn.example.invalid")
    }
}

private fun familySelectionAndNoUnsafeRetry() {
    for (available in listOf(setOf(4, 6), setOf(4), setOf(6), emptySet())) {
        val opened = mutableListOf<RouteSocket>()
        val attempted = mutableListOf<Int>()
        val selector = ManagedEndpointSelection(createSocket = {
            RouteSocket { target ->
                val family = if (target.address.address.size == 4) 4 else 6
                attempted.add(family)
                if (family !in available) throw SocketException("Synthetic missing route")
            }.also(opened::add)
        })
        val selected = selector.select(listOf(v6, v4), {}, { true }) { (it as RouteSocket).boundToNetwork = true }
        check(selected?.family == when { 4 in available -> 4; 6 in available -> 6; else -> null })
        check(attempted == if (4 in available) listOf(4) else listOf(4, 6))
        check(opened.all { it.closed.count == 0L })
    }
    val selector = ManagedEndpointSelection(createSocket = { error("Empty metadata must preserve the config") })
    check(selector.select(emptyList(), {}, { true }) {} == null)
    // An already-UP session does not execute selection or call the backend again.
    val session = TunnelConnectionSession({ 0L })
    check(session.connect({ true }) { error("Existing tunnel must not be reconfigured") })
    session.io.shutdownNow()
}

private fun stopAndNetworkChangeInvalidateSelection() {
    for (change in listOf("stop", "network")) {
        val current = AtomicBoolean(true)
        val active = AtomicBoolean(true)
        val opened = mutableListOf<RouteSocket>()
        val selector = ManagedEndpointSelection(createSocket = {
            RouteSocket { if (change == "stop") active.set(false) else current.set(false) }.also(opened::add)
        })
        val failure = runCatching {
            selector.select(listOf(v4, v6), {
                if (!active.get()) throw SubscriptionFailure("SUBSCRIPTION_INTERRUPTED")
            }, current::get) { (it as RouteSocket).boundToNetwork = true }
        }.exceptionOrNull()
        check(if (change == "stop") failure is SubscriptionFailure && failure.code == "SUBSCRIPTION_INTERRUPTED"
            else failure is TunnelConnectionFailure && failure.code == "WG_CONNECT_FAILED")
        check(opened.size == 1 && opened.single().closed.count == 0L)
    }
}

private fun stuckSocketCannotHoldCallerOrSurviveDeadline() {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val finished = CountDownLatch(1)
    val completed = CountDownLatch(1)
    val ticks = AtomicLong()
    val socket = RouteSocket {
        entered.countDown()
        while (release.count != 0L) try { release.await(50, TimeUnit.MILLISECONDS) }
            catch (_: InterruptedException) { }
    }
    val pool = BoundedNetworkPool("endpoint-deadline", afterCompletion = { finished.countDown() })
    val selector = ManagedEndpointSelection(pool, ticks::get) { socket }
    val result = AtomicReference<Result<ManagedEndpointCandidate?>>()
    Thread {
        result.set(runCatching { selector.select(listOf(v4), {}, { true }) { (it as RouteSocket).boundToNetwork = true } })
        completed.countDown()
    }.apply { isDaemon = true; start() }
    try {
        check(entered.await(2, TimeUnit.SECONDS))
        ticks.set(1_001)
        check(completed.await(2, TimeUnit.SECONDS)) { "Local route call exceeded its total deadline" }
        check(result.get().getOrThrow() == null)
        check(socket.closed.await(2, TimeUnit.SECONDS)) { "Expired route socket was not closed" }
        check(finished.count == 1L) // No late socket completion can activate or select a tunnel.
    } finally { release.countDown() }
    check(finished.await(2, TimeUnit.SECONDS))
}

fun main() {
    onlyEndpointChanges()
    familySelectionAndNoUnsafeRetry()
    stopAndNetworkChangeInvalidateSelection()
    stuckSocketCannotHoldCallerOrSurviveDeadline()
    println("Managed endpoints: exact config retention, numeric family selection, no payload/hot retry, ownership and bounded close checks passed")
}
