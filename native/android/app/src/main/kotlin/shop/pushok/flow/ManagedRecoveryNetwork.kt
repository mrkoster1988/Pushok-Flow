package shop.pushok.flow

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Parcel

/**
 * Passive, process-local evidence about the observed SET of validated physical networks.
 * Public Android APIs do not identify GoBackend's chosen underlying path. Neither an
 * available IPv6 route nor membership of this set proves which path carries VPN packets.
 *
 * Network objects and copied link properties remain private. Only a monotonic generation,
 * availability and elapsed times enter the native recovery policy; none enter diagnostics.
 */
internal class ManagedRecoveryNetwork(
    private val manager: ConnectivityManager,
    private val elapsedMs: () -> Long,
) {
    class Snapshot internal constructor(
        private val owner: ManagedRecoveryNetwork,
        val generation: Long,
        val stableSinceElapsedMs: Long,
        val observedElapsedMs: Long,
        val available: Boolean,
    ) {
        fun sameAvailableSet(other: Snapshot): Boolean = owner === other.owner &&
            available && other.available && generation == other.generation
        override fun toString(): String = "ManagedRecoveryNetworkSnapshot"
    }

    private var issuedRead = 0L
    private var generation = 0L
    private var observed = false
    private var inventory: Map<Network, LinkProperties>? = null
    private var stableSinceElapsedMs = 0L
    private var observedElapsedMs = 0L

    /**
     * No sockets, DNS, route selection or callbacks. The monitor samples before/after a
     * probe and the IO coordinator samples again immediately before its decision begins.
     * Changes are observed changes, not a claim to detect an unobserved A -> B -> A.
     */
    fun capture(current: () -> Boolean): Snapshot? {
        if (!current()) return null
        val serial = synchronized(this) {
            if (issuedRead == Long.MAX_VALUE) return null
            ++issuedRead
        }
        val next = try { readInventory(current) } catch (_: Exception) { null }
        if (!current()) return null
        val now = elapsedMs()
        if (now < 0) return null
        return synchronized(this) {
            // An older Binder read must never overwrite a newer observation, even when
            // its result arrives after the new connection's first sample.
            if (serial != issuedRead || !current()) return null
            if (!observed || inventory != next || now < observedElapsedMs) {
                if (generation == Long.MAX_VALUE) return null
                generation++
                stableSinceElapsedMs = now
                inventory = next
                observed = true
            }
            observedElapsedMs = now
            Snapshot(this, generation, stableSinceElapsedMs, now, !next.isNullOrEmpty())
        }
    }

    @Suppress("DEPRECATION")
    private fun readInventory(current: () -> Boolean): Map<Network, LinkProperties>? {
        val networks = manager.allNetworks.toSet()
        // Bound work on unusual devices. Incomplete evidence cannot authorize DOWN.
        if (networks.size > 32) return null
        val result = mutableMapOf<Network, LinkProperties>()
        for (network in networks) {
            if (!current()) return null
            val caps = manager.getNetworkCapabilities(network) ?: return null
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) continue
            val properties = manager.getLinkProperties(network) ?: return null
            // LinkProperties' copy constructor is not public Android SDK. Parceling is
            // its public deep-copy contract and keeps equality independent of mutation.
            val parcel = Parcel.obtain()
            try {
                properties.writeToParcel(parcel, 0)
                parcel.setDataPosition(0)
                result[network] = LinkProperties.CREATOR.createFromParcel(parcel)
            } finally { parcel.recycle() }
        }
        // Do not accept a partial snapshot collected while networks appeared/disappeared.
        if (!current() || manager.allNetworks.toSet() != networks) return null
        return result
    }
}
