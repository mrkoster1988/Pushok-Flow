package shop.pushok.flow

import android.content.Context

/** A bounded check on Flow's captured VPN network, never on the physical fallback. */
internal object TunnelInternet {
    fun check(context: Context, ownsTunnel: () -> Boolean): String {
        val network = OwnedTunnelNetwork.capture(context, ownsTunnel) ?: return "unknown"
        return TunnelInternetProbe().check(network::isCurrent, network.routes,
            network.resolve, network.sockets)
    }
}
