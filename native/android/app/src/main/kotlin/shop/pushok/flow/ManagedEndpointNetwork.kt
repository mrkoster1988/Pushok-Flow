package shop.pushok.flow

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.wireguard.config.Config

/** Captures only the physical default network immediately before the first backend UP. */
internal object ManagedEndpointNetwork {
    private val selection = ManagedEndpointSelection()

    class Prepared(val config: Config, private val currentNetwork: () -> Boolean = { true }) {
        fun requireCurrent() {
            if (!currentNetwork()) throw TunnelConnectionFailure("WG_CONNECT_FAILED")
        }
        override fun toString() = "ManagedEndpointNetwork.Prepared(<redacted>)"
    }

    fun prepare(context: Context, config: Config, candidates: List<ManagedEndpointCandidate>,
        ensureActive: () -> Unit, selector: ManagedEndpointSelection = selection): Prepared {
        ensureActive()
        ManagedWireGuardEndpoints.validate(candidates, config)
        if (candidates.isEmpty()) return Prepared(config)
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return Prepared(config)
        val network = manager.activeNetwork ?: return Prepared(config)
        fun physicalDefault(): Boolean {
            if (manager.activeNetwork != network) return false
            val caps = manager.getNetworkCapabilities(network) ?: return false
            return !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
        if (!physicalDefault()) return Prepared(config)
        val properties = manager.getLinkProperties(network) ?: return Prepared(config)
        fun current(): Boolean = physicalDefault() && manager.getLinkProperties(network) == properties
        // LinkProperties alone cannot determine IPv4 usability on NAT64/464XLAT:
        // Android may route IPv4 through a stacked CLAT interface. Ask the socket API.
        val selected = selector.select(candidates, ensureActive, ::current, network::bindSocket)
        ensureActive()
        return Prepared(selected?.let { ManagedWireGuardEndpoints.apply(config, it) } ?: config, ::current)
            .also { it.requireCurrent() }
    }
}
