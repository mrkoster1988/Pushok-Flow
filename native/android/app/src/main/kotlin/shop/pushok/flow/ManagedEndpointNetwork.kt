package shop.pushok.flow

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import com.wireguard.config.Config

/** Select a route on the physical default immediately before the first backend UP. */
internal object ManagedEndpointNetwork {
    private val selection = ManagedEndpointSelection()

    fun configForActivation(context: Context, config: Config, candidates: List<ManagedEndpointCandidate>,
        ensureActive: () -> Unit, selector: ManagedEndpointSelection = selection,
        fresh: () -> Boolean = { false }): Config {
        ensureActive()
        ManagedWireGuardEndpoints.validate(candidates, config)
        if (candidates.isEmpty() || !fresh()) return config
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return config
        val network = manager.activeNetwork ?: return config
        fun physicalDefault(): Boolean {
            if (manager.activeNetwork != network) return false
            val caps = manager.getNetworkCapabilities(network) ?: return false
            return !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
        if (!physicalDefault()) return config
        val initial = manager.getLinkProperties(network) ?: return config

        fun select(properties: LinkProperties): Config {
            fun current() = physicalDefault() && manager.getLinkProperties(network) == properties
            // A socket bound to this network also sees Android's stacked CLAT route.
            val endpoint = selector.select(candidates, ensureActive, ::current, network::bindSocket)
            val chosen = endpoint?.let { ManagedWireGuardEndpoints.apply(config, it) }
            ensureActive()
            if (!current()) throw TunnelConnectionFailure("WG_CONNECT_FAILED")
            return if (chosen != null && fresh()) chosen else config
        }

        return try {
            select(initial)
        } catch (failure: TunnelConnectionFailure) {
            // Wi-Fi can finish configuring its routes during startup. Discard the
            // first selection and inspect the same physical network once more.
            if (failure.code != "WG_CONNECT_FAILED" || !physicalDefault()) throw failure
            val updated = manager.getLinkProperties(network) ?: throw failure
            if (updated == initial) throw failure
            ensureActive()
            select(updated)
        }
    }
}
