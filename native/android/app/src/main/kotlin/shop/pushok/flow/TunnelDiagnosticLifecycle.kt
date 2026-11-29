package shop.pushok.flow

/** A resumed Activity owns one generation shared by its Internet and latency checks. */
internal class TunnelDiagnosticLifecycle {
    private var generation: Any? = null
    private var destroyed = false

    @Synchronized fun resume() { if (!destroyed) generation = Any() }
    @Synchronized fun pause() { generation = null }
    @Synchronized fun destroy() { destroyed = true; generation = null }
    @Synchronized fun capture(): Any? = generation
    @Synchronized fun isCurrent(ticket: Any): Boolean = generation === ticket && !destroyed
}
