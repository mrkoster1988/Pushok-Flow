package android.net

import android.os.Parcel

data class Network(val testId: Int)

class LinkProperties(var testRevision: Int = 0) {
    fun writeToParcel(parcel: Parcel, flags: Int) { parcel.writeInt(testRevision) }
    override fun equals(other: Any?): Boolean = other is LinkProperties && testRevision == other.testRevision
    override fun hashCode(): Int = testRevision
    companion object {
        val CREATOR = object : Creator {
            override fun createFromParcel(parcel: Parcel): LinkProperties = LinkProperties(parcel.readInt())
        }
    }
    interface Creator { fun createFromParcel(parcel: Parcel): LinkProperties }
}

class NetworkCapabilities(
    val vpn: Boolean = false,
    val internet: Boolean = true,
    val validated: Boolean = true,
    val notVpn: Boolean = !vpn,
) {
    fun hasTransport(value: Int): Boolean = value == TRANSPORT_VPN && vpn
    fun hasCapability(value: Int): Boolean = when (value) {
        NET_CAPABILITY_INTERNET -> internet
        NET_CAPABILITY_VALIDATED -> validated
        NET_CAPABILITY_NOT_VPN -> notVpn
        else -> false
    }
    companion object {
        const val TRANSPORT_VPN = 4
        const val NET_CAPABILITY_INTERNET = 12
        const val NET_CAPABILITY_NOT_VPN = 15
        const val NET_CAPABILITY_VALIDATED = 16
    }
}

open class ConnectivityManager {
    var testNetworks: Array<Network> = emptyArray()
    val capabilities = mutableMapOf<Network, NetworkCapabilities>()
    val properties = mutableMapOf<Network, LinkProperties>()
    var beforeCapabilities: (Network) -> Unit = { }
    var beforeProperties: (Network) -> Unit = { }
    open val allNetworks: Array<Network> get() = testNetworks.copyOf()
    open fun getNetworkCapabilities(network: Network): NetworkCapabilities? {
        beforeCapabilities(network)
        return capabilities[network]
    }
    open fun getLinkProperties(network: Network): LinkProperties? {
        beforeProperties(network)
        return properties[network]
    }
}
