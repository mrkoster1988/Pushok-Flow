package shop.pushok.flow

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory

private fun ip(value: String) = InetAddress.getByName(value)
private val v4 = ip("192.0.2.10")
private val v6 = ip("2001:db8::10")
private fun route(prefix: String, unicast: Boolean = true) = prefix.split('/').let {
    TunnelInternetPolicy.Route(ip(it[0]), it[1].toInt(), "tun0", unicast)
}
private val dualRoutes = TunnelInternetPolicy.Routes("tun0", listOf(route("0.0.0.0/0"), route("::/0")))
private val v4Routes = TunnelInternetPolicy.Routes("tun0", listOf(route("0.0.0.0/0")))

private fun unavailable(result: TunnelLatencyResult) {
    check(result.toPlatform() == mapOf("schemaVersion" to 1, "status" to "unavailable",
        "kind" to "tcp_connect", "target" to "pushok_shop", "durationMs" to null, "ipFamily" to null))
}

private open class RecordingSockets(
    private val beforeCreate: () -> Unit = {},
    private val onConnect: (InetSocketAddress, Int) -> Unit = { _, _ -> },
    private val onClose: () -> Unit = {},
) : SocketFactory() {
    val attempts = Collections.synchronizedList(mutableListOf<InetSocketAddress>())
    val timeouts = Collections.synchronizedList(mutableListOf<Int>())
    val opened = AtomicInteger()
    val closed = CountDownLatch(1)
    override fun createSocket(): Socket {
        beforeCreate()
        opened.incrementAndGet()
        return object : Socket() {
            private val didClose = AtomicBoolean()
            override fun connect(endpoint: SocketAddress, timeout: Int) {
                check(!didClose.get()) { "A cancelled socket attempted connect" }
                val selected = endpoint as InetSocketAddress
                check(!selected.isUnresolved && selected.port == 443 && timeout in 1..1500)
                attempts += selected
                timeouts += timeout
                onConnect(selected, timeout)
            }
            override fun close() {
                if (didClose.compareAndSet(false, true)) {
                    try { onClose() } finally { closed.countDown() }
                }
            }
        }
    }
    override fun createSocket(host: String, port: Int): Socket = error("A second DNS lookup is forbidden")
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = error("DNS socket")
    override fun createSocket(host: InetAddress, port: Int): Socket = error("Unbounded socket")
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = error("Unbounded socket")
}

private fun awaitIgnoringInterrupt(latch: CountDownLatch) {
    while (true) try { check(latch.await(5, TimeUnit.SECONDS)); return } catch (_: InterruptedException) { }
}

fun main() {
    measurementChecks()
    generationAndDeliveryChecks()
    dnsChecks()
    cancellationChecks()
    lateSocketAndCleanupChecks()
    println("Tunnel TCP latency numeric sockets, timing, bounded DNS/cleanup and lifecycle delivery checks passed")
}

private fun measurementChecks() {
    val now = AtomicLong(10_000)
    val pool = BoundedNetworkPool("latency-timing", workers = 1)
    val probe = TunnelLatencyProbe(pool, now::get)
    val sockets = RecordingSockets(onConnect = { selected, _ ->
        if (selected.address == v4) {
            now.addAndGet(350)
            throw SocketTimeoutException()
        }
        now.addAndGet(27)
    }, onClose = { now.addAndGet(10) })
    var lookups = 0
    val result = probe.measure({ true }, dualRoutes, { host ->
        check(host == "pushok.shop")
        lookups++
        now.addAndGet(700)
        listOf(v4, ip("192.0.2.11"), v6)
    }, sockets)
    check(result.toPlatform() == mapOf("schemaVersion" to 1, "status" to "ok",
        "kind" to "tcp_connect", "target" to "pushok_shop", "durationMs" to 27L, "ipFamily" to "ipv6"))
    check(lookups == 1 && sockets.attempts.map { it.address } == listOf(v4, v6))
    check(sockets.closed.await(1, TimeUnit.SECONDS))

    // A cached/very short connect can legitimately round down to zero milliseconds.
    val zero = RecordingSockets()
    check(probe.measure({ true }, v4Routes, { listOf(v6, v4) }, zero).durationMs == 0L)
    check(zero.attempts.map { it.address } == listOf(v4))
    unavailable(TunnelLatencyResult.success(-1, "ipv4"))
    unavailable(TunnelLatencyResult.success(3_001, "ipv4"))
    unavailable(TunnelLatencyResult.success(10, "private-address"))
    check(TunnelLatencyResult.success(3_000, "ipv4").durationMs == 3_000L)

    val noRoute = RecordingSockets()
    unavailable(probe.measure({ true }, v4Routes, { listOf(v6) }, noRoute))
    unavailable(probe.measure({ true }, dualRoutes.copy(entries = listOf(route("0.0.0.0/0"),
        route("192.0.2.0/24", unicast = false))), { listOf(v4) }, noRoute))
    check(noRoute.opened.get() == 0)

    // Finite DNS answers cannot grow the connect budget; a single total deadline is shared.
    val addresses = (10..18).map { ip("192.0.2.$it") }
    val failed = RecordingSockets(onConnect = { _, _ -> throw IOException("PRIVATE_ENDPOINT") })
    unavailable(probe.measure({ true }, v4Routes, { addresses }, failed))
    check(failed.attempts.size == 4)
    val deadline = RecordingSockets(onConnect = { _, _ -> now.addAndGet(800); throw SocketTimeoutException() })
    unavailable(probe.measure({ true }, v4Routes, { addresses }, deadline))
    check(deadline.timeouts == listOf(1500, 1500, 1400, 600))

    val rollback = RecordingSockets(onConnect = { _, _ -> now.decrementAndGet() })
    unavailable(probe.measure({ true }, v4Routes, { listOf(v4) }, rollback))
    val dnsFailure = RecordingSockets()
    unavailable(probe.measure({ true }, v4Routes, { throw IOException("PRIVATE_DNS") }, dnsFailure))
    unavailable(probe.measure({ true }, v4Routes, { emptyList() }, dnsFailure))
    unavailable(probe.measure({ false }, v4Routes, { error("Must not resolve") }, dnsFailure))
    check(dnsFailure.opened.get() == 0)
}

private fun generationAndDeliveryChecks() {
    val valid = TunnelLatencyResult.success(12, "ipv4")
    val current = AtomicBoolean(true)
    val delivery = TunnelLatencyObservation(valid, current::get)
    check(delivery.currentResult().durationMs == 12L)
    current.set(false)
    unavailable(delivery.currentResult())
    unavailable(TunnelLatencyObservation(valid) { throw IOException("PRIVATE_STATE") }.currentResult())

    val lifecycle = TunnelDiagnosticLifecycle()
    check(lifecycle.capture() == null)
    lifecycle.resume()
    val ticket = checkNotNull(lifecycle.capture())
    check(lifecycle.isCurrent(ticket))
    lifecycle.pause()
    lifecycle.resume()
    check(!lifecycle.isCurrent(ticket)) { "Resume resurrected a pre-pause result" }
    val fresh = checkNotNull(lifecycle.capture())
    lifecycle.destroy()
    lifecycle.resume()
    check(lifecycle.capture() == null && !lifecycle.isCurrent(fresh))
    val replacement = TunnelDiagnosticLifecycle().apply { resume() }
    check(!replacement.isCurrent(ticket))

    val gate = ProfileOperationGate()
    val operation = checkNotNull(gate.captureObservation())
    val queuedDelivery = TunnelLatencyObservation(valid) { gate.isObservationCurrent(operation) }
    val token = checkNotNull(gate.acquire())
    gate.release(token)
    unavailable(queuedDelivery.currentResult())
    val beforeStop = checkNotNull(gate.captureObservation())
    val stop = gate.requestStop()
    gate.finishStop(stop)
    check(!gate.isObservationCurrent(beforeStop)) { "A completed Stop resurrected the old measurement" }
}

private fun dnsChecks() {
    for (mode in listOf("deadline", "ownership", "interrupt")) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val cleaned = CountDownLatch(1)
        val owned = AtomicBoolean(true)
        val result = AtomicReference<TunnelLatencyResult>()
        val sockets = RecordingSockets()
        val pool = BoundedNetworkPool("latency-dns-$mode", workers = 1,
            afterCompletion = { cleaned.countDown() })
        val probe = TunnelLatencyProbe(pool)
        val caller = Thread {
            result.set(probe.measure(owned::get, v4Routes, {
                entered.countDown()
                awaitIgnoringInterrupt(release)
                listOf(v4)
            }, sockets, timeoutMs = if (mode == "deadline") 150 else 3_000))
            returned.countDown()
        }.apply { isDaemon = true; start() }
        try {
            check(entered.await(2, TimeUnit.SECONDS))
            when (mode) {
                "ownership" -> owned.set(false)
                "interrupt" -> caller.interrupt()
            }
            check(returned.await(2, TimeUnit.SECONDS)) { "Uninterruptible DNS kept the caller waiting" }
            unavailable(result.get())
            unavailable(probe.measure({ true }, v4Routes, { error("A stuck DNS worker owns admission") }, sockets))
            check(sockets.opened.get() == 0)
        } finally {
            release.countDown()
            caller.join(2_000)
            check(cleaned.await(2, TimeUnit.SECONDS))
        }
        check(sockets.opened.get() == 0) { "Late DNS answer opened a socket" }
    }
}

private fun cancellationChecks() {
    for (mode in listOf("ownership", "stop", "replacement", "pause", "destroy")) {
        val owned = AtomicBoolean(true)
        val gate = ProfileOperationGate()
        val operation = checkNotNull(gate.captureObservation())
        val lifecycle = TunnelDiagnosticLifecycle().apply { resume() }
        val ticket = checkNotNull(lifecycle.capture())
        val entered = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val cleaned = CountDownLatch(1)
        val result = AtomicReference<TunnelLatencyResult>()
        val sockets = RecordingSockets(onConnect = { _, _ ->
            entered.countDown()
            awaitIgnoringInterrupt(closed)
            throw IOException("Closed")
        }, onClose = { closed.countDown() })
        val probe = TunnelLatencyProbe(BoundedNetworkPool("latency-cancel-$mode", workers = 1,
            afterCompletion = { cleaned.countDown() }))
        val caller = Thread {
            result.set(probe.measure({ owned.get() && gate.isObservationCurrent(operation) &&
                lifecycle.isCurrent(ticket) }, v4Routes, { listOf(v4, ip("192.0.2.11")) }, sockets))
            returned.countDown()
        }.apply { isDaemon = true; start() }
        try {
            check(entered.await(2, TimeUnit.SECONDS))
            when (mode) {
                "ownership" -> owned.set(false)
                "stop" -> gate.finishStop(gate.requestStop())
                "replacement" -> gate.release(checkNotNull(gate.acquire()))
                "pause" -> { lifecycle.pause(); lifecycle.resume() }
                "destroy" -> lifecycle.destroy()
            }
            check(returned.await(2, TimeUnit.SECONDS))
            unavailable(result.get())
            check(closed.await(2, TimeUnit.SECONDS)) { "Cancellation did not close the bound socket" }
            check(cleaned.await(2, TimeUnit.SECONDS))
            check(sockets.attempts.size == 1) { "A cancelled observation tried another address" }
        } finally {
            closed.countDown()
            caller.join(2_000)
        }
    }
}

private fun lateSocketAndCleanupChecks() {
    for (phase in listOf("create", "close")) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val cleaned = CountDownLatch(1)
        val result = AtomicReference<TunnelLatencyResult>()
        val blocking = { entered.countDown(); awaitIgnoringInterrupt(release) }
        val sockets = RecordingSockets(beforeCreate = if (phase == "create") blocking else ({}),
            onClose = if (phase == "close") blocking else ({}))
        val probe = TunnelLatencyProbe(BoundedNetworkPool("latency-late-$phase", workers = 1,
            afterCompletion = { cleaned.countDown() }))
        val caller = Thread {
            result.set(probe.measure({ true }, v4Routes, { listOf(v4) }, sockets, timeoutMs = 150))
            returned.countDown()
        }.apply { isDaemon = true; start() }
        try {
            check(entered.await(2, TimeUnit.SECONDS))
            check(returned.await(2, TimeUnit.SECONDS))
            unavailable(result.get())
            unavailable(probe.measure({ true }, v4Routes, { error("Late cleanup still owns admission") }, sockets))
        } finally {
            release.countDown()
            caller.join(2_000)
            check(cleaned.await(2, TimeUnit.SECONDS))
        }
        check(sockets.closed.await(2, TimeUnit.SECONDS))
        if (phase == "create") check(sockets.attempts.isEmpty()) { "A late-created socket connected after deadline" }
    }
}
