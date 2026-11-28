package shop.pushok.flow

/** Recheck after posting to the UI; network/session changes can overtake a completed measurement. */
internal class TunnelLatencyObservation(
    private val result: TunnelLatencyResult,
    private val current: () -> Boolean,
) {
    fun currentResult(): TunnelLatencyResult = try {
        if (current()) result else TunnelLatencyResult.unavailable
    } catch (_: Exception) { TunnelLatencyResult.unavailable }
}

/** A resumed Activity owns one generation. Pausing/replacement permanently invalidates its tickets. */
internal class TunnelLatencyLifecycle {
    private var generation: Any? = null
    private var destroyed = false

    @Synchronized fun resume() { if (!destroyed) generation = Any() }
    @Synchronized fun pause() { generation = null }
    @Synchronized fun destroy() { destroyed = true; generation = null }
    @Synchronized fun capture(): Any? = generation
    @Synchronized fun isCurrent(ticket: Any): Boolean = generation === ticket && !destroyed
}
