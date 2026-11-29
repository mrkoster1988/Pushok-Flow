package shop.pushok.flow

import android.content.Context
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** A bounded check on Flow's captured VPN network, never on the physical fallback. */
internal object TunnelInternet {
    // Bound the waiting callers as well as the I/O workers. An Activity recreation
    // or repeated MethodChannel request must not allocate another waiting thread.
    private val requests = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
        SynchronousQueue<Runnable>(),
        { task -> Thread(task, "flow-internet-request").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy())

    fun submit(context: Context, current: () -> Boolean, reply: (TunnelInternetObservation) -> Unit) {
        try {
            requests.execute { reply(observe(context, current)) }
        } catch (_: RejectedExecutionException) {
            reply(TunnelInternetObservation.unknown)
        }
    }

    /** Preserve the recovery monitor's synchronous, fixed-string contract. */
    fun check(context: Context, ownsTunnel: () -> Boolean): String =
        observe(context, ownsTunnel).currentResult()

    internal fun observe(context: Context, current: () -> Boolean): TunnelInternetObservation = try {
        val network = OwnedTunnelNetwork.capture(context, current)
        if (network == null) TunnelInternetObservation.unknown
        else {
            val status = TunnelInternetProbe().check(network::isCurrent, network.routes,
                network.resolve, network.sockets)
            TunnelInternetObservation(status, network::isCurrent)
        }
    } catch (_: Exception) {
        TunnelInternetObservation.unknown
    }
}
