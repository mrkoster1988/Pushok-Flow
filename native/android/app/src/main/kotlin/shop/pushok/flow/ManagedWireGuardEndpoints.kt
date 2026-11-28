package shop.pushok.flow

import com.wireguard.config.Config
import com.wireguard.config.InetAddresses
import com.wireguard.config.InetEndpoint
import com.wireguard.config.Peer
import java.net.InetAddress
import java.io.ByteArrayInputStream

/** Provider metadata stays in the encrypted catalog and never appears in diagnostics. */
data class ManagedEndpointCandidate(val id: String, val version: Long, val family: Int,
    val address: String, val port: Int) {
    override fun toString() = "ManagedEndpointCandidate(<redacted>)"
}

/** Numeric endpoint policy shared with Shop; this does not restrict existing .conf files. */
internal object ManagedWireGuardEndpoints {
    fun validate(candidates: List<ManagedEndpointCandidate>, rawConfig: String) {
        if (candidates.isEmpty()) return
        try {
            validate(candidates, Config.parse(ByteArrayInputStream(rawConfig.toByteArray(Charsets.UTF_8))))
        } catch (_: Exception) { invalid() }
    }

    fun address(value: String, family: Int): InetAddress {
        if (value.isEmpty() || value.length > 39 || family !in setOf(4, 6)) invalid()
        if (family == 4) {
            val parts = value.split('.')
            if (parts.size != 4 || parts.any { it.isEmpty() || it.length > 3 ||
                    it.any { char -> char !in '0'..'9' } ||
                    (it.length > 1 && it[0] == '0') || it.toIntOrNull() !in 0..255 }) invalid()
        } else if (value.any { it !in "0123456789abcdef:" } || ':' !in value) invalid()
        // WireGuard's numeric parser does not perform DNS. Reject mapped/compatible
        // forms before their address family can be normalized by a platform parser.
        val parsed = try { InetAddresses.parse(value) } catch (_: Exception) { invalid() }
        val bytes = parsed.address.map { it.toInt() and 255 }
        if (family == 4) {
            if (bytes.size != 4) invalid()
            val a = bytes[0]; val b = bytes[1]; val c = bytes[2]
            if (a == 0 || a == 10 || a == 127 || a >= 224 ||
                (a == 100 && b in 64..127) || (a == 169 && b == 254) ||
                (a == 172 && b in 16..31) || (a == 192 && (b == 168 ||
                    (b == 0 && c in setOf(0, 2)) || (b == 88 && c == 99))) ||
                (a == 198 && (b in 18..19 || (b == 51 && c == 100))) ||
                (a == 203 && b == 0 && c == 113)) invalid()
        } else {
            if (bytes.size != 16 || bytes[0] and 0xe0 != 0x20 ||
                (bytes[0] == 0x20 && bytes[1] == 1 && bytes[2] < 2) ||
                (bytes[0] == 0x20 && bytes[1] == 1 && bytes[2] == 0x0d && bytes[3] == 0xb8) ||
                (bytes[0] == 0x20 && bytes[1] == 2) ||
                (bytes[0] == 0x3f && bytes[1] == 0xff && bytes[2] and 0xf0 == 0) ||
                canonicalV6(bytes) != value) invalid()
        }
        return parsed
    }

    private fun canonicalV6(bytes: List<Int>): String {
        val groups = (0 until 8).map { (bytes[it * 2] shl 8) or bytes[it * 2 + 1] }
        var bestStart = -1
        var bestLength = 1 // RFC 5952 never compresses one zero group.
        var index = 0
        while (index < groups.size) {
            if (groups[index] != 0) { index++; continue }
            val start = index
            while (index < groups.size && groups[index] == 0) index++
            if (index - start > bestLength) { bestStart = start; bestLength = index - start }
        }
        if (bestStart < 0) return groups.joinToString(":") { it.toString(16) }
        return groups.take(bestStart).joinToString(":") { it.toString(16) } + "::" +
            groups.drop(bestStart + bestLength).joinToString(":") { it.toString(16) }
    }

    fun validate(candidates: List<ManagedEndpointCandidate>, config: Config) {
        if (candidates.size > 2 || candidates.map { it.id }.distinct().size != candidates.size ||
            candidates.map { it.family }.distinct().size != candidates.size) invalid()
        if (candidates.isEmpty()) return
        if (config.peers.size != 1) invalid()
        val port = config.peers.single().endpoint.orElse(null)?.port ?: invalid()
        for (candidate in candidates) {
            if (!SubscriptionFeed.validProviderId(candidate.id) ||
                candidate.version !in 1..SubscriptionFeed.MAX_REVISION ||
                candidate.port !in 1..65535 || candidate.port != port) invalid()
            address(candidate.address, candidate.family)
        }
    }

    /** Only used before the first UP. All keys, routes, DNS and interface options are retained. */
    fun apply(config: Config, candidate: ManagedEndpointCandidate): Config {
        validate(listOf(candidate), config)
        val original = config.peers.single()
        val endpoint = if (candidate.family == 6) "[${candidate.address}]:${candidate.port}"
            else "${candidate.address}:${candidate.port}"
        val peer = Peer.Builder().setPublicKey(original.publicKey).addAllowedIps(original.allowedIps)
            .setEndpoint(InetEndpoint.parse(endpoint))
        original.preSharedKey.ifPresent { peer.setPreSharedKey(it) }
        original.persistentKeepalive.ifPresent { peer.setPersistentKeepalive(it) }
        return Config.Builder().setInterface(config.`interface`).addPeer(peer.build()).build()
    }

    /** Family order is independent of provider order. A route result is not peer health. */
    fun select(candidates: List<ManagedEndpointCandidate>, ensureCurrent: () -> Unit,
        routeAvailable: (ManagedEndpointCandidate) -> Boolean): ManagedEndpointCandidate? {
        ensureCurrent()
        for (candidate in candidates.sortedBy { it.family }) {
            ensureCurrent()
            val available = routeAvailable(candidate)
            ensureCurrent()
            if (available) return candidate
        }
        return null
    }

    private fun invalid(): Nothing = throw SubscriptionFailure("SUBSCRIPTION_INVALID")
}
