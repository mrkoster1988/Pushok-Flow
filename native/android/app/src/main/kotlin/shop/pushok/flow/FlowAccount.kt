package shop.pushok.flow

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Native-only account authority. No Activity owns credentials, network state or encrypted records. */
internal class FlowAccountCoordinator private constructor(context: Context) {
    companion object {
        @Volatile private var instance: FlowAccountCoordinator? = null
        fun get(context: Context): FlowAccountCoordinator = instance ?: synchronized(this) {
            instance ?: FlowAccountCoordinator(context.applicationContext).also { instance = it }
        }
    }
    private data class Active(val owner: Any, val epoch: Long, val call: FlowAccountCall)
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val foreground = mutableSetOf<Any>()
    private val manager = FlowAccountSessionManager(FlowAccountStore(context))
    private var epoch = 0L
    private var busy = false
    private var error: String? = null
    private var active: Active? = null

    fun setForeground(owner: Any, value: Boolean) {
        val cancel = synchronized(lock) {
            if (value) foreground.add(owner) else foreground.remove(owner)
            active?.takeIf { !value && it.owner === owner }?.call
        }
        cancel?.cancel()
    }
    fun metadata(override: String? = null): Map<String, Any?> = synchronized(lock) {
        manager.record.metadata(System.currentTimeMillis(), busy, override ?: error) +
            ("recoveryAvailable" to manager.recoveryAvailable)
    }
    /** Snapshot never crosses Flutter channel; session owners are checked again before each write. */
    internal fun shopLease(): FlowShopSessionLease? = synchronized(lock) {
        val session = manager.record.session ?: return@synchronized null
        val account = session.profile ?: return@synchronized null
        val current = System.currentTimeMillis()
        if (manager.recoveryAvailable || busy || session.expiresAt <= current) return@synchronized null
        FlowShopSessionLease(account.id, session.accessToken, epoch, session.expiresAt)
    }

    internal fun requireShopLease(lease: FlowShopSessionLease) = synchronized(lock) {
        val current = manager.record.session
        if (manager.recoveryAvailable || busy || lease.epoch != epoch ||
            current == null || current.accessToken != lease.token ||
            current.profile?.id != lease.accountId ||
            current.expiresAt != lease.expiresAt || current.expiresAt <= System.currentTimeMillis()) {
            throw FlowShopFailure("SHOP_ACCOUNT_CHANGED")
        }
    }

    fun status(callback: (Map<String, Any?>) -> Unit) {
        io.execute {
            val selectedEpoch = synchronized(lock) { epoch }
            try {
                val commit = transaction(selectedEpoch)
                manager.load(commit)
                manager.expire(commit)
            } catch (failure: FlowAccountFailure) {
                synchronized(lock) { if (epoch == selectedEpoch) error = failure.code.takeUnless { it == "FLOW_INTERRUPTED" } }
            } catch (_: Exception) { synchronized(lock) { if (epoch == selectedEpoch) error = "FLOW_STORE_UNAVAILABLE" } }
            main.post { callback(metadata()) }
        }
    }
    private fun transaction(selectedEpoch: Long, owner: Any? = null): (() -> Unit) -> Unit = { change ->
        synchronized(lock) {
            if (epoch != selectedEpoch || (owner != null && owner !in foreground)) throw FlowAccountFailure("FLOW_INTERRUPTED")
            change()
        }
    }
    fun perform(owner: Any, command: String, cancelUserCode: String? = null,
        callback: (Map<String, Any?>) -> Unit) {
        val supersede = command in setOf("beginLogin", "cancelLogin", "logout", "recoverLocalAccount")
        val selected: Pair<Long, FlowAccountCall?> = synchronized(lock) {
            // Refuse before advancing the epoch or cancelling a healthy operation. This also
            // protects a new begin/poll whose result has not reached the old recovery dialog yet.
            if (command == "recoverLocalAccount" && !manager.recoveryAvailable) {
                main.post { callback(metadata("FLOW_RECOVERY_NOT_REQUIRED")) }
                return
            }
            if (busy && !supersede) { main.post { callback(metadata("FLOW_BUSY")) }; return }
            epoch += 1
            busy = true
            error = null
            epoch to active?.call
        }
        selected.second?.cancel()
        val selectedEpoch = selected.first
        io.execute {
            val call = FlowAccountCall { synchronized(lock) { epoch == selectedEpoch && owner in foreground } }
            try {
                synchronized(lock) {
                    if (epoch != selectedEpoch) throw FlowAccountFailure("FLOW_INTERRUPTED")
                    active = Active(owner, selectedEpoch, call)
                }
                // An explicit local clear/recovery survives immediately leaving the Activity.
                val commit = transaction(selectedEpoch, owner.takeUnless {
                    command in setOf("cancelLogin", "logout", "recoverLocalAccount")
                })
                manager.execute(command, FlowAccountClient(call), commit, cancelUserCode)
            } catch (failure: FlowAccountFailure) {
                synchronized(lock) {
                    // A qualified cancel mismatch is a refused clear, not a
                    // successful sign-out; return the current record with that error.
                    if (epoch == selectedEpoch) error = failure.code.takeUnless {
                        it == "FLOW_INTERRUPTED" && command != "cancelLogin"
                    }
                }
            } catch (_: Exception) {
                synchronized(lock) { if (epoch == selectedEpoch) error = "FLOW_NETWORK_ERROR" }
            } finally {
                synchronized(lock) {
                    if (active?.epoch == selectedEpoch) active = null
                    if (epoch == selectedEpoch) busy = false
                }
            }
            main.post {
                val current = synchronized(lock) { epoch == selectedEpoch }
                callback(metadata(if (current) null else "FLOW_INTERRUPTED"))
            }
        }
    }
}

/** Native-only account snapshot. Never pass this to UI, logs or exception messages. */
internal class FlowShopSessionLease(
    val accountId: String, val token: String, val epoch: Long, val expiresAt: Long,
) {
    override fun toString() = "FlowShopSessionLease(redacted)"
}

/** The channel exposes only validated metadata and fixed public-code handoffs. */
class FlowAccount(private val activity: Activity) {
    private val coordinator = FlowAccountCoordinator.get(activity.applicationContext)
    private val disposed = AtomicBoolean(false)
    private val results = mutableSetOf<MethodChannel.Result>()
    private var channel: MethodChannel? = null

    init { coordinator.setForeground(this, true) }
    fun register(messenger: BinaryMessenger) {
        check(!disposed.get())
        channel?.setMethodCallHandler(null)
        channel = MethodChannel(messenger, "shop.pushok.flow/account").also { value ->
            value.setMethodCallHandler { call, result ->
                val input = try {
                    if (call.method in setOf("cancelLogin", "openConfirmation")) {
                        val arguments = call.arguments as? Map<*, *> ?: throw FlowAccountFailure("FLOW_PROTOCOL_UNSUPPORTED")
                        if (arguments.keys != setOf("userCode")) throw FlowAccountFailure("FLOW_PROTOCOL_UNSUPPORTED")
                        FlowAccountPolicy.requireUserCode(arguments["userCode"] as? String
                            ?: throw FlowAccountFailure("FLOW_PROTOCOL_UNSUPPORTED"))
                    } else if (call.method in setOf("sendLoginCode", "confirmLoginCode")) {
                        val key = if (call.method == "sendLoginCode") "account" else "code"
                        val arguments = call.arguments as? Map<*, *> ?: throw FlowAccountFailure("FLOW_PROTOCOL_UNSUPPORTED")
                        if (arguments.keys != setOf(key)) throw FlowAccountFailure("FLOW_PROTOCOL_UNSUPPORTED")
                        arguments[key] as? String ?: throw FlowAccountFailure("FLOW_PROTOCOL_UNSUPPORTED")
                    } else {
                        if (call.arguments != null) throw FlowAccountFailure("FLOW_PROTOCOL_UNSUPPORTED")
                        null
                    }
                } catch (_: FlowAccountFailure) {
                    result.error("FLOW_PROTOCOL_UNSUPPORTED", "Неизвестные параметры входа", null)
                    return@setMethodCallHandler
                }
                when (call.method) {
                    "openConfirmation" -> {
                        try {
                            openConfirmation(input ?: throw FlowAccountFailure("FLOW_PROTOCOL_UNSUPPORTED"))
                            result.success(null)
                        } catch (_: Exception) {
                            result.error("FLOW_OPEN_FAILED", "Не удалось открыть Telegram или кабинет", null)
                        }
                    }
                    "status" -> request(result) { done -> coordinator.status(done) }
                    "beginLogin", "sendLoginCode", "confirmLoginCode", "pollLogin", "cancelLogin", "refresh", "logout", "recoverLocalAccount" -> {
                        request(result) { done ->
                            coordinator.perform(this, call.method, input, done)
                        }
                    }
                    else -> result.notImplemented()
                }
            }
        }
    }
    private fun openConfirmation(userCode: String) {
        val telegram = Intent(Intent.ACTION_VIEW, Uri.parse(FlowAccountPolicy.telegram(userCode)))
        try {
            activity.startActivity(telegram)
            return
        } catch (_: Exception) {
            // Telegram may be missing or reject the deep link. Use only the fixed
            // first-party cabinet URL with this validated, non-secret public code.
        }
        activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(FlowAccountPolicy.browser(userCode))))
    }

    fun setForeground(value: Boolean) {
        val active = value && !disposed.get()
        coordinator.setForeground(this, active)
    }
    fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        setForeground(false)
        channel?.setMethodCallHandler(null)
        channel = null
        val pending = results.toList()
        results.clear()
        pending.forEach { it.success(coordinator.metadata("FLOW_INTERRUPTED")) }
    }
    private fun request(result: MethodChannel.Result, launch: ((Map<String, Any?>) -> Unit) -> Unit) {
        if (disposed.get()) { result.success(coordinator.metadata("FLOW_INTERRUPTED")); return }
        results.add(result)
        launch { status ->
            if (results.remove(result) && !disposed.get()) result.success(status)
        }
    }
}
