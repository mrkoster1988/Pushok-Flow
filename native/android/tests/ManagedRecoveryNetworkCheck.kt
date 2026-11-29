package shop.pushok.flow

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private fun physical(manager: ConnectivityManager, id: Int, revision: Int = id): Network =
    Network(id).also {
        manager.capabilities[it] = NetworkCapabilities()
        manager.properties[it] = LinkProperties(revision)
    }

private fun observedSetIsPrivateCopiedAndOrderIndependent() {
    val manager = ConnectivityManager()
    var now = 1_000L
    val adapter = ManagedRecoveryNetwork(manager) { now }
    val wifi = physical(manager, 1)
    val mobile = physical(manager, 2)
    val vpn = physical(manager, 3)
    manager.capabilities[vpn] = NetworkCapabilities(vpn = true)
    manager.testNetworks = arrayOf(wifi, vpn)
    val first = adapter.capture { true }!!
    check(first.available && first.stableSinceElapsedMs == now)
    now = 7_000L
    manager.testNetworks = arrayOf(vpn, wifi)
    manager.properties[vpn]!!.testRevision++ // A VPN link change is not a physical-set change.
    val reordered = adapter.capture { true }!!
    check(first.sameAvailableSet(reordered))
    check(reordered.stableSinceElapsedMs == 1_000L && reordered.observedElapsedMs == now)
    manager.properties[wifi]!!.testRevision++ // Mutating the returned object cannot mutate our old copy.
    val changedLink = adapter.capture { true }!!
    check(!first.sameAvailableSet(changedLink) && changedLink.generation > first.generation)
    manager.testNetworks = arrayOf(vpn, wifi, mobile)
    now = 8_000L
    val both = adapter.capture { true }!!
    check(both.generation > changedLink.generation)
    manager.testNetworks = arrayOf(mobile, wifi, vpn)
    check(both.sameAvailableSet(adapter.capture { true }!!))
    manager.testNetworks = arrayOf(wifi, vpn)
    val returned = adapter.capture { true }!!
    check(returned.generation > both.generation) // Observed A -> A+B -> A is not the old epoch.
    check(!returned.sameAvailableSet(first))
    check(!returned.sameAvailableSet(ManagedRecoveryNetwork(manager) { now }.capture { true }!!))
    check(returned.toString() == "ManagedRecoveryNetworkSnapshot")
}

private fun unavailableOrPartialEvidenceInvalidatesPreviousProof() {
    val manager = ConnectivityManager()
    var now = 10_000L
    val adapter = ManagedRecoveryNetwork(manager) { now }
    val wifi = physical(manager, 1)
    manager.testNetworks = arrayOf(wifi)
    val first = adapter.capture { true }!!
    manager.capabilities[wifi] = NetworkCapabilities(validated = false)
    now++
    val unvalidated = adapter.capture { true }!!
    check(!unvalidated.available && !first.sameAvailableSet(unvalidated))
    manager.capabilities[wifi] = NetworkCapabilities()
    val returned = adapter.capture { true }!!
    check(returned.available && returned.generation > unvalidated.generation)
    manager.properties.remove(wifi)
    val missing = adapter.capture { true }!!
    check(!missing.available && missing.generation > returned.generation)
    manager.properties[wifi] = LinkProperties()
    manager.beforeCapabilities = { error("Android read unavailable") }
    check(!adapter.capture { true }!!.available)
    manager.beforeCapabilities = { }
    val recovered = adapter.capture { true }!!
    manager.beforeProperties = { manager.testNetworks = emptyArray() }
    val partial = adapter.capture { true }!!
    check(!partial.available && !recovered.sameAvailableSet(partial))
    manager.beforeProperties = { }
    check(adapter.capture { false } == null)
    manager.testNetworks = (1..33).map { physical(manager, it) }.toTypedArray()
    check(!adapter.capture { true }!!.available)
}

private fun lateBinderReadCannotOverwriteNewerEvidence() {
    val manager = ConnectivityManager()
    val wifi = physical(manager, 1)
    manager.testNetworks = arrayOf(wifi)
    val adapter = ManagedRecoveryNetwork(manager) { 10_000L }
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val finished = CountDownLatch(1)
    var stale: ManagedRecoveryNetwork.Snapshot? = null
    manager.beforeProperties = {
        if (Thread.currentThread().name == "old-network-read") {
            entered.countDown()
            check(release.await(2, TimeUnit.SECONDS))
        }
    }
    val worker = Thread({
        try { stale = adapter.capture { true } } finally { finished.countDown() }
    }, "old-network-read")
    worker.start()
    check(entered.await(2, TimeUnit.SECONDS))
    val newer = adapter.capture { true }!!
    release.countDown()
    check(finished.await(2, TimeUnit.SECONDS))
    worker.join(2_000L)
    check(stale == null)
    check(newer.sameAvailableSet(adapter.capture { true }!!))
}

private fun beforeAfterProbeDoesNotJoinDifferentObservedNetworks() {
    val manager = ConnectivityManager()
    var now = 0L
    val wifi = physical(manager, 1)
    val mobile = physical(manager, 2)
    manager.testNetworks = arrayOf(wifi)
    val adapter = ManagedRecoveryNetwork(manager) { now }
    val policy = ManagedFailoverPolicy()
    val token = policy.start("primary", "feed")
    adapter.capture { true }
    fun observeProbe(changeDuringProbe: (() -> Unit)? = null): ManagedFailoverPolicy.Switch? {
        val before = adapter.capture { true }!!
        changeDuringProbe?.invoke()
        val after = adapter.capture { true }!!
        return policy.observe(token, ManagedFailoverPolicy.Sample("primary", "feed",
            listOf("primary", "reserve"), 1_000L, 100L, now, true, after.available,
            if (before.sameAvailableSet(after)) "timeout" else "unknown", true,
            after.generation, after.stableSinceElapsedMs))
    }
    now = 10_000L
    check(observeProbe() == null)
    now = 20_000L
    check(observeProbe { manager.testNetworks = arrayOf(mobile) } == null)
    now = 26_000L
    check(observeProbe() == null) // Only B's first stable failure.
    now = 32_000L
    val change = observeProbe()!!
    check(change.networkGeneration == adapter.capture { true }!!.generation)
}

fun main() {
    observedSetIsPrivateCopiedAndOrderIndependent()
    unavailableOrPartialEvidenceInvalidatesPreviousProof()
    lateBinderReadCannotOverwriteNewerEvidence()
    beforeAfterProbeDoesNotJoinDifferentObservedNetworks()
    check(android.os.Parcel.obtainedCount == android.os.Parcel.recycledCount)
    println("Actual Android recovery network adapter: set changes, copies, bounds, stale reads and probe fences passed")
}
