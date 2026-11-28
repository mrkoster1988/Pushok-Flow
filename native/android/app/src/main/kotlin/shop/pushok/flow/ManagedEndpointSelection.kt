package shop.pushok.flow

import java.net.DatagramSocket
import java.net.InetSocketAddress

/** Local route/source-family selection only: never sends a UDP packet or tests peer health. */
internal class ManagedEndpointSelection(
    private val pool: BoundedNetworkPool = sharedPool,
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val createSocket: () -> DatagramSocket = { DatagramSocket(null) },
) {
    companion object {
        private val sharedPool = BoundedNetworkPool("pushok-endpoint-route")
        private const val DEADLINE_MS = 1_000L
    }

    fun select(candidates: List<ManagedEndpointCandidate>, ensureActive: () -> Unit,
        currentNetwork: () -> Boolean, bind: (DatagramSocket) -> Unit): ManagedEndpointCandidate? {
        fun current() {
            ensureActive()
            if (!currentNetwork()) throw TunnelConnectionFailure("WG_CONNECT_FAILED")
        }
        current()
        if (candidates.isEmpty()) return null
        val call = pool.newCall<ManagedEndpointCandidate?>(elapsedMs() + DEADLINE_MS, elapsedMs)
        return try {
            call.run(::current) { task ->
                fun checkNetwork() {
                    task.check()
                    current()
                }
                ManagedWireGuardEndpoints.select(candidates, ::checkNetwork) { candidate ->
                    val address = ManagedWireGuardEndpoints.address(candidate.address, candidate.family)
                    val socket = createSocket()
                    try {
                        task.setAbort { socket.close() }
                        checkNetwork()
                        bind(socket) // Must bind before connect; never bind the whole process.
                        checkNetwork()
                        socket.connect(InetSocketAddress(address, candidate.port))
                        checkNetwork()
                        val source = socket.localAddress
                        !source.isAnyLocalAddress && !source.isLoopbackAddress && !source.isMulticastAddress &&
                            source.address.size == address.address.size
                    } catch (failure: BoundedNetworkFailure) { throw failure }
                    catch (failure: TunnelConnectionFailure) { throw failure }
                    catch (_: Exception) { false }
                    finally { socket.close(); task.setAbort(null) }
                }
            }
        } catch (_: BoundedNetworkFailure) {
            // Selection failure does not replace the established connection behavior.
            // A lost intent/network is different and must still stop activation.
            current()
            null
        } finally { call.cancel() }
    }
}
