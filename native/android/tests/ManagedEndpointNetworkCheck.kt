package shop.pushok.flow

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import com.wireguard.config.Config
import java.io.ByteArrayInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress

private val nativeV4 = ManagedEndpointCandidate("primary", 1, 4, "8.8.8.8", 51820)
private val nativeV6 = ManagedEndpointCandidate("alternate", 1, 6, "2606:4700:4700::1111", 51820)
private fun nativeConfig() = Config.parse(ByteArrayInputStream(("[Interface]\n" +
    "PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=\nAddress = 10.77.0.2/32\n" +
    "[Peer]\nPublicKey = AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI=\n" +
    "AllowedIPs = 0.0.0.0/0, ::/0\nEndpoint = original.example.invalid:51820\n").toByteArray()))

private class NativeRouteSocket : DatagramSocket(null as SocketAddress?) {
    var bound = false
    var destination: InetSocketAddress? = null
    var wasClosed = false
    override fun connect(address: SocketAddress) {
        check(bound)
        destination = address as InetSocketAddress
    }
    override fun getLocalAddress() = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 2))
    override fun send(packet: DatagramPacket) { error("No UDP payload during network selection") }
    override fun close() { super.close(); wasClosed = true }
}

private class NativeFixture {
    val manager = ConnectivityManager()
    val network = Network()
    val sockets = mutableListOf<NativeRouteSocket>()
    val config = nativeConfig()
    val context = Context(manager)
    val selector = ManagedEndpointSelection(createSocket = { NativeRouteSocket().also(sockets::add) })
    init {
        manager.activeNetwork = network
        manager.capabilities[network] = NetworkCapabilities()
        manager.properties[network] = LinkProperties(1)
        network.bind = { (it as NativeRouteSocket).bound = true }
    }
    fun prepare(fresh: () -> Boolean = { true }) =
        ManagedEndpointNetwork.configForActivation(context, config, listOf(nativeV6, nativeV4), {}, selector, fresh)
}

private fun defaultNetworkAndGenerationFences() {
    val stable = NativeFixture()
    check(stable.prepare().peers.single().endpoint.get().host == nativeV4.address)
    check(stable.sockets.size == 1 && stable.sockets.single().wasClosed)
    check(stable.sockets.single().destination!!.address.address.size == 4)

    for (change in listOf("network", "missing-properties", "vpn", "capability")) {
        val fixture = NativeFixture()
        fixture.network.bind = {
            (it as NativeRouteSocket).bound = true
            when (change) {
                "network" -> fixture.manager.activeNetwork = Network()
                "missing-properties" -> fixture.manager.properties.clear()
                "vpn" -> fixture.manager.capabilities[fixture.network] = NetworkCapabilities(vpn = true)
                else -> fixture.manager.capabilities[fixture.network] = NetworkCapabilities(notVpn = false)
            }
        }
        val error = runCatching { fixture.prepare() }.exceptionOrNull()
        check(error is TunnelConnectionFailure && error.code == "WG_CONNECT_FAILED")
        check(fixture.sockets.size == 1 && fixture.sockets.single().wasClosed)
    }
}

private fun sameNetworkRouteChangesDuringColdStart() {
    for (settles in listOf(true, false)) {
        val fixture = NativeFixture()
        var bindings = 0
        fixture.network.bind = {
            (it as NativeRouteSocket).bound = true
            bindings++
            if (bindings == 1 || !settles) fixture.manager.properties[fixture.network] = LinkProperties(bindings + 1)
        }
        val result = runCatching { fixture.prepare() }
        if (settles) check(result.getOrThrow().peers.single().endpoint.get().host == nativeV4.address)
        else check((result.exceptionOrNull() as? TunnelConnectionFailure)?.code == "WG_CONNECT_FAILED")
        check(bindings == 2 && fixture.sockets.all { it.wasClosed })
    }
}

private fun unknownNetworkPreservesOriginalConfig() {
    for (unknown in listOf("no-network", "vpn", "no-properties", "no-internet", "missing-capabilities")) {
        val fixture = NativeFixture()
        when (unknown) {
            "no-network" -> fixture.manager.activeNetwork = null
            "vpn" -> fixture.manager.capabilities[fixture.network] = NetworkCapabilities(vpn = true)
            "no-properties" -> fixture.manager.properties.clear()
            "no-internet" -> fixture.manager.capabilities[fixture.network] = NetworkCapabilities(internet = false)
            else -> fixture.manager.capabilities.clear()
        }
        check(fixture.prepare() === fixture.config)
        check(fixture.sockets.isEmpty())
    }
    val fixture = NativeFixture()
    check(ManagedEndpointNetwork.configForActivation(Context(null), fixture.config, listOf(nativeV4), {}, fixture.selector) === fixture.config)
    check(ManagedEndpointNetwork.configForActivation(fixture.context, fixture.config, emptyList(), {}, fixture.selector) === fixture.config)
    check(fixture.sockets.isEmpty())
}

fun main() {
    defaultNetworkAndGenerationFences()
    unknownNetworkPreservesOriginalConfig()
    val expired = NativeFixture()
    check(expired.prepare { false } === expired.config && expired.sockets.isEmpty())
    val race = NativeFixture()
    var fresh = true
    race.network.bind = { (it as NativeRouteSocket).bound = true; fresh = false }
    check(race.prepare { fresh } === race.config)
    sameNetworkRouteChangesDuringColdStart()
    println("Android endpoint selection: stable network, bounded cold-start retry, cancellation on lost network and freshness passed")
}
