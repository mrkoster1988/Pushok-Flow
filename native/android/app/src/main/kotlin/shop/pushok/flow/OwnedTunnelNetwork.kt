package shop.pushok.flow

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.os.Build
import android.os.Process
import java.net.InetAddress
import javax.net.SocketFactory

/** DNS, sockets and routes belong to one captured Flow VPN, never a default-network fallback. */
internal class OwnedTunnelNetwork private constructor(
    val routes: TunnelInternetPolicy.Routes,
    val sockets: SocketFactory,
    val resolve: (String) -> List<InetAddress>,
    private val current: () -> Boolean,
) {
    fun isCurrent(): Boolean = try { current() } catch (_: Exception) { false }

    companion object {
        fun capture(context: Context, ownsTunnel: () -> Boolean): OwnedTunnelNetwork? {
            val manager = context.getSystemService(ConnectivityManager::class.java)
            val network = manager.activeNetwork ?: return null
            val properties = manager.getLinkProperties(network) ?: return null
            fun current(): Boolean {
                val caps = manager.getNetworkCapabilities(network) ?: return false
                return ownsTunnel() && manager.activeNetwork == network &&
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    (Build.VERSION.SDK_INT < 29 || caps.ownerUid == Process.myUid()) &&
                    manager.getLinkProperties(network) == properties
            }
            if (!current()) return null
            val routes = TunnelInternetPolicy.Routes(properties.interfaceName, properties.routes.map { route ->
                TunnelInternetPolicy.Route(route.destination.address, route.destination.prefixLength,
                    route.getInterface(),
                    // Before API 33, Android's blocked-family /0 is identifiable
                    // through isDefaultRoute, which also requires UNICAST.
                    if (Build.VERSION.SDK_INT >= 33) route.type == RouteInfo.RTN_UNICAST
                    else route.destination.prefixLength != 0 || route.isDefaultRoute)
            })
            return OwnedTunnelNetwork(routes, network.socketFactory,
                { host -> network.getAllByName(host).toList() }, ::current)
        }
    }
}
