package shop.pushok.flow

/** Native-only receipt. Epoch is a boot counter or a process nonce, never a network identifier. */
class ManagedEndpointClockSample(val epoch: String, val elapsedMs: Long) {
    fun valid() = epoch.length in 1..80 && epoch.all { it.isLetterOrDigit() || it in ":-" } && elapsedMs >= 0
    override fun toString() = "ManagedEndpointClockSample(<redacted>)"
}

/** A live request nonce prevents a previously cached body from acquiring a new clock anchor. */
class ManagedEndpointReceipt(val clock: ManagedEndpointClockSample?, val nonce: String) {
    fun valid() = validNonce(nonce) && clock?.valid() != false
    override fun toString() = "ManagedEndpointReceipt(<redacted>)"
    companion object {
        fun validNonce(value: String?) = value != null && value.length == 32 &&
            value.all { it in '0'..'9' || it in 'a'..'f' }
    }
}

/** Encrypted proof lifetime; wall-clock adjustment cannot renew it. */
data class ManagedEndpointLease(val epoch: String, val startedElapsedMs: Long, val validUntilElapsedMs: Long) {
    fun valid() = ManagedEndpointClockSample(epoch, startedElapsedMs).valid() &&
        validUntilElapsedMs > startedElapsedMs && validUntilElapsedMs - startedElapsedMs <= MAX_VALIDITY_MS

    fun fresh(sample: ManagedEndpointClockSample): Boolean = valid() && sample.valid() && epoch == sample.epoch &&
        sample.elapsedMs >= startedElapsedMs && sample.elapsedMs < validUntilElapsedMs

    override fun toString() = "ManagedEndpointLease(<redacted>)"

    companion object {
        const val MAX_VALIDITY_MS = 180_000L

        fun from(generatedAt: Long?, validUntil: Long?, receipt: ManagedEndpointReceipt?): ManagedEndpointLease? {
            val clock = receipt?.clock ?: return null
            if (generatedAt == null || validUntil == null || !receipt.valid()) return null
            if (generatedAt <= 0 || validUntil <= generatedAt || validUntil - generatedAt > MAX_VALIDITY_MS) return null
            // Server timestamps are whole seconds. Reserve a second for quantization;
            // request-start anchoring also charges redirects, download and commit delay.
            val remaining = validUntil - generatedAt - 1_000L
            if (remaining <= 0 ||
                clock.elapsedMs > Long.MAX_VALUE - remaining) return null
            return ManagedEndpointLease(clock.epoch, clock.elapsedMs, clock.elapsedMs + remaining)
        }
    }
}
