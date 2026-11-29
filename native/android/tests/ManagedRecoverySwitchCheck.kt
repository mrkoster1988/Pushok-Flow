package shop.pushok.flow

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities

/** Recording backend port for the same coordinator used by ManagedWireGuardRecovery. */
private class RecoveryFixture {
    var now = 0L
    val manager = ConnectivityManager()
    val networkA = Network(1)
    val networkB = Network(2)
    val adapter = ManagedRecoveryNetwork(manager) { now }
    val policy = ManagedFailoverPolicy()
    val generation = policy.start("primary", "feed")
    val gate = ProfileOperationGate()
    val intent = gate.captureIntent()!!
    val gateToken = gate.acquire()!!
    val coordinator = ManagedRecoverySwitchCoordinator(policy) { now }
    val events = mutableListOf<String>()
    var serviceOwned = true
    var authorized = true
    var lockdown = true
    var originalAuthorized = true
    var tunnel: String? = "primary"
    var prepareAction: () -> Boolean = { true }
    var beforeEvidence: () -> Unit = { }
    var afterDown: () -> Unit = { }
    var activateAction: () -> Boolean = { true }

    init {
        for (network in listOf(networkA, networkB)) {
            manager.capabilities[network] = NetworkCapabilities()
            manager.properties[network] = LinkProperties(network.testId)
        }
        manager.testNetworks = arrayOf(networkA)
        adapter.capture { true }
    }

    fun sample(): ManagedFailoverPolicy.Switch? {
        val before = adapter.capture { true }!!
        val after = adapter.capture { true }!!
        return policy.observe(generation, ManagedFailoverPolicy.Sample("primary", "feed",
            listOf("primary", "reserve", "reserve-2"), 1_000L, 100L, now, true,
            after.available, if (before.sameAvailableSet(after)) "https" else "unknown", true,
            after.generation, after.stableSinceElapsedMs))
    }

    fun ticket(at: Long = 20_000L): ManagedFailoverPolicy.Switch {
        now = at - 10_000L
        check(sample() == null)
        now = at
        return sample()!!
    }

    fun current(): Boolean = gate.isOwner(gateToken) && gate.isCurrentIntent(intent) && serviceOwned

    fun effects(change: ManagedFailoverPolicy.Switch) = object : ManagedRecoverySwitchCoordinator.Effects {
        fun requireAuthority(original: Boolean = false) {
            check(policy.owns(change) && current() && authorized && lockdown)
            if (original) check(originalAuthorized)
        }

        override fun isCurrent(): Boolean = current()
        override fun prepare(): Boolean {
            events += "prepare"
            return prepareAction()
        }
        override fun requireStartAuthority() {
            requireAuthority(original = true)
            check(tunnel == "primary")
            events += "authority"
        }
        override fun observeNetworkGeneration(): Long? {
            beforeEvidence()
            events += "evidence"
            return adapter.capture { current() }?.takeIf { it.available }?.generation
        }
        override fun requireStartGuard() { requireAuthority(original = true) }
        override fun disconnect() {
            check(policy.owns(change) && current())
            events += "DOWN"
            tunnel = null
            afterDown()
        }
        override fun activateTarget(): Boolean = ManagedActivation.connect(validate = { requireAuthority() }, activate = {
            events += "UP:reserve"
            tunnel = "reserve"
            activateAction()
        }, deactivate = {
            if (policy.owns(change) && current()) { events += "DOWN:own-failed-UP"; tunnel = null }
        })
        override fun restoreOriginal(): Boolean {
            // Mirrors the port contract: no additional DOWN before original authority.
            requireAuthority(original = true)
            if (tunnel != null) { events += "DOWN:restore"; tunnel = null }
            return ManagedActivation.connect(validate = { requireAuthority(original = true) }, activate = {
                events += "UP:primary"
                tunnel = "primary"
                true
            }, deactivate = {
                if (policy.owns(change) && current()) { events += "DOWN:own-failed-restore"; tunnel = null }
            })
        }
    }
}

private fun queueAndPreparationDelayCannotStartDestructiveWork() {
    for (duringPreparation in listOf(false, true)) {
        val f = RecoveryFixture()
        val change = f.ticket()
        if (duringPreparation) f.prepareAction = { f.now = change.deadlineElapsedMs; true }
        else f.now = change.deadlineElapsedMs
        val result = f.coordinator.run(change, f.effects(change))
        check(!result.started && !result.switched && !result.restored)
        check(f.tunnel == "primary" && "DOWN" !in f.events)
        check(!f.policy.owns(change))
        if (!duringPreparation) check(f.events.isEmpty())
        val retry = f.ticket(at = 60_000L)
        check(retry.toProfileId == "reserve") // No attempt/cooldown spent in the queue.
    }
}

private fun freshAndroidEvidenceIsRequiredImmediatelyBeforeDown() {
    for (transition in listOf("A-to-B", "A-B-A", "links", "validation", "unavailable")) {
        val f = RecoveryFixture()
        val change = f.ticket()
        f.beforeEvidence = {
            when (transition) {
                "A-to-B" -> f.manager.testNetworks = arrayOf(f.networkB)
                "A-B-A" -> {
                    f.manager.testNetworks = arrayOf(f.networkB)
                    f.adapter.capture { true }
                    f.manager.testNetworks = arrayOf(f.networkA)
                }
                "links" -> f.manager.properties[f.networkA]!!.testRevision++
                "validation" -> f.manager.capabilities[f.networkA] = NetworkCapabilities(validated = false)
                "unavailable" -> f.manager.beforeCapabilities = { error("unavailable") }
            }
        }
        val result = f.coordinator.run(change, f.effects(change))
        check(!result.started && f.tunnel == "primary" && "DOWN" !in f.events) { transition }
        check(!f.policy.owns(change))
    }
    for (lost in listOf("lockdown", "account", "intent")) {
        val f = RecoveryFixture()
        val change = f.ticket()
        f.manager.beforeProperties = {
            when (lost) {
                "lockdown" -> f.lockdown = false
                "account" -> f.authorized = false
                "intent" -> f.gate.requestStop()
            }
        }
        val result = f.coordinator.run(change, f.effects(change))
        check(!result.started && f.tunnel == "primary" && "DOWN" !in f.events) { lost }
    }
}

private fun deferredTicketCannotAliasOrFinishTheNextDecision() {
    val f = RecoveryFixture()
    val old = f.ticket()
    f.prepareAction = { false }
    check(!f.coordinator.run(old, f.effects(old)).started)
    val next = f.ticket(at = 40_000L)
    check(old !== next && old.toProfileId == next.toProfileId)
    f.events.clear()
    f.policy.complete(old, true)
    f.policy.defer(old)
    check(!f.coordinator.run(old, f.effects(old)).started)
    check(f.events.isEmpty() && f.policy.owns(next))
    f.prepareAction = { true }
    val result = f.coordinator.run(next, f.effects(next))
    check(result.started && result.switched && !result.restored && f.tunnel == "reserve")
    check(f.events == listOf("prepare", "authority", "evidence", "DOWN", "UP:reserve"))
    f.events.clear()
    check(!f.coordinator.run(next, f.effects(next)).started)
    check(f.events.isEmpty()) // Successful tickets are one-shot, too.
}

private fun compensationUsesOwnershipNotExpiredPathEvidence() {
    val f = RecoveryFixture()
    val change = f.ticket()
    f.afterDown = {
        f.now = 1_000_000L
        f.manager.testNetworks = arrayOf(f.networkB)
        check(f.adapter.capture { true }!!.generation != change.networkGeneration)
    }
    f.activateAction = { error("candidate backend failed") }
    val result = f.coordinator.run(change, f.effects(change))
    check(result.started && !result.switched && result.restored && f.tunnel == "primary")
    check(f.events == listOf("prepare", "authority", "evidence", "DOWN", "UP:reserve",
        "DOWN:restore", "UP:primary"))
    check(f.policy.status == "unavailable") // Restoration is not proof of traffic recovery.
}

private fun startDeadlineDoesNotTearDownAValidReplacement() {
    val f = RecoveryFixture()
    val change = f.ticket()
    f.afterDown = { f.now = change.deadlineElapsedMs + 1L }
    val result = f.coordinator.run(change, f.effects(change))
    check(result.started && result.switched && !result.restored && f.tunnel == "reserve")
    check(f.events.count { it.startsWith("DOWN") } == 1)
    check(f.policy.status == "checking")
}

private fun stopAndReplacementOwnersWinOverCompensationAndFinally() {
    for (point in listOf("before", "after-DOWN", "during-UP")) {
        val f = RecoveryFixture()
        val change = f.ticket()
        fun replaceIntent() {
            val stop = f.gate.requestStop()
            f.policy.stop()
            val lease = f.gate.acquireStop(stop)!!
            check(!f.gate.isOwner(f.gateToken) && !f.gate.isOwner(lease.token))
            f.gate.release(lease.token)
            f.gate.finishStop(stop)
            val newOwner = f.gate.acquire()!!
            check(f.gate.isOwner(newOwner))
            f.gate.release(f.gateToken) // Old finally cannot release the new token.
            check(f.gate.isOwner(newOwner))
            f.policy.start("new-profile", "new-feed")
            f.tunnel = "new-intent-TUN"
        }
        when (point) {
            "before" -> replaceIntent()
            "after-DOWN" -> f.afterDown = ::replaceIntent
            "during-UP" -> f.activateAction = { replaceIntent(); true }
        }
        val result = f.coordinator.run(change, f.effects(change))
        check(!result.switched && !result.restored && f.tunnel == "new-intent-TUN") { point }
        check("UP:primary" !in f.events && f.events.none { it.startsWith("DOWN:") }) { point }
        check(f.policy.status == "checking") // Old completion cannot rewrite new lifecycle state.
    }

    val f = RecoveryFixture()
    val change = f.ticket()
    f.afterDown = { f.gate.requestStop() } // Intent alone fences, even before policy.stop/queued Stop runs.
    val result = f.coordinator.run(change, f.effects(change))
    check(result.started && !result.switched && !result.restored && f.tunnel == null)
    check(f.events.last() == "DOWN")
}

private fun restorationRequiresLiveOriginalAuthorityAndLockdown() {
    for (lost in listOf("account", "original-profile", "lockdown", "service", "gate-owner")) {
        val f = RecoveryFixture()
        val change = f.ticket()
        f.afterDown = {
            f.now = change.deadlineElapsedMs + 1L
            when (lost) {
                "account" -> f.authorized = false
                "original-profile" -> f.originalAuthorized = false
                "lockdown" -> f.lockdown = false
                "service" -> f.serviceOwned = false
                "gate-owner" -> { f.gate.release(f.gateToken); f.gate.acquire() }
            }
        }
        f.activateAction = { error("backend failed") }
        val result = f.coordinator.run(change, f.effects(change))
        check(result.started && !result.switched && !result.restored) { lost }
        check("UP:primary" !in f.events && "DOWN:restore" !in f.events) { lost }
    }
}

fun main() {
    queueAndPreparationDelayCannotStartDestructiveWork()
    freshAndroidEvidenceIsRequiredImmediatelyBeforeDown()
    deferredTicketCannotAliasOrFinishTheNextDecision()
    compensationUsesOwnershipNotExpiredPathEvidence()
    startDeadlineDoesNotTearDownAValidReplacement()
    stopAndReplacementOwnersWinOverCompensationAndFinally()
    restorationRequiresLiveOriginalAuthorityAndLockdown()
    println("Production recovery coordinator: actual Android snapshots, queue TTL, ABA tickets, Stop and guarded compensation passed")
}
