package shop.pushok.flow

/** A completed check can become obsolete while its reply waits in the Android UI queue. */
internal class TunnelInternetObservation(
    private val status: String,
    private val current: () -> Boolean,
) {
    companion object {
        val unknown = TunnelInternetObservation("unknown") { false }
        private val statuses = setOf("ok", "dns", "https", "service", "unknown")
    }

    fun currentResult(): String = try {
        if (status in statuses && current()) status else "unknown"
    } catch (_: Exception) { "unknown" }
}
