package shop.pushok.flow

private fun proofClockBoundaries() {
    val generated = 1_700_000_000_000L
    fun received(epoch: String, time: Long) = ManagedEndpointReceipt(ManagedEndpointClockSample(epoch, time), "a".repeat(32))
    val receipt = received("boot:50", 10_000)
    val lease = checkNotNull(ManagedEndpointLease.from(generated, generated + 180_000, receipt))
    check(lease.startedElapsedMs == 10_000L && lease.validUntilElapsedMs == 189_000L)
    check(lease.fresh(ManagedEndpointClockSample("boot:50", 10_000)))
    check(lease.fresh(ManagedEndpointClockSample("boot:50", 188_999)))
    check(!lease.fresh(ManagedEndpointClockSample("boot:50", 189_000)))
    check(!lease.fresh(ManagedEndpointClockSample("boot:51", 80_000)))
    check(!lease.fresh(ManagedEndpointClockSample("boot:50", 9_999)))
    // A delayed download or catalog commit never starts a new 180-second timer.
    val delayed = ManagedEndpointLease.from(generated, generated + 180_000, receipt)
    check(delayed == lease && !delayed!!.fresh(ManagedEndpointClockSample("boot:50", 200_000)))
    // An already aged proof authorizes only its remaining time, with rounding reserved.
    val aged = checkNotNull(ManagedEndpointLease.from(generated, generated + 9_000, receipt))
    check(aged.validUntilElapsedMs == 18_000L)
    check(ManagedEndpointLease.from(generated, generated + 1_000, receipt) == null)
    check(ManagedEndpointLease.from(generated, generated + 180_000, null) == null)
    check(ManagedEndpointLease.from(generated, generated + 181_001, receipt) == null)
    check(ManagedEndpointLease.from(generated, generated + 180_000,
        received("boot:50", Long.MAX_VALUE)) == null)
    // A device without a reliable boot count gets only a process-scoped lease.
    val process = checkNotNull(ManagedEndpointLease.from(generated, generated + 180_000,
        received("process:first", 10_000)))
    check(!process.fresh(ManagedEndpointClockSample("process:second", 20_000)))
    check(!lease.toString().contains("boot:50") && !receipt.toString().contains("boot:50"))
}

fun main() {
    proofClockBoundaries()
    println("Endpoint freshness: request-start budget, sleep-compatible elapsed samples, strict expiry, reboot/reset, process fallback and redaction passed")
}
