package shop.pushok.flow

import android.app.Activity
import android.os.Handler
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.FutureTask

private const val OLD_CODE = "2345ABCDEFGH"
private const val NEW_CODE = "6789ABCDEFGH"
private val fixtureDevice = "pfd_" + "a".repeat(43)
private val fixtureToken = "pfa_" + "b".repeat(64)

private fun pending(code: String = OLD_CODE, expires: Long = System.currentTimeMillis() + 300_000L) =
    FlowAccountRecord(pending = FlowAccountPending(fixtureDevice, code, expires,
        System.currentTimeMillis() + 5000L, 5))

private class BridgeReply : MethodChannel.Result {
    var completions = 0
    var value: Any? = null
    var errorCode: String? = null
    override fun success(value: Any?) { check(++completions == 1); this.value = value }
    override fun error(code: String, message: String?, details: Any?) {
        check(++completions == 1); errorCode = code; check(details == null)
    }
    override fun notImplemented() = error("Unexpected method")
    fun metadata() = value as Map<*, *>
}

private class AccountBridgeFixture(initial: FlowAccountRecord = pending()) : AutoCloseable {
    private val instance = FlowAccountCoordinator::class.java.getDeclaredField("instance").apply { isAccessible = true }
    val activity = Activity()
    val messenger = object : BinaryMessenger {}
    val bridge: FlowAccount
    val coordinator: FlowAccountCoordinator
    val serial: ExecutorService
    val remoteCalls = mutableListOf<String>()
    init {
        check(instance.get(null) == null)
        Handler.clearForTest()
        FlowAccountStore.value = initial
        FlowAccountStore.rejectLoad = false
        FlowAccountStore.rejectSave = false
        FlowAccountStore.rejectRecovery = false
        FlowAccountStore.recoveryCalls = 0
        FlowAccountClient.remote = FlowAccountRemote { method, path, bearer, body ->
            remoteCalls += path
            when (path) {
                "/capabilities" -> {
                    check(method == "GET" && bearer == null && body == null)
                    FlowAccountResponse(200, mapOf("protocol_version" to 1,
                        "scopes" to listOf("profile:read", "wallet:read"), "session_ttl_seconds" to 43200))
                }
                "/device" -> {
                    check(method == "POST" && bearer == null && body == emptyMap<String, Any?>())
                    FlowAccountResponse(201, mapOf("device_code" to fixtureDevice, "user_code" to NEW_CODE,
                        "expires_in" to 300, "interval" to 5))
                }
                "/logout" -> {
                    check(method == "POST" && bearer == fixtureToken && body == emptyMap<String, Any?>())
                    check(FlowAccountStore.value == FlowAccountRecord())
                    FlowAccountResponse(204)
                }
                else -> error("Unexpected bridge fixture request")
            }
        }
        bridge = FlowAccount(activity)
        bridge.register(messenger)
        coordinator = FlowAccountCoordinator.get(activity)
        serial = coordinator.javaClass.getDeclaredField("io").apply { isAccessible = true }
            .get(coordinator) as ExecutorService
    }
    fun invoke(method: String, arguments: Any? = null): BridgeReply = BridgeReply().also {
        MethodChannel.invoke(messenger, method, arguments, it)
    }
    fun idle() { serial.submit {}.get(2, TimeUnit.SECONDS) }
    fun reply() = Handler.runNext()
    fun pauseSerial(): AutoCloseable {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        serial.submit { entered.countDown(); release.await() }
        check(entered.await(2, TimeUnit.SECONDS))
        return AutoCloseable { release.countDown() }
    }
    override fun close() {
        bridge.dispose()
        serial.shutdownNow()
        check(serial.awaitTermination(2, TimeUnit.SECONDS))
        instance.set(null, null)
        Handler.clearForTest()
    }
}

fun main() {
    // A valid reopen uses only the public comparison code, never either secret.
    AccountBridgeFixture().use { test ->
        val reply = test.invoke("openLogin")
        test.idle(); test.reply()
        check(reply.completions == 1 && reply.errorCode == null && reply.value == null)
        check(test.activity.opened.single().uri.value == FlowAccountPolicy.telegram(OLD_CODE))
        check(test.remoteCalls.isEmpty())
    }

    // Deterministic legal scheduling: old status has posted its main callback,
    // then the serial thread pauses. Cancel wins before that callback is handled.
    for (method in listOf("cancelLogin", "logout")) AccountBridgeFixture().use { test ->
        val open = test.invoke("openLogin")
        test.pauseSerial().use {
            val clear = test.invoke(method, if (method == "cancelLogin") mapOf("userCode" to OLD_CODE) else null)
            check(test.coordinator.metadata()["busy"] == true)
            test.reply()
            check(open.errorCode == "FLOW_INTERRUPTED" && test.activity.attempts.isEmpty())
            check(clear.completions == 0)
        }
        test.idle(); test.reply()
        check(FlowAccountStore.value == FlowAccountRecord() && test.activity.attempts.isEmpty())
    }

    // Replacing the challenge invalidates a queued reopen. Only the new begin
    // result may perform the automatic handoff, and it carries the new code.
    AccountBridgeFixture().use { test ->
        val oldOpen = test.invoke("openLogin")
        val begin: BridgeReply
        test.pauseSerial().use {
            begin = test.invoke("beginLogin")
            test.reply()
            check(oldOpen.errorCode == "FLOW_INTERRUPTED" && test.activity.attempts.isEmpty())
        }
        test.idle(); test.reply()
        check(begin.metadata()["state"] == "pending")
        check(test.activity.opened.single().uri.value == FlowAccountPolicy.telegram(NEW_CODE))
    }

    // The initial beginLogin automatic opening obeys the same cancellation epoch.
    AccountBridgeFixture(FlowAccountRecord()).use { test ->
        val begin = test.invoke("beginLogin")
        test.pauseSerial().use {
            test.invoke("cancelLogin", mapOf("userCode" to NEW_CODE))
            test.reply()
            check(begin.metadata()["errorCode"] == "FLOW_INTERRUPTED")
            check(test.activity.attempts.isEmpty())
        }
        test.idle(); test.reply()
        check(FlowAccountStore.value == FlowAccountRecord())
    }

    // A blocked/queued operation cannot silently turn reopen into an unleased
    // status read. The shared open guard rejects busy metadata without an Intent.
    AccountBridgeFixture().use { test ->
        test.pauseSerial().use {
            test.invoke("pollLogin")
            val open = test.invoke("openLogin")
            test.reply()
            check(open.errorCode == "FLOW_BUSY" && test.activity.attempts.isEmpty())
        }
        test.idle(); test.reply()
    }

    for (method in listOf("openLogin", "beginLogin")) AccountBridgeFixture(
        if (method == "beginLogin") FlowAccountRecord() else pending()).use { test ->
        val result = test.invoke(method)
        test.idle()
        test.bridge.setForeground(false)
        test.bridge.setForeground(true)
        test.reply()
        check(test.activity.attempts.isEmpty() && result.completions == 1)
        if (method == "openLogin") check(result.errorCode == "FLOW_INTERRUPTED")
        check(FlowAccountStore.value.pending != null) // backgrounding does not discard the request
    }

    AccountBridgeFixture().use { test ->
        val open = test.invoke("openLogin")
        test.idle(); test.bridge.dispose()
        check(open.completions == 1 && open.metadata()["errorCode"] == "FLOW_INTERRUPTED")
        test.reply()
        check(open.completions == 1 && test.activity.attempts.isEmpty())
    }

    AccountBridgeFixture(pending(expires = System.currentTimeMillis() - 1L)).use { test ->
        val open = test.invoke("openLogin")
        test.idle(); test.reply()
        check(open.errorCode == "FLOW_LOGIN_EXPIRED" && test.activity.attempts.isEmpty())
        check(FlowAccountStore.value == FlowAccountRecord())
    }

    AccountBridgeFixture().use { test ->
        test.activity.rejectTelegram = true
        val open = test.invoke("openLogin")
        test.idle(); test.reply()
        check(open.errorCode == null && test.activity.attempts.size == 2)
        check(test.activity.opened.single().uri.value == FlowAccountPolicy.browser(OLD_CODE))
        check(test.activity.attempts.none { fixtureDevice in it.uri.value || fixtureToken in it.uri.value })
    }

    // Exact input contract: only cancel accepts arguments, only a public code.
    AccountBridgeFixture().use { test ->
        for (arguments in listOf(null, emptyMap<String, Any?>(), mapOf("userCode" to fixtureToken),
            mapOf("userCode" to OLD_CODE, "deviceCode" to fixtureDevice), mapOf("userCode" to 7))) {
            check(test.invoke("cancelLogin", arguments).errorCode == "FLOW_PROTOCOL_UNSUPPORTED")
        }
        for (method in listOf("status", "beginLogin", "pollLogin", "refresh", "logout", "openLogin", "recoverLocalAccount")) {
            check(test.invoke(method, mapOf("userCode" to OLD_CODE)).errorCode == "FLOW_PROTOCOL_UNSUPPORTED")
        }
        check(Handler.pendingForTest() == 0 && test.remoteCalls.isEmpty())
        check(FlowAccountStore.value.pending?.userCode == OLD_CODE)
    }

    // A delayed cancel for a different challenge returns authoritative state;
    // it cannot clear or revoke a newer already-authorized session.
    val current = FlowAccountRecord(session = FlowAccountSession(fixtureToken,
        System.currentTimeMillis() + 60_000L, loginUserCode = NEW_CODE))
    AccountBridgeFixture(current).use { test ->
        val cancel = test.invoke("cancelLogin", mapOf("userCode" to OLD_CODE))
        test.idle(); test.reply()
        check(cancel.metadata()["state"] == "connected" && cancel.metadata()["errorCode"] == "FLOW_INTERRUPTED")
        check(FlowAccountStore.value == current && test.remoteCalls.isEmpty())
    }

    // Explicit local clearing must survive the immediate Activity pause even
    // when that pause prevents the best-effort server revoke from starting.
    for (method in listOf("cancelLogin", "logout")) AccountBridgeFixture(current).use { test ->
        val clear: BridgeReply
        test.pauseSerial().use {
            clear = test.invoke(method, if (method == "cancelLogin") mapOf("userCode" to NEW_CODE) else null)
            test.bridge.setForeground(false)
        }
        test.idle(); test.reply()
        check(clear.metadata()["state"] == "signed_out")
        check(clear.metadata()["errorCode"] == "FLOW_LOGOUT_REMOTE_FAILED")
        check(FlowAccountStore.value == FlowAccountRecord() && test.remoteCalls.isEmpty())
        check(test.activity.attempts.isEmpty())
    }

    // Healthy state never authorizes destructive recovery, including a connected account
    // that appeared while an older confirmation dialog was still visible.
    for (initial in listOf(FlowAccountRecord(), pending(), current)) AccountBridgeFixture(initial).use { test ->
        test.invoke("status"); test.idle(); test.reply()
        val refused = test.invoke("recoverLocalAccount")
        test.reply()
        check(refused.metadata()["errorCode"] == "FLOW_RECOVERY_NOT_REQUIRED")
        check(refused.metadata()["recoveryAvailable"] == false)
        check(refused.metadata()["state"] == initial.metadata(System.currentTimeMillis())["state"])
        check(FlowAccountStore.value == initial && FlowAccountStore.recoveryCalls == 0)
        check(test.remoteCalls.isEmpty() && test.activity.attempts.isEmpty())
    }

    AccountBridgeFixture(current).use { test ->
        FlowAccountStore.rejectLoad = true
        for (method in listOf("status", "beginLogin")) {
            val failed = test.invoke(method)
            test.idle(); test.reply()
            check(failed.metadata()["errorCode"] == "FLOW_STORE_UNAVAILABLE")
            check(failed.metadata()["recoveryAvailable"] == true && failed.metadata()["state"] == "signed_out")
            check(failed.metadata()["pending"] == null && failed.metadata()["profile"] == null)
            check(FlowAccountStore.value == current && FlowAccountStore.recoveryCalls == 0)
        }
        FlowAccountStore.rejectRecovery = true
        val failedReset = test.invoke("recoverLocalAccount")
        test.idle(); test.reply()
        check(failedReset.metadata()["errorCode"] == "FLOW_STORE_UNAVAILABLE")
        check(failedReset.metadata()["recoveryAvailable"] == true && FlowAccountStore.value == current)
        FlowAccountStore.rejectRecovery = false
        val recovered = test.invoke("recoverLocalAccount")
        test.idle(); test.reply()
        check(recovered.metadata()["state"] == "signed_out" && recovered.metadata()["errorCode"] == null)
        check(recovered.metadata()["recoveryAvailable"] == false && FlowAccountStore.value == FlowAccountRecord())
        check(FlowAccountStore.recoveryCalls == 2 && test.remoteCalls.isEmpty() && test.activity.attempts.isEmpty())
        val begin = test.invoke("beginLogin")
        test.idle(); test.reply()
        check(begin.metadata()["state"] == "pending" && begin.metadata()["recoveryAvailable"] == false)
        val stale = test.invoke("recoverLocalAccount")
        test.reply()
        check(stale.metadata()["errorCode"] == "FLOW_RECOVERY_NOT_REQUIRED")
        check((stale.metadata()["pending"] as Map<*, *>)["userCode"] == NEW_CODE)
        check(FlowAccountStore.value.pending?.userCode == NEW_CODE && FlowAccountStore.recoveryCalls == 2)
        check(test.remoteCalls == listOf("/capabilities", "/device") && test.activity.attempts.size == 1)
    }

    // A confirmed local reset survives pause/disposal, completes once, and never launches login.
    for (dispose in listOf(false, true)) AccountBridgeFixture(current).use { test ->
        FlowAccountStore.rejectLoad = true
        test.invoke("status"); test.idle(); test.reply()
        val reset: BridgeReply
        test.pauseSerial().use {
            reset = test.invoke("recoverLocalAccount")
            check(test.coordinator.metadata()["busy"] == true && test.coordinator.metadata()["recoveryAvailable"] == true)
            if (dispose) test.bridge.dispose() else test.bridge.setForeground(false)
        }
        test.idle(); test.reply()
        check(reset.completions == 1)
        check(FlowAccountStore.value == FlowAccountRecord() && FlowAccountStore.recoveryCalls == 1)
        check(test.coordinator.metadata()["recoveryAvailable"] == false)
        check(test.remoteCalls.isEmpty() && test.activity.attempts.isEmpty())
        if (!dispose) check(reset.metadata()["errorCode"] == null && reset.metadata()["state"] == "signed_out")
    }

    // Refusal must happen before epoch/cancellation changes, not merely before the store clear.
    // Suspend real coordinator work inside each healthy remote operation and deliver the stale
    // recovery command while it is still active. Its eventual response must still commit.
    for (method in listOf("beginLogin", "pollLogin", "refresh")) AccountBridgeFixture(when (method) {
        "beginLogin" -> FlowAccountRecord()
        "pollLogin" -> pending().let { it.copy(pending = it.pending!!.copy(nextPollAt = System.currentTimeMillis() - 1)) }
        else -> current
    }).use { test ->
        test.invoke("status"); test.idle(); test.reply()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val originalRemote = FlowAccountClient.remote
        val blockedPath = when (method) { "beginLogin" -> "/device"; "pollLogin" -> "/device/token"; else -> "/me" }
        FlowAccountClient.remote = FlowAccountRemote { verb, path, bearer, body ->
            if (path == blockedPath) {
                entered.countDown()
                check(release.await(2, TimeUnit.SECONDS))
            }
            when (path) {
                "/device/token" -> {
                    test.remoteCalls += path
                    FlowAccountResponse(200, mapOf("status" to "pending", "interval" to 5, "expires_in" to 295))
                }
                "/me" -> {
                    test.remoteCalls += path
                    FlowAccountResponse(200, mapOf("id" to "12345678-1234-1234-1234-123456789abc",
                        "display_name" to "Аккаунт", "role" to "user", "phone_verified" to true,
                        "wallet" to mapOf("RUB" to 0, "BONUS" to 0, "XTR" to 0)))
                }
                else -> originalRemote.request(verb, path, bearer, body)
            }
        }
        val active = test.invoke(method)
        try {
            check(entered.await(2, TimeUnit.SECONDS))
            val before = FlowAccountStore.value
            val refused = test.invoke("recoverLocalAccount")
            test.reply()
            check(refused.metadata()["errorCode"] == "FLOW_RECOVERY_NOT_REQUIRED")
            check(refused.metadata()["busy"] == true && refused.metadata()["recoveryAvailable"] == false)
            check(FlowAccountStore.value == before && FlowAccountStore.recoveryCalls == 0 && active.completions == 0)
        } finally { release.countDown() }
        test.idle(); test.reply()
        check(active.metadata()["errorCode"] == null && active.metadata()["busy"] == false)
        check(active.metadata()["state"] == if (method == "refresh") "connected" else "pending")
        check(FlowAccountStore.recoveryCalls == 0)
    }

    // An encrypted remembered owner can be restored before the UI status read,
    // but cannot mint a ticket/API lease or survive an explicit local clear.
    val owner = "10000000-0000-4000-8000-000000000001"
    val remembered = FlowAccountRecord(connectionOwnerId = owner)
    fun rejected(action: () -> Unit) {
        val error = runCatching(action).exceptionOrNull()
        check(error is FlowShopFailure && error.code == "SHOP_ACCOUNT_CHANGED")
    }
    for (method in listOf("logout", "beginLogin")) AccountBridgeFixture(remembered).use { test ->
        val lease = test.coordinator.connectionLease()!! // Cold start, before status().
        check(lease.accountId == owner && test.coordinator.shopLease() == null)
        check(!lease.toString().contains(owner))
        test.coordinator.requireConnectionLease(lease)
        test.pauseSerial().use {
            test.invoke(method)
            // Invalidate synchronously, before a blocked caller can publish a
            // late feed or start a TUN while the disk clear is still queued.
            rejected { test.coordinator.requireConnectionLease(lease) }
            check(test.coordinator.connectionLease() == null)
            check(FlowAccountStore.value == remembered)
        }
        test.idle(); test.reply()
        check(FlowAccountStore.value.connectionOwnerId == null)
        check(test.coordinator.connectionLease() == null)
        rejected { test.coordinator.requireConnectionLease(lease) }
    }
    AccountBridgeFixture(remembered).use { test ->
        FlowAccountStore.rejectLoad = true
        val failure = runCatching { test.coordinator.connectionLease() }.exceptionOrNull()
        check(failure is FlowShopFailure && failure.code == "SHOP_STORAGE_ERROR")
        check(test.coordinator.connectionLease() == null)
        check(test.coordinator.metadata()["connectionRemembered"] == false)
        val recovery = test.invoke("recoverLocalAccount")
        test.idle(); test.reply()
        check(recovery.metadata()["state"] == "signed_out")
        check(FlowAccountStore.value == FlowAccountRecord())
        check(test.coordinator.connectionLease() == null)
    }
    val verified = FlowAccountRecord(session = current.session!!.copy(
        profile = FlowAccountProfile(owner, "Verified owner", "user", true,
            mapOf("RUB" to 0L, "BONUS" to 0L, "XTR" to 0L)),
        refreshedAt = System.currentTimeMillis()))
    AccountBridgeFixture(verified.copy(session = verified.session!!.copy(expiresAt = 1L))).use { test ->
        val lease = test.coordinator.connectionLease()!!
        check(test.coordinator.shopLease() == null) // An expired token never reaches ticket exchange.
        val status = test.invoke("status")
        test.idle(); test.reply()
        check(status.metadata()["state"] == "signed_out")
        check(status.metadata()["connectionRemembered"] == true)
        check(FlowAccountStore.value == remembered)
        test.coordinator.requireConnectionLease(lease) // Natural expiry preserves this owner.
        check(test.coordinator.shopLease() == null)
    }
    AccountBridgeFixture(verified).use { test ->
        test.coordinator.connectionLease()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        FlowAccountClient.remote = FlowAccountRemote { _, path, _, _ ->
            if (path == "/logout") return@FlowAccountRemote FlowAccountResponse(204)
            check(path == "/me")
            entered.countDown()
            check(release.await(2, TimeUnit.SECONDS))
            FlowAccountResponse(200, mapOf("id" to "10000000-0000-4000-8000-000000000002",
                "display_name" to "Late other account", "role" to "user", "phone_verified" to true,
                "wallet" to mapOf("RUB" to 0L, "BONUS" to 0L, "XTR" to 0L)))
        }
        test.invoke("refresh")
        try {
            check(entered.await(2, TimeUnit.SECONDS))
            test.invoke("logout")
        } finally { release.countDown() }
        test.idle(); test.reply(); test.reply()
        check(FlowAccountStore.value == FlowAccountRecord())
        check(test.coordinator.connectionLease() == null && test.coordinator.shopLease() == null)
    }
    // The account lock covers the entire local write. A logout cannot slip
    // between successful validation and the encrypted catalog commit.
    for (live in listOf(false, true)) AccountBridgeFixture(verified).use { test ->
        val connectionLease = test.coordinator.connectionLease()!!
        val shopLease = test.coordinator.shopLease()!!
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val logoutStarted = CountDownLatch(1)
        var writes = 0
        fun write() { entered.countDown(); check(release.await(3, TimeUnit.SECONDS)); writes++ }
        val writer = FutureTask {
            if (live) test.coordinator.withShopLease(shopLease, ::write)
            else test.coordinator.withConnectionLease(connectionLease, ::write)
        }
        val writerThread = Thread(writer, "leased-local-commit")
        val logout = FutureTask {
            logoutStarted.countDown()
            test.coordinator.perform(Any(), "logout") {}
        }
        val logoutThread = Thread(logout, "concurrent-local-logout")
        try {
            writerThread.start()
            check(entered.await(2, TimeUnit.SECONDS))
            logoutThread.start()
            check(logoutStarted.await(2, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (logoutThread.state != Thread.State.BLOCKED && !logout.isDone && System.nanoTime() < deadline) Thread.yield()
            check(logoutThread.state == Thread.State.BLOCKED && !logout.isDone)
        } finally { release.countDown() }
        writer.get(2, TimeUnit.SECONDS)
        logout.get(2, TimeUnit.SECONDS)
        test.idle(); test.reply()
        check(FlowAccountStore.value == FlowAccountRecord() && writes == 1)
        rejected { test.coordinator.withConnectionLease(connectionLease) { writes++ } }
        rejected { test.coordinator.withShopLease(shopLease) { writes++ } }
        check(writes == 1)
    }
    println("Flow account actual bridge: qualified cancel, remembered-owner cold start/expiry/logout, stale foreign-profile rejection, recovery and foreground checks passed")
}
