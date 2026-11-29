package shop.pushok.flow

import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.Process
import android.os.IBinder
import android.os.SystemClock
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import java.io.ByteArrayInputStream
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Process-owned monitor: it retains no Activity and never reauthenticates or edits routes.
 * Switching is enabled only when Android already enforces VPN lockdown. The app never
 * enables that OS setting; excluded/direct applications may need a different policy.
 */
internal class ManagedWireGuardRecovery(
    context: Context,
    private val connection: TunnelConnectionSession,
    private val tunnel: Tunnel,
    private val backend: () -> GoBackend?,
    private val gate: ProfileOperationGate,
    private val timing: ManagedRecoveryTiming = ManagedRecoveryTiming(),
) {
    private val app = context.applicationContext
    private val store = SecureWireGuardStore(app)
    private val binding = FlowShopBindingStore(app)
    private val policy = ManagedFailoverPolicy(timing)
    private val networks = ManagedRecoveryNetwork(
        app.getSystemService(ConnectivityManager::class.java), SystemClock::elapsedRealtime)
    private val coordinator = ManagedRecoverySwitchCoordinator(policy, SystemClock::elapsedRealtime)
    private val timer = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "pushok-managed-wg-recovery").apply { isDaemon = true }
    }
    private val probePool = BoundedNetworkPool("pushok-managed-wg-probe")
    private var scheduled: ScheduledFuture<*>? = null
    @Volatile private var probeCall: BoundedNetworkCall<String>? = null
    @Volatile private var exclusions: Set<String> = emptySet()
    val status: String get() = policy.status

    @Synchronized fun start(profileId: String?, routeExclusions: Set<String>) {
        stop()
        if (profileId == null) return
        val metadata = store.metadata()
        val selected = (metadata["profiles"] as? List<*>)?.mapNotNull { it as? Map<*, *> }
            ?.firstOrNull { it["id"] == profileId } ?: return
        val subscriptionId = selected["subscriptionId"] as? String ?: return
        val subscription = store.subscriptionRecords().firstOrNull { it.id == subscriptionId } ?: return
        if (!SubscriptionFeed.isManaged(subscription.format)) return
        exclusions = routeExclusions.toSet()
        val token = policy.start(profileId, subscriptionId)
        // Warm the passive observation off the connection/UI path. A new physical set
        // then gets a settling period without delaying the existing UP acknowledgement.
        timer.execute { try { networks.capture { policy.current(token) } } catch (_: Exception) { } }
        scheduled = timer.scheduleWithFixedDelay({ check(token) },
            timing.firstProbeDelayMs, timing.probeIntervalMs, TimeUnit.MILLISECONDS)
    }

    @Synchronized fun stop() {
        policy.stop()
        scheduled?.cancel(false)
        scheduled = null
        probeCall?.cancel()
        probeCall = null
    }

    @Synchronized private fun stopCurrent(token: Long) {
        if (policy.current(token)) stop()
    }

    private fun guarded(service: FlowBrowserVpnService? = FlowBrowserVpnService.recoveryService()): Boolean =
        Build.VERSION.SDK_INT >= 29 && service != null && try {
        FlowBrowserVpnService.isRecoveryService(service) && service.isLockdownEnabled
    } catch (_: Exception) { false }

    private fun probe(token: Long, observation: ProfileOperationGate.Observation): String {
        val manager = app.getSystemService(ConnectivityManager::class.java)
        val network = manager.activeNetwork ?: return "unknown"
        fun stillOwned(): Boolean {
            val caps = manager.getNetworkCapabilities(network) ?: return false
            return policy.current(token) && gate.isObservationCurrent(observation) &&
                backend()?.getState(tunnel) == Tunnel.State.UP && manager.activeNetwork == network &&
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                (Build.VERSION.SDK_INT < 29 || caps.ownerUid == Process.myUid())
        }
        if (!stillOwned()) return "unknown"
        val call = probePool.newCall<String>(SystemClock.elapsedRealtime() + timing.probeTimeoutMs,
            SystemClock::elapsedRealtime)
        probeCall = call
        return try {
            call.run({ if (!policy.current(token)) throw SubscriptionFailure("SUBSCRIPTION_INTERRUPTED") }) {
                TunnelInternet.check(app, ::stillOwned)
            }
        } catch (error: BoundedNetworkFailure) {
            // A blackholed VPN resolver can ignore interruption. Count its deadline only
            // while this exact owned VPN still exists. check() also requires the same
            // validated physical-set generation on both sides of this bounded probe.
            if (error.kind == BoundedNetworkFailure.Kind.TIMEOUT && stillOwned()) "timeout" else "unknown"
        } catch (_: Exception) { "unknown" }
        finally { call.cancel(); if (probeCall === call) probeCall = null }
    }

    private fun check(token: Long) {
        try {
            val observation = gate.captureObservation() ?: return
            fun current() = policy.current(token) && gate.isObservationCurrent(observation)
            if (!current()) return
            if (backend()?.getState(tunnel) != Tunnel.State.UP) { stopCurrent(token); return }
            val metadata = store.metadata()
            val profileId = metadata["activeProfileId"] as? String ?: return
            val profiles = (metadata["profiles"] as? List<*>)?.mapNotNull { it as? Map<*, *> } ?: return
            val selected = profiles.firstOrNull { it["id"] == profileId } ?: return
            val subscriptionId = selected["subscriptionId"] as? String ?: return
            val source = store.subscriptionRecords().firstOrNull { it.id == subscriptionId } ?: return
            if (!SubscriptionFeed.isManaged(source.format)) return
            val now = System.currentTimeMillis()
            val valid = source.state == "active" && (source.expiresAt ?: 0L) > now
            val authorized = if (!valid) true else try {
                val raw = store.load(profileId) ?: throw IllegalStateException()
                binding.requireConnectionAllowed(raw, profileId, store, FlowAccountCoordinator.get(app))
                true
            } catch (_: Exception) { false }
            val before = networks.capture(::current) ?: return
            // Keepalives, handshakes and counter growth cannot prove Internet access.
            val response = if (valid && authorized && before.available &&
                before.observedElapsedMs - before.stableSinceElapsedMs >= timing.networkSettlingMs)
                probe(token, observation) else "unknown"
            val after = networks.capture(::current) ?: return
            val sameNetwork = before.sameAvailableSet(after)
            val next = policy.observe(token, ManagedFailoverPolicy.Sample(profileId, subscriptionId,
                profiles.filter { it["subscriptionId"] == subscriptionId }.mapNotNull { it["id"] as? String },
                if (valid) source.expiresAt!! else 0L, System.currentTimeMillis(), SystemClock.elapsedRealtime(),
                authorized, after.available, if (sameNetwork) response else "unknown", guarded(),
                after.generation, after.stableSinceElapsedMs)) ?: return
            try { connection.io.execute { switch(next) } } catch (_: Exception) { policy.defer(next) }
        } catch (_: Exception) {
            // Unknown local/storage/network state never authorizes changing the current TUN.
        }
    }

    private fun config(profileId: String, subscriptionId: String): Pair<String, Config> {
        val metadata = store.metadata()
        val profile = (metadata["profiles"] as? List<*>)?.mapNotNull { it as? Map<*, *> }
            ?.firstOrNull { it["id"] == profileId && it["subscriptionId"] == subscriptionId }
            ?: throw ProfileCatalogFailure("PROFILE_CHANGED")
        val id = profile["id"] as String
        val raw = store.load(id) ?: throw ProfileCatalogFailure("PROFILE_NOT_FOUND")
        binding.requireConnectionAllowed(raw, id, store, FlowAccountCoordinator.get(app))
        RouteAppAvailability.requireForConnection(exclusions) { packageName ->
            try {
                @Suppress("DEPRECATION")
                app.packageManager.getApplicationInfo(packageName, 0)
                true
            } catch (_: PackageManager.NameNotFoundException) { false }
        }
        val clean = WireGuardRouting.prepare(raw, exclusions)
        return raw to Config.parse(ByteArrayInputStream(clean.toByteArray(Charsets.UTF_8)))
    }

    private fun boundLease(subscriptionId: String): FlowShopSessionLease? {
        val bound = binding.binding() ?: return null
        val source = store.subscriptionRecords().firstOrNull { it.id == subscriptionId }
            ?: throw ProfileCatalogFailure("PROFILE_CHANGED")
        if (FlowShopBindingStore.fingerprint(source.url) != bound.urlHash) return null
        val lease = FlowAccountCoordinator.get(app).shopLease()
            ?: throw FlowShopFailure("SHOP_LOGIN_REQUIRED")
        if (!lease.accountId.equals(bound.accountId, ignoreCase = true))
            throw FlowShopFailure("SHOP_ACCOUNT_CHANGED")
        return lease
    }

    private fun switch(change: ManagedFailoverPolicy.Switch) {
        if (policy.discardIfInactive(change)) return
        val token = gate.acquire()
        if (token == null) { policy.defer(change); return }
        val intent = gate.captureIntent()
        if (intent == null) { policy.defer(change); gate.release(token); return }
        val updates = UpdateCoordinator.get(app)
        var outcome: ManagedRecoverySwitchCoordinator.Outcome? = null
        var lease: FlowShopSessionLease? = null
        var candidate: Pair<String, Config>? = null
        var targetActivationAttempted = false
        val heldBackend = backend()
        val heldService = FlowBrowserVpnService.recoveryService()
        // BrowserRoutingContext redirects normal GoBackend starts to this subclass.
        // Holding the base service instead would create a second, unrelated instance.
        val serviceIntent = Intent(app, FlowBrowserVpnService::class.java)
        val serviceHold = ManagedServiceHold()
        val serviceConnection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) = serviceHold.connected()
            override fun onServiceDisconnected(name: ComponentName) = serviceHold.disconnected()
            override fun onBindingDied(name: ComponentName) = serviceHold.disconnected()
            override fun onNullBinding(name: ComponentName) = serviceHold.disconnected()
        }
        var bindRequested = false
        fun operationCurrent(): Boolean = gate.isOwner(token) && gate.isCurrentIntent(intent) &&
            backend() === heldBackend && heldService != null &&
            FlowBrowserVpnService.isRecoveryService(heldService)
        fun requireOwned() {
            if (!policy.owns(change) || !operationCurrent() || !serviceHold.ready)
                throw SubscriptionFailure("SUBSCRIPTION_INTERRUPTED")
        }
        fun occupied(): Boolean = heldBackend?.getState(tunnel) == Tunnel.State.UP
        fun down(): Boolean {
            heldBackend?.setState(tunnel, Tunnel.State.DOWN, null)
            return occupied()
        }
        fun requireAuthority(profileId: String, raw: String) {
            requireOwned()
            if (!guarded(heldService)) throw IllegalStateException()
            store.validateActive(profileId, raw)
            val account = FlowAccountCoordinator.get(app)
            lease?.let(account::requireShopLease)
            binding.requireConnectionAllowed(raw, profileId, store, account)
            requireOwned()
        }
        fun activate(profileId: String, candidate: Pair<String, Config>): Boolean =
            ManagedActivation.connect(validate = { requireAuthority(profileId, candidate.first) }, activate = {
                // DOWN calls VpnService.stopSelf(). Our acknowledged binding keeps the
                // same service alive; restart its started lifetime before releasing it.
                if (app.startService(serviceIntent) == null) throw IllegalStateException()
                requireAuthority(profileId, candidate.first)
                FlowBrowserVpnService.beginTunnelBuild()
                heldBackend?.setState(tunnel, Tunnel.State.UP, candidate.second) == Tunnel.State.UP
            }, deactivate = {
                // An explicit Stop owns its queued teardown. An old activation/finally
                // cannot tear down another intent, gate owner or service's tunnel.
                if (policy.owns(change) && operationCurrent() && serviceHold.ready)
                    connection.disconnect(::occupied, ::down)
            })
        try {
            outcome = coordinator.run(change, object : ManagedRecoverySwitchCoordinator.Effects {
                override fun isCurrent(): Boolean = operationCurrent() &&
                    (!bindRequested || serviceHold.ready)

                override fun prepare(): Boolean {
                    if (!updates.beginConnection(token) || !guarded(heldService) || !occupied()) return false
                    if (store.metadata()["activeProfileId"] != change.fromProfileId) return false
                    lease = boundLease(change.subscriptionId)
                    candidate = config(change.toProfileId, change.subscriptionId)
                    // A bound started service survives stopSelf until its clients unbind.
                    bindRequested = true
                    return app.bindService(Intent(serviceIntent).setAction(VpnService.SERVICE_INTERFACE),
                        serviceConnection, Context.BIND_AUTO_CREATE) && serviceHold.awaitReady({
                            policy.owns(change) && operationCurrent()
                        })
                }

                override fun requireStartAuthority() {
                    val prepared = candidate ?: throw IllegalStateException()
                    val original = store.load(change.fromProfileId) ?: throw IllegalStateException()
                    requireAuthority(change.fromProfileId, original)
                    if (store.load(change.toProfileId) != prepared.first) throw ProfileCatalogFailure("PROFILE_CHANGED")
                    binding.requireConnectionAllowed(prepared.first, change.toProfileId,
                        store, FlowAccountCoordinator.get(app))
                    requireOwned()
                    if (!occupied()) throw IllegalStateException()
                }

                override fun observeNetworkGeneration(): Long? = networks.capture {
                    policy.owns(change) && operationCurrent() && serviceHold.ready
                }?.takeIf { it.available }?.generation

                override fun requireStartGuard() {
                    requireOwned()
                    if (!guarded(heldService)) throw IllegalStateException()
                    val now = System.currentTimeMillis()
                    if (now <= 0 || now >= change.subscriptionExpiresAtMs)
                        throw ProfileCatalogFailure("SUBSCRIPTION_EXPIRED")
                    lease?.let(FlowAccountCoordinator.get(app)::requireShopLease)
                    requireOwned()
                }

                override fun disconnect() {
                    // Local ownership checks only: the coordinator just revalidated the
                    // exact ticket, monotonic deadline and newly observed physical set.
                    requireOwned()
                    connection.disconnect(::occupied, ::down)
                }

                override fun activateTarget(): Boolean {
                    requireOwned()
                    val prepared = candidate ?: throw IllegalStateException()
                    if (occupied()) throw IllegalStateException()
                    store.select(change.toProfileId)
                    targetActivationAttempted = true
                    return connection.connect(::occupied) { activate(change.toProfileId, prepared) }
                }

                override fun restoreOriginal(): Boolean {
                    // Prepare/authorize the ORIGINAL before any additional destructive
                    // effect. Its restoration intentionally does not require old path/TTL.
                    requireOwned()
                    if (!guarded(heldService)) throw IllegalStateException()
                    val previous = config(change.fromProfileId, change.subscriptionId)
                    lease?.let(FlowAccountCoordinator.get(app)::requireShopLease)
                    requireOwned()
                    if (!targetActivationAttempted && occupied() &&
                        store.metadata()["activeProfileId"] == change.fromProfileId) {
                        requireAuthority(change.fromProfileId, previous.first)
                        return true // A failed first DOWN left the original TUN intact.
                    }
                    if (occupied()) {
                        requireOwned()
                        if (!guarded(heldService)) throw IllegalStateException()
                        connection.disconnect(::occupied, ::down)
                    }
                    requireOwned()
                    store.select(change.fromProfileId)
                    return connection.connect(::occupied) { activate(change.fromProfileId, previous) }
                }
            })
        } finally {
            val upOrUnknown = try { occupied() } catch (_: Exception) { true }
            if (outcome?.started == true && !upOrUnknown && policy.current(change.generation) && operationCurrent()) {
                try { app.stopService(serviceIntent) } catch (_: Exception) { }
            }
            serviceHold.disconnected()
            if (bindRequested) try { app.unbindService(serviceConnection) } catch (_: Exception) { }
            if (gate.isOwner(token)) updates.observeTunnel(upOrUnknown)
            updates.endConnection(token)
            gate.release(token)
            try { FlowWidget.render(app, if (upOrUnknown) "wireguard" else "disconnected") } catch (_: Exception) { }
        }
    }
}
