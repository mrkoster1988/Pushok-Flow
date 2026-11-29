package shop.pushok.flow

import android.app.Activity
import android.content.pm.PackageManager
import android.os.Handler
import android.os.SystemClock
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.lang.reflect.InvocationTargetException
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.security.cert.Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection

private fun await(latch: CountDownLatch, description: String) {
    check(latch.await(2, TimeUnit.SECONDS)) { "Timed out waiting for $description" }
}
private fun uninterruptible(latch: CountDownLatch) {
    while (true) try { latch.await(); return } catch (_: InterruptedException) { }
}

private class PublicConnection(private val body: ByteArray, private val blocked: String? = null,
    private val blockDisconnect: Boolean = false) : HttpsURLConnection(URL("https://fixture.invalid")) {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val disconnectEntered = CountDownLatch(1)
    val disconnectRelease = CountDownLatch(1)
    val workerCleaned = CountDownLatch(1)
    val responseReads = AtomicInteger()
    val disconnectThreads = java.util.concurrent.ConcurrentLinkedQueue<String>()
    override fun connect() = Unit
    override fun usingProxy() = false
    override fun getCipherSuite() = "TLS_TEST_ONLY"
    override fun getLocalCertificates(): Array<Certificate>? = null
    override fun getServerCertificates(): Array<Certificate> = emptyArray()
    private fun stall(stage: String) {
        if (blocked == stage) { entered.countDown(); uninterruptible(release) }
    }
    override fun getResponseCode(): Int { responseReads.incrementAndGet(); stall("response"); return 200 }
    override fun getContentLengthLong() = body.size.toLong()
    override fun getContentEncoding(): String? = null
    override fun getInputStream(): InputStream {
        stall("stream")
        return object : ByteArrayInputStream(body) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                stall("read"); return super.read(buffer, offset, length)
            }
            override fun close() { stall("close"); super.close() }
        }
    }
    override fun disconnect() {
        disconnectThreads += Thread.currentThread().name
        disconnectEntered.countDown()
        if (blockDisconnect) uninterruptible(disconnectRelease)
        if (Thread.currentThread().name.contains("-io-")) workerCleaned.countDown()
    }
    fun releaseAll() { release.countDown(); disconnectRelease.countDown() }
}

private class Reply : MethodChannel.Result {
    var count = 0
    var value: Map<*, *>? = null
    override fun success(value: Any?) { count++; this.value = value as Map<*, *> }
    override fun error(code: String, message: String?, details: Any?) = error("Unexpected error: $code")
    override fun notImplemented() = error("Unknown method")
}

/** Reflection keeps the same executable reproduction runnable against the previous zero-arg API. */
private fun telegram(current: () -> Unit = {}): String {
    val method = TelegramProxyLink::class.java.declaredMethods.single { it.name == "fetch" }
    method.isAccessible = true
    return try {
        (if (method.parameterCount == 0) method.invoke(TelegramProxyLink)
        else method.invoke(TelegramProxyLink, current)).toString()
    } catch (failure: InvocationTargetException) { throw failure.targetException }
}

fun main(args: Array<String>) {
    val scenario = args.single()
    Thread.currentThread().name = "public-test-main"
    PackageManager.certificate = File("config/route-recommendations-certificate.pem").readBytes()
    val envelope = File("updates/route-recommendations.json").readBytes()
    val proxy = """{"proxy_url":"https://t.me/proxy?server=proxy.example&port=443&secret=${"a".repeat(32)}"}""".toByteArray()
    val opener = AtomicReference<(URL) -> URLConnection>({ error("Unexpected network request") })
    URL.setURLStreamHandlerFactory { protocol -> if (protocol == "https") object : URLStreamHandler() {
        override fun openConnection(url: URL): URLConnection = opener.get()(url)
    } else null }
    val reads = Executors.newSingleThreadExecutor { task -> Thread(task, "public-test-reads").apply { isDaemon = true } }
    val ui = Executors.newSingleThreadExecutor { task -> Thread(task, "public-test-ui").apply { isDaemon = true } }
    val connections = mutableListOf<PublicConnection>()
    val activities = mutableListOf<Activity>()
    val hosts = mutableListOf<RouteRecommendations>()
    fun connection(bytes: ByteArray, stage: String? = null, disconnect: Boolean = stage == "disconnect") =
        PublicConnection(bytes, stage, disconnect).also(connections::add)
    fun host(): Triple<Activity, RouteRecommendations, BinaryMessenger> {
        val activity = Activity().also(activities::add)
        val routes = RouteRecommendations(activity).also(hosts::add)
        val messenger = object : BinaryMessenger { }
        routes.register(messenger); routes.setForeground(true)
        return Triple(activity, routes, messenger)
    }
    fun invoke(messenger: BinaryMessenger, method: String, arguments: Any? = null): Reply = Reply().also {
        MethodChannel.invoke(messenger, method, arguments, it)
    }
    fun refresh(messenger: BinaryMessenger) = invoke(messenger, "refreshRecommendations")
    fun queueRecovered(messenger: BinaryMessenger) {
        val status = invoke(messenger, "recommendationStatus")
        repeat(3) { if (status.count == 0) Handler.runNext() }
        check(status.count == 1 && status.value?.get("busy") == false)
    }
    fun noCatalogue(activity: Activity) = check(!File(activity.filesDir, "route-recommendations.json").exists())
    try {
        when (scenario) {
            "telegram-open", "route-open" -> {
                val isTelegram = scenario.startsWith("telegram")
                val opening = CountDownLatch(1)
                val release = CountDownLatch(1)
                val remote = connection(if (isTelegram) proxy else envelope)
                opener.set { opening.countDown(); uninterruptible(release); remote }
                val routed = if (isTelegram) null else host()
                val result = routed?.let { refresh(it.third) }
                val fetched = if (isTelegram) reads.submit<Boolean> { try { telegram(); true } catch (_: Exception) { false } } else null
                try {
                    await(opening, "$scenario DNS/open")
                    SystemClock.advance(60_001)
                    if (isTelegram) { check(!fetched!!.get(2, TimeUnit.SECONDS)); reads.submit { }.get(2, TimeUnit.SECONDS) }
                    else {
                        Handler.runNext()
                        check(result!!.value?.get("errorCode") == "RECOMMENDATIONS_NETWORK_ERROR")
                        queueRecovered(routed!!.third); noCatalogue(routed.first)
                    }
                    check(release.count == 1L)
                } finally { release.countDown() }
                await(remote.workerCleaned, "late open cleanup")
                check(remote.responseReads.get() == 0)
            }
            "telegram-stream", "telegram-read", "telegram-close", "telegram-disconnect",
            "route-stream", "route-read", "route-close", "route-disconnect" -> {
                val isTelegram = scenario.startsWith("telegram")
                val stage = scenario.substringAfter('-')
                val remote = connection(if (isTelegram) proxy else envelope, stage)
                opener.set { remote }
                val routed = if (isTelegram) null else host()
                val result = routed?.let { refresh(it.third) }
                val fetched = if (isTelegram) reads.submit<Boolean> { try { telegram(); true } catch (_: Exception) { false } } else null
                await(if (stage == "disconnect") remote.disconnectEntered else remote.entered, scenario)
                SystemClock.advance(60_001)
                if (isTelegram) { check(!fetched!!.get(2, TimeUnit.SECONDS)); reads.submit { }.get(2, TimeUnit.SECONDS) }
                else {
                    Handler.runNext()
                    check(result!!.count == 1 && result.value?.get("errorCode") == "RECOMMENDATIONS_NETWORK_ERROR")
                    queueRecovered(routed!!.third); noCatalogue(routed.first)
                }
                check(if (stage == "disconnect") remote.disconnectRelease.count == 1L else remote.release.count == 1L)
                remote.releaseAll(); await(remote.workerCleaned, "late stream cleanup")
                routed?.let { noCatalogue(it.first) }
                Handler.drain(); result?.let { check(it.count == 1) }
                check(remote.disconnectThreads.none { it.startsWith("public-test-") })
            }
            "telegram-cancel" -> {
                val current = AtomicBoolean(true)
                val published = AtomicInteger()
                val remote = connection(proxy, "read", true)
                opener.set { remote }
                val result = reads.submit<Boolean> {
                    try { telegram { check(current.get()) }; published.incrementAndGet(); true }
                    catch (_: Exception) { false }
                }
                await(remote.entered, "Telegram read before invalidation")
                current.set(false)
                check(!result.get(2, TimeUnit.SECONDS)); reads.submit { }.get(2, TimeUnit.SECONDS)
                await(remote.disconnectEntered, "asynchronous disconnect")
                check(remote.release.count == 1L && remote.disconnectRelease.count == 1L)
                remote.releaseAll(); await(remote.workerCleaned, "cancelled Telegram cleanup")
                check(published.get() == 0)
                check(remote.disconnectThreads.none { it.startsWith("public-test-") })
            }
            "route-ui-cancel", "route-dispose", "route-optout" -> {
                val (activity, routes, messenger) = host()
                val remote = connection(envelope, if (scenario == "route-dispose") null else "read", true)
                opener.set { remote }
                val result = invoke(messenger, if (scenario == "route-optout") "refreshRecommendationsIfDue" else "refreshRecommendations")
                await(if (scenario == "route-dispose") remote.disconnectEntered else remote.entered, scenario)
                val setting = Reply()
                ui.submit {
                    when (scenario) {
                        "route-dispose" -> routes.dispose()
                        "route-optout" -> MethodChannel.invoke(messenger, "setAutoUpdateEnabled", mapOf("enabled" to false), setting)
                        else -> routes.setForeground(false)
                    }
                }.get(2, TimeUnit.SECONDS)
                if (scenario != "route-dispose") Handler.runNext()
                check(result.count == 1 && result.value?.get("errorCode") == "RECOMMENDATIONS_INTERRUPTED")
                if (scenario == "route-optout") {
                    Handler.runNext(); check(setting.count == 1 && setting.value?.get("autoUpdateEnabled") == false)
                    val saved = RecommendationAutomationStore.decode(File(activity.filesDir, "route-recommendations-settings.bin").readBytes())
                    check(!saved.enabled && saved.succeededAtMillis == null)
                }
                queueRecovered(if (scenario == "route-dispose") host().third else messenger)
                await(remote.disconnectEntered, "asynchronous route disconnect")
                check(remote.disconnectRelease.count == 1L)
                remote.releaseAll(); await(remote.workerCleaned, "cancelled route cleanup")
                Handler.drain(); check(result.count == 1); noCatalogue(activity)
                check(remote.disconnectThreads.none { it.startsWith("public-test-") })
            }
            "telegram-admission", "route-admission" -> {
                val isTelegram = scenario.startsWith("telegram")
                val stuck = (1..2).map { connection(if (isTelegram) proxy else envelope, "stream") }
                for (remote in stuck) {
                    opener.set { remote }
                    val result = if (isTelegram) null else refresh(host().third)
                    val fetched = if (isTelegram) reads.submit<Boolean> { try { telegram(); true } catch (_: Exception) { false } } else null
                    await(remote.entered, "occupied transport")
                    SystemClock.advance(60_001)
                    if (isTelegram) check(!fetched!!.get(2, TimeUnit.SECONDS))
                    else { Handler.runNext(); check(result!!.value?.get("errorCode") == "RECOMMENDATIONS_NETWORK_ERROR") }
                }
                val extra = AtomicInteger()
                opener.set { extra.incrementAndGet(); error("Unbounded transport") }
                val routed = if (isTelegram) null else host()
                if (isTelegram) {
                    val failure = reads.submit<BoundedNetworkFailure.Kind?> {
                        try { telegram(); null } catch (error: BoundedNetworkFailure) { error.kind }
                    }.get(2, TimeUnit.SECONDS)
                    check(failure == BoundedNetworkFailure.Kind.BUSY)
                    reads.submit { }.get(2, TimeUnit.SECONDS)
                } else {
                    val failure = refresh(routed!!.third); Handler.runNext()
                    check(failure.value?.get("errorCode") == "RECOMMENDATIONS_BUSY")
                    queueRecovered(routed.third)
                }
                check(extra.get() == 0)
                stuck.forEach { it.releaseAll(); await(it.workerCleaned, "occupied worker cleanup") }
                opener.set { connection(if (isTelegram) proxy else envelope) }
                val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (true) {
                    if (isTelegram) {
                        try { check(telegram().startsWith("tg://proxy?")); break }
                        catch (failure: BoundedNetworkFailure) { check(failure.kind == BoundedNetworkFailure.Kind.BUSY) }
                    } else {
                        val result = refresh(routed!!.third); Handler.runNext()
                        if (result.value?.get("errorCode") == null) { check((result.value?.get("rulesVersion") as Int) > 0); break }
                        check(result.value?.get("errorCode") == "RECOMMENDATIONS_BUSY")
                    }
                    check(System.nanoTime() < until); Thread.yield()
                }
            }
            "normal" -> {
                opener.set { connection(proxy) }
                check(reads.submit<String> { telegram() }.get(2, TimeUnit.SECONDS).startsWith("tg://proxy?"))
                val (activity, _, messenger) = host()
                opener.set { connection(envelope) }
                val result = refresh(messenger); Handler.runNext()
                check(result.count == 1 && result.value?.get("errorCode") == null)
                check((result.value?.get("rulesVersion") as Int) > 0)
                check(File(activity.filesDir, "route-recommendations.json").readBytes().contentEquals(envelope))
            }
            else -> error("Unknown regression")
        }
        println("PASS: $scenario")
    } finally {
        connections.forEach { it.releaseAll() }
        hosts.forEach { it.dispose() }
        reads.shutdownNow(); ui.shutdownNow()
        val field = RouteRecommendations::class.java.getDeclaredField("io").apply { isAccessible = true }
        (field.get(null) as ExecutorService).shutdownNow()
        reads.awaitTermination(3, TimeUnit.SECONDS); ui.awaitTermination(3, TimeUnit.SECONDS)
        (field.get(null) as ExecutorService).awaitTermination(3, TimeUnit.SECONDS)
        Handler.drain(); activities.forEach { it.filesDir.deleteRecursively() }; SystemClock.reset()
    }
}
