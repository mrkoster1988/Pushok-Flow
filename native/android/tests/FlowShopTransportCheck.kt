package shop.pushok.flow

import android.content.Context
import android.os.SystemClock
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.security.cert.Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection

private val fixtureToken = "pfa_" + "a".repeat(64)
private val fixtureTicket = "psb1." + "A".repeat(20) + "." + "b".repeat(64)

private fun await(latch: CountDownLatch, description: String) {
    check(latch.await(2, TimeUnit.SECONDS)) { "Timed out waiting for $description" }
}
private fun uninterruptible(latch: CountDownLatch) {
    while (true) try { latch.await(); return } catch (_: InterruptedException) { }
}
private fun outcome(action: () -> Unit): String = try { action(); "OK" }
catch (failure: FlowShopFailure) { failure.code }
catch (failure: SubscriptionFailure) { failure.code }

private class ShopConnection(url: URL, private val blocked: String? = null,
    private val blockDisconnect: Boolean = false, private val bytes: String = "ticket",
    private val status: Int = 200,
) : HttpsURLConnection(url) {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val disconnectEntered = CountDownLatch(1)
    val disconnectRelease = CountDownLatch(1)
    val cleaned = CountDownLatch(1)
    val sent = ByteArrayOutputStream()
    val responseReads = AtomicInteger()
    val bodyReads = AtomicInteger()
    @Volatile var disconnectThread: String? = null
    override fun connect() = Unit
    override fun usingProxy() = false
    override fun getCipherSuite() = "TLS_TEST_ONLY"
    override fun getLocalCertificates(): Array<Certificate>? = null
    override fun getServerCertificates(): Array<Certificate> = emptyArray()
    override fun getOutputStream(): OutputStream {
        if (blocked == "output") { entered.countDown(); uninterruptible(release) }
        return sent
    }
    override fun getResponseCode(): Int {
        responseReads.incrementAndGet()
        if (blocked == "response") { entered.countDown(); uninterruptible(release) }
        return status
    }
    override fun getInputStream(): InputStream = object : ByteArrayInputStream(bytes.toByteArray()) {
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            bodyReads.incrementAndGet()
            if (blocked == "read") { entered.countDown(); uninterruptible(release) }
            return super.read(buffer, offset, length)
        }
    }
    override fun getErrorStream(): InputStream = inputStream
    override fun getContentType() = "application/json"
    override fun getContentLengthLong() = bytes.length.toLong()
    override fun getContentEncoding(): String? = null
    override fun disconnect() {
        if (disconnectThread == null) disconnectThread = Thread.currentThread().name
        disconnectEntered.countDown()
        if (blockDisconnect) uninterruptible(disconnectRelease)
        if (Thread.currentThread().name.contains("-io-")) cleaned.countDown()
    }
    fun releaseAll() { release.countDown(); disconnectRelease.countDown() }
}

fun main() {
    val serial = Executors.newSingleThreadExecutor { task ->
        Thread(task, "shop-test-state").apply { isDaemon = true }
    }
    val fixtures = mutableListOf<ShopConnection>()
    fun connection(blocked: String? = null, blockDisconnect: Boolean = false,
        bytes: String = "ticket", status: Int = 200) =
        ShopConnection(URL("https://fixture.invalid"), blocked, blockDisconnect, bytes, status).also(fixtures::add)
    FlowAccountJson.decode = { bytes -> when (bytes.toString(Charsets.UTF_8)) {
        "ticket" -> mapOf("ticket" to fixtureTicket, "expires_in" to 60)
        "disabled" -> mapOf("status" to "disabled", "subscription_url" to null)
        else -> error("Unexpected test response")
    } }
    try {
        // DNS/openConnection is not covered by connectTimeout. Free the only
        // subscription queue even if the platform call ignores interruptions.
        SystemClock.reset()
        val opening = CountDownLatch(1)
        val openRelease = CountDownLatch(1)
        val lateOpen = connection()
        val timed = serial.submit<String> { outcome {
            FlowShopBridgeClient(Context(), open = {
                opening.countDown(); uninterruptible(openRelease); lateOpen
            }).exchange(fixtureToken) { }
        } }
        try {
            await(opening, "blocked connection factory")
            SystemClock.advance(25_001L)
            check(timed.get(2, TimeUnit.SECONDS) == "SHOP_NETWORK_ERROR")
            serial.submit { }.get(2, TimeUnit.SECONDS)
            check(openRelease.count == 1L)
        } finally { openRelease.countDown() }
        await(lateOpen.cleaned, "late open cleanup")
        check(lateOpen.sent.size() == 0 && lateOpen.responseReads.get() == 0)
        println("PASS: Shop deadline releases subscription queue before stalled DNS/open returns")

        // Pause/logout invalidates ownership. Cancellation must return before
        // either output acquisition or disconnect, and cannot send a late ticket.
        SystemClock.reset()
        val output = connection(blocked = "output", blockDisconnect = true)
        val current = AtomicBoolean(true)
        val cancelled = serial.submit<String> { outcome {
            FlowShopBridgeClient(Context(), open = { output }).exchange(fixtureToken) {
                if (!current.get()) throw SubscriptionFailure("SUBSCRIPTION_INTERRUPTED")
            }
        } }
        await(output.entered, "blocked output stream")
        current.set(false)
        check(cancelled.get(2, TimeUnit.SECONDS) == "SUBSCRIPTION_INTERRUPTED")
        serial.submit { }.get(2, TimeUnit.SECONDS)
        await(output.disconnectEntered, "asynchronous disconnect")
        check(output.release.count == 1L && output.disconnectRelease.count == 1L)
        check(output.disconnectThread?.contains("-abort-") == true)
        output.releaseAll(); await(output.cleaned, "late output cleanup")
        check(output.sent.size() == 0 && output.responseReads.get() == 0)
        println("PASS: Shop cancellation returns before blocked cleanup and suppresses late credential writes")

        // A reply discarded after pause must never parse or launch exchange #2.
        SystemClock.reset()
        val reading = connection(blocked = "read")
        val ownsRead = AtomicBoolean(true)
        FlowAccountJson.parses.set(0)
        val stale = serial.submit<String> { outcome {
            FlowShopBridgeClient(Context(), open = { reading }).exchange(fixtureToken) {
                if (!ownsRead.get()) throw FlowShopFailure("SHOP_ACCOUNT_CHANGED")
            }
        } }
        await(reading.entered, "blocked ticket response")
        ownsRead.set(false)
        check(stale.get(2, TimeUnit.SECONDS) == "SHOP_ACCOUNT_CHANGED")
        check(reading.release.count == 1L)
        reading.releaseAll(); await(reading.cleaned, "discarded body cleanup")
        check(FlowAccountJson.parses.get() == 0)
        println("PASS: invalidated Shop owner discards late response before parsing or another exchange")

        // The ticket and Shop exchanges share the initial budget, rather than
        // allocating twenty-five seconds for each network request.
        SystemClock.reset()
        val ticket = connection()
        val exchange = connection(blocked = "response", bytes = "disabled")
        val opens = AtomicInteger()
        val decode = FlowAccountJson.decode
        FlowAccountJson.decode = { bytes ->
            if (bytes.toString(Charsets.UTF_8) == "ticket") SystemClock.advance(24_000L)
            decode(bytes)
        }
        val shared = serial.submit<String> { outcome {
            FlowShopBridgeClient(Context(), open = { url ->
                if (opens.getAndIncrement() == 0) {
                    check(url.toString() == FlowShopBridgePolicy.TICKET_URL); ticket
                } else {
                    check(url.toString() == FlowShopBridgePolicy.EXCHANGE_URL); exchange
                }
            }).exchange(fixtureToken) { }
        } }
        await(exchange.entered, "second exchange")
        check(exchange.connectTimeout in 1..1_000)
        check(ticket.getRequestProperty("Authorization") == "Bearer $fixtureToken")
        check(exchange.getRequestProperty("Authorization") == null)
        SystemClock.advance(1_001L)
        check(shared.get(2, TimeUnit.SECONDS) == "SHOP_NETWORK_ERROR")
        exchange.releaseAll(); await(exchange.cleaned, "second exchange cleanup")
        check(exchange.bodyReads.get() == 0)
        FlowAccountJson.decode = decode
        println("PASS: both Shop exchanges share one deadline and preserve token destination isolation")

        // Two uninterruptible calls consume the fixed transport's two permits.
        // Later taps return a bounded failure, without another thread or I/O.
        SystemClock.reset()
        val stuck = (1..2).map { connection(blocked = "response") }
        for (blocked in stuck) {
            val result = serial.submit<String> { outcome {
                FlowShopBridgeClient(Context(), open = { blocked }).exchange(fixtureToken) { }
            } }
            await(blocked.entered, "occupied Shop worker")
            SystemClock.advance(25_001L)
            check(result.get(2, TimeUnit.SECONDS) == "SHOP_NETWORK_ERROR")
        }
        val extraOpens = AtomicInteger()
        check(serial.submit<String> { outcome {
            FlowShopBridgeClient(Context(), open = { extraOpens.incrementAndGet(); error("Unbounded Shop I/O") })
                .exchange(fixtureToken) { }
        } }.get(2, TimeUnit.SECONDS) == "SHOP_NETWORK_ERROR")
        check(extraOpens.get() == 0)
        stuck.forEach { it.releaseAll(); await(it.cleaned, "occupied worker cleanup") }
        println("PASS: stalled Shop requests retain bounded admission without exhausting the subscription queue")

        SystemClock.reset()
        val validTicket = connection()
        val validExchange = connection(bytes = "disabled")
        val reply = FlowShopBridgeClient(Context(), open = { url ->
            if (url.toString() == FlowShopBridgePolicy.TICKET_URL) validTicket else validExchange
        }).exchange(fixtureToken) { }
        check(reply.state == "disabled" && reply.url == null)
        println("PASS: a normal Shop exchange succeeds after abandoned workers finish")
    } finally {
        fixtures.forEach { it.releaseAll() }
        serial.shutdownNow()
        serial.awaitTermination(3, TimeUnit.SECONDS)
        SystemClock.reset()
    }
}
