package shop.pushok.flow

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Local cache is a bounded lease, never an extension of the account's entitlement. */
object ManagedConnectionPolicy {
    const val CONNECT_REFRESH_TIMEOUT_MS = 5_000L

    fun canUseCached(errorCode: String, state: String, expiresAtMs: Long?, nowMs: Long): Boolean =
        errorCode in setOf("SUBSCRIPTION_NETWORK_ERROR", "SUBSCRIPTION_TIMEOUT") &&
            state == "active" && expiresAtMs != null && nowMs > 0 && nowMs < expiresAtMs
}

/** Fence a blocking backend UP with the original authority/intent on both sides. */
internal object ManagedActivation {
    fun connect(validate: () -> Unit, activate: () -> Boolean, deactivate: () -> Unit): Boolean {
        validate()
        val connected = try {
            activate()
        } catch (error: Exception) {
            // A failed backend may have produced a TUN before returning or throwing.
            // Loss of the original authority/intent always requests teardown.
            try { validate() } catch (_: Exception) {
                try { deactivate() } catch (_: Exception) { }
            }
            throw error
        }
        try { validate() } catch (error: Exception) {
            try { deactivate() } catch (_: Exception) { }
            throw error
        }
        return connected
    }
}

/** Bounded, cancel-aware acknowledgement of the public Android service binding. */
internal class ManagedServiceHold {
    private val signal = CountDownLatch(1)
    private var lost = false
    @Volatile var ready = false
        private set

    @Synchronized fun connected() {
        if (!lost) ready = true
        signal.countDown()
    }

    @Synchronized fun disconnected() {
        lost = true
        ready = false
        signal.countDown()
    }

    fun awaitReady(current: () -> Boolean, timeoutMs: Long = 2_000L): Boolean {
        require(timeoutMs in 1..2_000L)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (current()) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) return false
            if (signal.await(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(50)), TimeUnit.NANOSECONDS)) {
                return current() && ready
            }
        }
        return false
    }
}

/** Only the service whose builder actually supplied this UP may authorize recovery. */
internal class ManagedServiceIdentity<T : Any> {
    private var service: T? = null
    @Synchronized fun beginBuild() { service = null }
    @Synchronized fun builtBy(instance: T) { service = instance }
    @Synchronized fun destroyed(instance: T) { if (service === instance) service = null }
    @Synchronized fun current(): T? = service
    @Synchronized fun matches(instance: T): Boolean = service === instance
}

/** Immutable local limits, shared by the sampler and its decision policy. Never remote input. */
class ManagedRecoveryTiming(
    val firstProbeDelayMs: Long = 20_000L,
    val probeIntervalMs: Long = 30_000L,
    val probeTimeoutMs: Long = 8_000L,
    val failuresRequired: Int = 2,
    val sampleSpacingMs: Long = 5_000L,
    val switchCooldownMs: Long = 60_000L,
    val decisionTtlMs: Long = 15_000L,
    val networkSettlingMs: Long = 5_000L,
) {
    init {
        require(firstProbeDelayMs in 5_000L..120_000L)
        require(probeIntervalMs in 5_000L..300_000L)
        require(probeTimeoutMs in 1_000L..30_000L && probeTimeoutMs < probeIntervalMs)
        require(failuresRequired in 2..8)
        require(sampleSpacingMs in 1_000L..60_000L && sampleSpacingMs <= probeIntervalMs)
        require(switchCooldownMs in 30_000L..600_000L)
        require(decisionTtlMs in 1_000L..60_000L && decisionTtlMs <= switchCooldownMs)
        require(networkSettlingMs in 1_000L..30_000L && networkSettlingMs <= firstProbeDelayMs)
    }
}

/**
 * Failover decisions contain local IDs and fixed states only. Configurations, URLs and
 * account tokens stay in the encrypted store/native adapter. No fallback leaves the
 * originating subscription, and one user connection intent tries each node at most once.
 *
 * The connection generation owns the whole operation. The separately observed physical
 * network generation only fences evidence: changing networks must not revoke the right
 * to compensate for this operation's own DOWN or renew its candidate/cooldown budget.
 */
class ManagedFailoverPolicy(private val timing: ManagedRecoveryTiming = ManagedRecoveryTiming()) {
    class Sample(
        val profileId: String,
        val subscriptionId: String,
        val candidates: List<String>,
        val expiresAtMs: Long,
        val nowMs: Long,
        val elapsedMs: Long,
        val authorized: Boolean,
        val physicalNetwork: Boolean,
        val probe: String,
        val guarded: Boolean,
        val networkGeneration: Long,
        val networkStableSinceMs: Long,
    )

    class Switch internal constructor(
        val generation: Long,
        val fromProfileId: String,
        val toProfileId: String,
        val subscriptionId: String,
        internal val networkGeneration: Long,
        internal val subscriptionExpiresAtMs: Long,
        internal val issuedElapsedMs: Long,
        internal val deadlineElapsedMs: Long,
    ) {
        // Object identity is the one-shot ticket. No raw profile IDs enter diagnostics.
        override fun toString(): String = "ManagedRecoverySwitch"
    }

    private var generation = 0L
    private var profileId: String? = null
    private var subscriptionId: String? = null
    private val attempted = linkedSetOf<String>()
    private var failures = 0
    private var lastSampleMs: Long? = null
    private var lastSwitchMs: Long? = null
    private var networkGeneration: Long? = null
    private var activeChange: Switch? = null
    private var started = false
    private var startRevoked = false
    @Volatile var status: String = "idle"
        private set

    @Synchronized fun start(profile: String, subscription: String): Long {
        generation++
        profileId = profile
        subscriptionId = subscription
        attempted.clear()
        attempted.add(profile)
        failures = 0
        lastSampleMs = null
        lastSwitchMs = null
        networkGeneration = null
        activeChange = null
        started = false
        startRevoked = false
        status = "checking"
        return generation
    }

    @Synchronized fun stop() {
        generation++
        profileId = null
        subscriptionId = null
        attempted.clear()
        failures = 0
        lastSampleMs = null
        lastSwitchMs = null
        networkGeneration = null
        activeChange = null
        started = false
        startRevoked = false
        status = "idle"
    }

    @Synchronized fun current(token: Long): Boolean =
        token == generation && profileId != null && subscriptionId != null

    @Synchronized fun observe(token: Long, sample: Sample): Switch? {
        if (!current(token)) return null
        if (sample.profileId != profileId || sample.subscriptionId != subscriptionId) {
            // A manual choice, account replacement or later connection owns the new state.
            stop()
            return null
        }
        if (networkGeneration != sample.networkGeneration) {
            networkGeneration = sample.networkGeneration
            failures = 0
            lastSampleMs = null
        }
        // Keep at most one queued decision, including an expired one waiting for IO.
        // It will be explicitly deferred by that queued operation, not revived by a
        // later decision with the same from/to IDs (the ABA case).
        if (activeChange != null) {
            if (!started) {
                val invalid = !sample.authorized || sample.nowMs <= 0 ||
                    sample.expiresAtMs <= sample.nowMs || !sample.physicalNetwork ||
                    sample.probe !in setOf("dns", "https", "timeout") ||
                    !canStart(activeChange!!, sample.elapsedMs, sample.networkGeneration)
                if (invalid) {
                    // Keep its queue slot until drain, but immediately return the unused
                    // reserve. Fresh healthy/neutral/unknown evidence cannot authorize an
                    // old pending DOWN; it must never revoke compensation after begin.
                    startRevoked = true
                    attempted.remove(activeChange!!.toProfileId)
                    failures = 0
                    lastSampleMs = sample.elapsedMs
                }
                status = when {
                    !sample.authorized -> "authorization_required"
                    sample.nowMs <= 0 || sample.expiresAtMs <= sample.nowMs -> "subscription_expired"
                    !sample.physicalNetwork -> "waiting_network"
                    sample.probe == "ok" -> "ready"
                    sample.probe == "service" -> "probe_unavailable"
                    startRevoked -> "checking"
                    else -> "switching"
                }
            }
            return null
        }
        if (!sample.authorized) {
            failures = 0
            status = "authorization_required"
            return null
        }
        if (sample.nowMs <= 0 || sample.expiresAtMs <= sample.nowMs) {
            failures = 0
            status = "subscription_expired"
            return null
        }
        if (!sample.physicalNetwork) {
            failures = 0
            lastSampleMs = null
            status = "waiting_network"
            return null
        }
        if (sample.probe == "ok") {
            failures = 0
            status = "ready"
            lastSampleMs = sample.elapsedMs
            return null
        }
        if (sample.probe == "service") {
            // The HTTPS checker answered but did not provide its expected result.
            // A busy/unavailable checker must not consume reserves or rebuild the TUN.
            failures = 0
            status = "probe_unavailable"
            lastSampleMs = sample.elapsedMs
            return null
        }
        if (sample.probe !in setOf("dns", "https", "timeout")) {
            // A failed status read or an unrelated/default network is not a dead WG peer.
            failures = 0
            status = "checking"
            return null
        }
        if (sample.networkGeneration <= 0 || sample.networkStableSinceMs < 0 ||
            sample.elapsedMs < sample.networkStableSinceMs ||
            sample.elapsedMs - sample.networkStableSinceMs < timing.networkSettlingMs) {
            failures = 0
            lastSampleMs = null
            status = "checking"
            return null
        }
        val previous = lastSampleMs
        if (previous != null && (sample.elapsedMs < previous ||
            sample.elapsedMs - previous < timing.sampleSpacingMs)) return null
        lastSampleMs = sample.elapsedMs
        failures = minOf(failures + 1, timing.failuresRequired)
        status = "checking"
        if (failures < timing.failuresRequired) return null
        if (lastSwitchMs?.let { sample.elapsedMs < it ||
                sample.elapsedMs - it < timing.switchCooldownMs } == true) return null
        val next = sample.candidates.distinct().firstOrNull { it != profileId && it !in attempted }
        if (next == null) {
            status = "exhausted"
            return null
        }
        if (!sample.guarded) {
            // GoBackend rebuilds the TUN. Never create a direct-traffic gap automatically.
            status = "guard_required"
            return null
        }
        if (sample.elapsedMs > Long.MAX_VALUE - timing.decisionTtlMs) return null
        attempted.add(next)
        failures = 0
        status = "switching"
        return Switch(generation, sample.profileId, next, sample.subscriptionId,
            sample.networkGeneration, sample.expiresAtMs, sample.elapsedMs, sample.elapsedMs + timing.decisionTtlMs)
            .also { activeChange = it; started = false; startRevoked = false }
    }

    /** Ownership survives evidence expiry after our own DOWN, but never Stop/new intent. */
    @Synchronized fun owns(change: Switch): Boolean =
        activeChange === change && !startRevoked && current(change.generation) &&
            profileId == change.fromProfileId && subscriptionId == change.subscriptionId

    /** Shared queue entry: a revoked pending ticket still needs its exact slot drained. */
    @Synchronized fun discardIfInactive(change: Switch): Boolean {
        if (owns(change)) return false
        defer(change)
        return true
    }

    @Synchronized fun canStart(change: Switch, elapsedMs: Long, observedNetworkGeneration: Long): Boolean =
        owns(change) && !started && elapsedMs >= change.issuedElapsedMs &&
            elapsedMs < change.deadlineElapsedMs && observedNetworkGeneration > 0 &&
            observedNetworkGeneration == change.networkGeneration &&
            networkGeneration == change.networkGeneration

    /** Called exactly once, immediately before the coordinator's first destructive effect. */
    @Synchronized fun begin(change: Switch, elapsedMs: Long, observedNetworkGeneration: Long): Boolean {
        if (!canStart(change, elapsedMs, observedNetworkGeneration)) return false
        started = true
        lastSwitchMs = elapsedMs
        status = "switching"
        return true
    }

    /** Local contention/preflight refusal did not attempt this node or consume its cooldown. */
    @Synchronized fun defer(change: Switch) {
        // A revoked pending ticket still owns its queue slot, never the tunnel. Its late
        // drain must release only that exact slot, preserving a fresher public diagnosis.
        if (activeChange !== change || !current(change.generation) || started) return
        attempted.remove(change.toProfileId)
        activeChange = null
        failures = 0
        if (!startRevoked) status = "checking"
        startRevoked = false
    }

    @Synchronized fun complete(change: Switch, success: Boolean) {
        if (!owns(change) || !started) return
        if (success) profileId = change.toProfileId
        activeChange = null
        started = false
        startRevoked = false
        status = if (success) "checking" else "unavailable"
    }
}
