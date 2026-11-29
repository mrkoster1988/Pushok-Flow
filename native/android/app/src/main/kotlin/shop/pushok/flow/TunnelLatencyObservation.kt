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
