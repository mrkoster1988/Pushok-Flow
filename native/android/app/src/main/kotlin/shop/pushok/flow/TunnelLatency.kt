package shop.pushok.flow

import android.content.Context
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Caller work is also bounded across Activity instances; overlapping requests are unavailable. */
internal object TunnelLatency {
    private val requests = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
        SynchronousQueue<Runnable>(),
        { task -> Thread(task, "flow-tcp-latency-request").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy())

    fun submit(context: Context, current: () -> Boolean, reply: (TunnelLatencyObservation) -> Unit) {
        try {
            requests.execute { reply(measure(context, current)) }
        } catch (_: RejectedExecutionException) {
            reply(TunnelLatencyObservation(TunnelLatencyResult.unavailable) { false })
        }
    }

    internal fun measure(context: Context, current: () -> Boolean): TunnelLatencyObservation = try {
        val network = OwnedTunnelNetwork.capture(context, current)
        if (network == null) TunnelLatencyObservation(TunnelLatencyResult.unavailable) { false }
        else {
            val result = TunnelLatencyProbe().measure(network::isCurrent, network.routes,
                network.resolve, network.sockets)
            TunnelLatencyObservation(result, network::isCurrent)
        }
    } catch (_: Exception) {
        TunnelLatencyObservation(TunnelLatencyResult.unavailable) { false }
    }
}
