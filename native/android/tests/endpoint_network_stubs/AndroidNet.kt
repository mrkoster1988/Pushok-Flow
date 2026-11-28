package android.net

import java.net.DatagramSocket

class Network {
    var bind: (DatagramSocket) -> Unit = {}
    fun bindSocket(socket: DatagramSocket) = bind(socket)
}

data class LinkProperties(val generation: Int)

class NetworkCapabilities(val vpn: Boolean = false, val internet: Boolean = true, val notVpn: Boolean = true) {
    companion object {
        const val TRANSPORT_VPN = 4
        const val NET_CAPABILITY_NOT_VPN = 15
        const val NET_CAPABILITY_INTERNET = 12
    }
    fun hasTransport(value: Int) = value == TRANSPORT_VPN && vpn
    fun hasCapability(value: Int) = when (value) {
        NET_CAPABILITY_NOT_VPN -> notVpn
        NET_CAPABILITY_INTERNET -> internet
        else -> false
    }
}

class ConnectivityManager {
    var activeNetwork: Network? = null
    val capabilities = mutableMapOf<Network, NetworkCapabilities>()
    val properties = mutableMapOf<Network, LinkProperties>()
    fun getNetworkCapabilities(network: Network) = capabilities[network]
    fun getLinkProperties(network: Network) = properties[network]
}
