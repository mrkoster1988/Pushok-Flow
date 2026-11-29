package shop.pushok.flow

/**
 * The actual recovery effect order, shared by Android and deterministic backend tests.
 * Runs on the connection IO queue while holding its original operation-gate token.
 * A decision may START only with fresh evidence. Once it has issued DOWN, its right
 * to restore the original profile depends on live ownership/authority, not that old
 * evidence. This distinction prevents both stale disconnects and stranded recovery.
 */
internal class ManagedRecoverySwitchCoordinator(
    private val policy: ManagedFailoverPolicy,
    private val elapsedMs: () -> Long,
) {
    interface Effects {
        /** No tunnel/profile mutation: parse the candidate and acknowledge a service hold. */
        fun prepare(): Boolean

        /** Exact gate token, user intent and held service, without relying on ticket age. */
        fun isCurrent(): Boolean

        /** Recheck selected original, account lease, candidate authority and VPN lockdown. */
        fun requireStartAuthority()

        /** A new passive Android snapshot, never the claimed selected VPN underlay. */
        fun observeNetworkGeneration(): Long?

        /** Final short check after network Binder reads: intent, lockdown and lease, no parsing/binding. */
        fun requireStartGuard()

        /** Only the coordinator's first DOWN; any partial backend failure counts as started. */
        fun disconnect()

        /** Both activation methods must validate live authority before and after backend UP. */
        fun activateTarget(): Boolean
        fun restoreOriginal(): Boolean
    }

    class Outcome(val started: Boolean, val switched: Boolean, val restored: Boolean)

    fun run(change: ManagedFailoverPolicy.Switch, effects: Effects): Outcome {
        var started = false
        var switched = false
        var restored = false
        fun current(): Boolean = policy.owns(change) && try { effects.isCurrent() }
            catch (_: Exception) { false }
        try {
            // A decision delayed on the shared IO queue must not even bind a service.
            if (!current() || !policy.canStart(change, elapsedMs(), change.networkGeneration))
                return Outcome(false, false, false)
            if (!effects.prepare() || !current()) return Outcome(false, false, false)
            effects.requireStartAuthority()
            val network = effects.observeNetworkGeneration() ?: return Outcome(false, false, false)
            // Binder reads can take time. No parsing/binding/storage after the physical
            // snapshot: only current intent, OS lockdown and in-memory lease/deadlines.
            effects.requireStartGuard()
            if (!current() || !policy.begin(change, elapsedMs(), network))
                return Outcome(false, false, false)
            // No storage, parsing, service binding or network reads between begin and DOWN.
            started = true
            effects.disconnect()
            if (!current()) throw IllegalStateException()
            if (!effects.activateTarget() || !current()) throw IllegalStateException()
            switched = true
        } catch (_: Exception) {
            // Never infer compensation authority from fresh path evidence or a live TUN.
            // Stop/replacement ownership wins, even when Android's last UP was ours.
            if (started && current()) try {
                restored = effects.restoreOriginal() && current()
            } catch (_: Exception) { }
        } finally {
            // Exact ticket identity means an old finally cannot finish/defer a later attempt.
            if (started) policy.complete(change, switched) else policy.defer(change)
        }
        return Outcome(started, switched, restored)
    }
}
