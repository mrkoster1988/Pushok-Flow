package shop.pushok.flow

import android.app.Activity
import android.os.Handler
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.security.cert.Certificate
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLPeerUnverifiedException

/** The production bridge, downloader, feed parser and catalog; only Android/I/O are fixtures. */
private class Reply : MethodChannel.Result {
    var completions = 0
    var value: Any? = null
    var code: String? = null
    override fun success(value: Any?) { check(++completions == 1); this.value = value }
    override fun error(code: String, message: String?, details: Any?) {
        check(++completions == 1); this.code = code; check(details == null)
    }
    override fun notImplemented() = error("Unexpected bridge method", null, null)
    fun status(): Map<*, *> { check(code == null) { "Unexpected status error: $code" }; return value as Map<*, *> }
}

private fun executor(name: String) = ProfileSubscriptions::class.java.getDeclaredField(name)
    .apply { isAccessible = true }.get(null) as ExecutorService

private fun drainUntil(done: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
    while (!done()) { check(System.nanoTime() < deadline) { "Coordinator did not finish" }; Handler.runNext() }
}

private fun config(number: Int) =
    "vless://00000000-0000-4000-8000-${number.toString().padStart(12, '0')}@endpoint.example:443?security=tls&type=tcp#Server$number"
private fun feed(vararg numbers: Int) = SubscriptionFeed.parse(numbers.joinToString("\n", transform = ::config).toByteArray())

private fun managedBody(number: Int, revision: Long = 1, state: String = "active",
    expirySeconds: Long = 4_102_444_800L, version: Int = 1): String {
    val raw = "[Interface]\nPrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=\n" +
        "Address = 10.77.0.2/32\nDNS = 1.1.1.1\n[Peer]\n" +
        "PublicKey = AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI=\n" +
        "Endpoint = 203.0.113.10:${51820 + number}\nAllowedIPs = 0.0.0.0/0, ::/0\n"
    val encoded = raw.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
    val endpoints = if (version == 2) ",\"endpoint_candidates\":[]" else ""
    val entries = if (state == "active") "[{\"id\":\"primary\",\"name\":\"Основной\",\"protocol\":\"wireguard\",\"config\":\"$encoded\"$endpoints}]" else "[]"
    return "{\"schema\":\"pushok-flow-subscription\",\"version\":$version,\"revision\":$revision," +
        "\"state\":\"$state\",\"expires_at\":$expirySeconds,\"profiles\":$entries}"
}

private class ResponseSpec(
    val status: Int = 200,
    val body: String = config(100),
    val length: Long = -1,
    val location: String? = null,
    val onStatus: () -> Unit = {},
    val onDisconnect: () -> Unit = {},
)

private class Fixture(count: Int = 2, var gateCode: String? = null, managed: Boolean = false,
    val activity: Activity = Activity(), val store: SecureWireGuardStore = SecureWireGuardStore()) : AutoCloseable {
    val messenger = object : BinaryMessenger {}
    val responses = (1..count).associateWith { ResponseSpec(body =
        if (managed) managedBody(100 + it, revision = 2) else config(100 + it)) }.toMutableMap()
    val opened = Collections.synchronizedList(mutableListOf<Int>())
    val ids: List<String>
    val originalWrites: Int
    val bridge = ProfileSubscriptions(activity, store) { action, completed ->
        val code = gateCode
        if (code == null) { action(); completed(null) } else completed(code)
    }

    init {
        ids = (1..count).map { number ->
            store.importSubscription("Подписка $number", "https://provider$number.example/sub/private-token-$number",
                if (managed) SubscriptionFeed.parse(managedBody(number).toByteArray()) else feed(number), 0)
        }
        originalWrites = store.writes
        val downloaderField = ProfileSubscriptions::class.java.getDeclaredField("downloader")
            .apply { isAccessible = true }
        val productionDownloader = downloaderField.get(bridge) as SubscriptionDownloader
        @Suppress("UNCHECKED_CAST")
        val productionClock = SubscriptionDownloader::class.java.getDeclaredField("elapsedMs")
            .apply { isAccessible = true }.get(productionDownloader) as () -> Long
        @Suppress("UNCHECKED_CAST")
        val productionEpoch = SubscriptionDownloader::class.java.getDeclaredField("endpointClock")
            .apply { isAccessible = true }.get(productionDownloader) as () -> ManagedEndpointClockSample?
        val downloader = SubscriptionDownloader(
            resolve = { arrayOf(InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))) },
            open = { url -> connection(url) },
            elapsedMs = productionClock,
            network = BoundedNetworkPool("subscription-coordinator-test"),
            endpointClock = productionEpoch,
        )
        downloaderField.set(bridge, downloader)
        bridge.register(messenger)
        bridge.setForeground(true)
    }

    private fun connection(target: URL): HttpsURLConnection {
        val number = if (target.host == "pushok.shop") 100
            else target.host.removePrefix("provider").substringBefore('.').toInt()
        opened.add(number)
        val spec = responses.getValue(number)
        return object : HttpsURLConnection(target) {
            override fun connect() {}
            override fun disconnect() = spec.onDisconnect()
            override fun usingProxy() = false
            override fun getResponseCode(): Int {
                check(getRequestProperty("X-Pushok-Flow-Feed-Version") == "3")
                spec.onStatus(); return spec.status
            }
            override fun getContentLengthLong() = spec.length
            override fun getContentEncoding(): String? = null
            override fun getHeaderField(name: String?): String? = if (name == "Location") spec.location else null
            override fun getCipherSuite() = "TEST"
            override fun getLocalCertificates(): Array<Certificate>? = null
            override fun getServerCertificates(): Array<Certificate> = emptyArray()
            override fun getInputStream() = ByteArrayInputStream(spec.body.replace("NONCE_FROM_REQUEST",
                getRequestProperty("X-Pushok-Flow-Request-Nonce") ?: "").toByteArray())
        }
    }

    fun start(method: String, args: Any? = null) = Reply().also {
        MethodChannel.invoke(messenger, method, args, it)
    }
    fun invoke(method: String, args: Any? = null) = start(method, args).also {
        drainUntil { it.completions == 1 }
    }
    fun status() = invoke("status").status()
    fun errors(status: Map<*, *> = status()): Map<*, *> = status["refreshErrors"] as Map<*, *>
    fun profiles(id: String): List<String> {
        val metadata = store.catalogStore.metadata()["profiles"] as List<*>
        return metadata.map { it as Map<*, *> }.filter { it["subscriptionId"] == id }
            .map { store.catalogStore.load(it["id"] as String)!! }
    }
    override fun close() {
        bridge.dispose()
        executor("network").submit {}.get(3, TimeUnit.SECONDS)
        executor("reads").submit {}.get(3, TimeUnit.SECONDS)
        Handler.clearForTest()
    }
}

private fun actualCoordinatorKeepsOneClockAcrossSleep() {
    val previousOffset = android.os.SystemClock.sleepOffsetMs
    try {
        Fixture(count = 1, managed = true).use { f ->
            val candidates = "[{\"id\":\"primary\",\"version\":1,\"family\":4,\"address\":\"8.8.8.8\",\"port\":51821}," +
                "{\"id\":\"alternate\",\"version\":1,\"family\":6,\"address\":\"2606:4700:4700::1111\",\"port\":51821}]"
            val body = managedBody(1, version = 2).replace("\"version\":2", "\"version\":3")
                .replace("\"endpoint_candidates\":[]", "\"endpoint_candidates\":$candidates,\"endpoint_candidates_valid_until\":4102444779")
                .dropLast(1) + ",\"generated_at\":4102444600,\"request_nonce\":\"NONCE_FROM_REQUEST\"}"
            f.responses[1] = ResponseSpec(body = body)
            val selected = f.store.metadata()["activeProfileId"] as String
            f.invoke("refreshSubscription", mapOf("id" to f.ids.single())).status()
            val config = f.store.load(selected)!!
            val proof = checkNotNull(f.store.catalogStore.endpointLease(selected, config)) {
                "The production coordinator mixed uptime/nanoTime with elapsedRealtime or lost its HTTPS receipt"
            }
            check(proof.fresh(AndroidEndpointClock.sample()))
            android.os.SystemClock.sleepOffsetMs += 180_000
            check(!proof.fresh(AndroidEndpointClock.sample()))
            check(f.store.load(selected) == config) // sleep expires metadata, never the offline primary profile
            f.store.catalogStore.validateActive(selected, config)
        }
    } finally { android.os.SystemClock.sleepOffsetMs = previousOffset }
}

private fun connectPreflightUpdatesOrUsesOnlyAnUnexpiredNetworkCache() {
    Fixture(managed = true).use { f ->
        val id = f.store.metadata()["activeProfileId"] as String
        FlowShopBridgeClient.requests = 0
        f.invoke("prepareConnection", mapOf("profileId" to id)).status()
        check(f.opened == listOf(1))
        check(f.store.metadata()["activeProfileId"] == id)
        check(f.store.load(id)!!.contains("Endpoint = 203.0.113.10:51921"))
        check(f.store.subscriptionRecords().first().revision == 2L)
        check(f.store.subscriptionRecords().first().expiresAt == 4_102_444_800_000L)
        check(FlowShopBridgeClient.requests == 0) // No repeated Telegram ticket/authentication.
    }
    Fixture(managed = true).use { f ->
        val id = f.store.metadata()["activeProfileId"] as String
        val previous = f.store.load(id)
        f.responses[1] = ResponseSpec(status = 503)
        f.invoke("prepareConnection", mapOf("profileId" to id)).status()
        check(f.store.load(id) == previous && f.store.writes == f.originalWrites)
        check(f.errors()[f.ids[0]] == "SUBSCRIPTION_NETWORK_ERROR")
    }
    Fixture(managed = true).use { f ->
        val id = f.store.metadata()["activeProfileId"] as String
        f.store.refreshFailure = SubscriptionFailure("SUBSCRIPTION_NETWORK_ERROR")
        check(f.invoke("prepareConnection", mapOf("profileId" to id)).code == "SUBSCRIPTION_NETWORK_ERROR")
        check(f.store.writes == f.originalWrites) // A storage failure cannot masquerade as an offline cache hit.
    }
    for ((expected, response) in listOf(
        "SUBSCRIPTION_AUTH_REQUIRED" to ResponseSpec(status = 403),
        "SUBSCRIPTION_AUTH_REQUIRED" to ResponseSpec(status = 410),
        "SUBSCRIPTION_INVALID" to ResponseSpec(body = managedBody(200, revision = 1)),
        "SUBSCRIPTION_INVALID" to ResponseSpec(body = "not a managed feed"),
    )) Fixture(managed = true).use { f ->
        val id = f.store.metadata()["activeProfileId"] as String
        val previous = f.store.load(id)
        f.responses[1] = response
        check(f.invoke("prepareConnection", mapOf("profileId" to id)).code == expected)
        if (expected == "SUBSCRIPTION_AUTH_REQUIRED") {
            check(f.store.subscriptionRecords().first().accessDenied)
            check((runCatching { f.store.load(id) }.exceptionOrNull() as ProfileCatalogFailure).code == "SUBSCRIPTION_REVOKED")
            check(f.store.writes == f.originalWrites + 1)
        } else check(f.store.load(id) == previous && f.store.writes == f.originalWrites)
    }
    Fixture(managed = true).use { f ->
        val id = f.store.metadata()["activeProfileId"] as String
        f.store.refreshSubscription(f.ids[0], f.store.subscriptionRecords().first().url,
            SubscriptionFeed.parse(managedBody(1, revision = 2, expirySeconds = 1).toByteArray()), 0)
        f.responses[1] = ResponseSpec(status = 503)
        check(f.invoke("prepareConnection", mapOf("profileId" to id)).code == "SUBSCRIPTION_NETWORK_ERROR")
        // A later actual renewal is fetched before the encrypted-store expiry gate.
        f.responses[1] = ResponseSpec(body = managedBody(1, revision = 3))
        f.invoke("prepareConnection", mapOf("profileId" to id)).status()
        check(f.store.load(id) != null)
    }
    for (state in listOf("expired", "revoked")) Fixture(managed = true).use { f ->
        val id = f.store.metadata()["activeProfileId"] as String
        f.responses[1] = ResponseSpec(body = managedBody(1, revision = 2, state = state))
        check(f.invoke("prepareConnection", mapOf("profileId" to id)).code == "SUBSCRIPTION_${state.uppercase()}")
        check(f.store.subscriptionRecords().first().state == state)
        check(f.opened == listOf(1)) // No pivot into the other subscription when the original was revoked.
    }
    Fixture(managed = true).use { f ->
        val id = f.store.metadata()["activeProfileId"] as String
        val other = (f.store.metadata()["profiles"] as List<*>).map { it as Map<*, *> }
            .first { it["subscriptionId"] == f.ids[1] }["id"] as String
        f.responses[1] = ResponseSpec(body = managedBody(101, revision = 2), onStatus = {
            f.store.catalogStore.select(other)
        })
        check(f.invoke("prepareConnection", mapOf("profileId" to id)).code == "PROFILE_CHANGED")
        check(f.store.metadata()["activeProfileId"] == other)
        check(f.store.subscriptionRecords().first().revision == 1L)
    }
}

private fun partialRefreshContinues() {
    Fixture().use { f ->
        f.responses[1] = ResponseSpec(status = 401)
        val result = f.invoke("refreshDue")
        check(f.opened == listOf(1, 2)) { "A provider failure starved the next subscription" }
        val status = result.status()
        check(status["errorCode"] == null && status["busy"] == false)
        check(f.errors(status) == mapOf(f.ids[0] to "SUBSCRIPTION_AUTH_REQUIRED"))
        check(f.profiles(f.ids[0]) == listOf(config(1)))
        check(f.profiles(f.ids[1]) == listOf(config(102)))
        check(f.store.writes == f.originalWrites + 1)
        val records = f.store.subscriptionRecords()
        check(records[0].updatedAt == 0L && records[1].updatedAt > 0)
        check(f.activity.preferences.getLong("attempt_${f.ids[0]}", 0) > 0)
        check(f.activity.preferences.getLong("attempt_${f.ids[1]}", 0) > 0)
        check(!status.toString().contains("private-token") && !status.toString().contains("vless://"))
        // Neither a status read nor a cooldown-only automatic pass erases the failed provider.
        check(f.errors(f.invoke("refreshDue").status()) == f.errors(status))
        check(f.opened == listOf(1, 2) && f.store.writes == f.originalWrites + 1)
        // A later due pass still reaches the healthy provider after the bad provider is due again.
        f.activity.preferences.edit().putLong("attempt_${f.ids[0]}", 0)
            .putLong("attempt_${f.ids[1]}", 0).commit()
        val second = records[1]
        f.store.refreshSubscription(second.id, second.url, feed(102), 0)
        f.invoke("refreshDue").status()
        check(f.opened == listOf(1, 2, 1, 2))
    }
}

private fun providerFailuresAreBoundedAndPreserveProfiles() {
    val cases = mapOf(
        "SUBSCRIPTION_URL_INVALID" to ResponseSpec(status = 302, location = "https://127.0.0.1/private"),
        "SUBSCRIPTION_INVALID" to ResponseSpec(body = "%invalid%"),
        "SUBSCRIPTION_TOO_LARGE" to ResponseSpec(length = SubscriptionPolicy.MAX_BYTES + 1L),
        "SUBSCRIPTION_EMPTY" to ResponseSpec(body = ""),
        "SUBSCRIPTION_UNSUPPORTED" to ResponseSpec(body = "{\"unsupported\":true}"),
        "SUBSCRIPTION_NETWORK_ERROR" to ResponseSpec(status = 503),
        "SUBSCRIPTION_TLS_ERROR" to ResponseSpec(onStatus = {
            throw IOException("private-token transport", SSLPeerUnverifiedException("private-token certificate"))
        }),
        "SUBSCRIPTION_AUTH_REQUIRED" to ResponseSpec(status = 403),
    )
    for ((code, response) in cases) Fixture().use { f ->
        f.responses[1] = response
        val status = f.invoke("refreshDue").status()
        check(f.opened == listOf(1, 2))
        check(f.errors(status) == mapOf(f.ids[0] to code))
        check(f.profiles(f.ids[0]) == listOf(config(1)))
        check(f.profiles(f.ids[1]) == listOf(config(102)))
    }
    Fixture().use { f ->
        f.responses[1] = ResponseSpec(onStatus = {
            throw SSLPeerUnverifiedException("private-token certificate")
        })
        val result = f.invoke("refreshSubscription", mapOf("id" to f.ids[0]))
        check(result.code == "SUBSCRIPTION_TLS_ERROR")
        check(f.errors() == mapOf(f.ids[0] to "SUBSCRIPTION_TLS_ERROR"))
        check(f.store.writes == f.originalWrites)
        check(f.profiles(f.ids[0]) == listOf(config(1)) && f.profiles(f.ids[1]) == listOf(config(2)))
        // A failed new import cannot create a subscription or replace either saved list.
        f.responses[3] = ResponseSpec(onStatus = {
            throw SSLPeerUnverifiedException("private-token certificate")
        })
        val imported = f.invoke("importSubscription", mapOf(
            "name" to "New provider", "url" to "https://provider3.example/sub/private-token-3"))
        check(imported.code == "SUBSCRIPTION_TLS_ERROR")
        check(f.store.subscriptionRecords().map { it.id } == f.ids)
        check(f.store.writes == f.originalWrites)
        check(f.errors() == mapOf(f.ids[0] to "SUBSCRIPTION_TLS_ERROR"))
        check(f.profiles(f.ids[0]) == listOf(config(1)) && f.profiles(f.ids[1]) == listOf(config(2)))
        // After the provider is corrected, a normal verified refresh clears only its error.
        f.responses[1] = ResponseSpec(body = config(111))
        check(f.errors(f.invoke("refreshSubscription", mapOf("id" to f.ids[0])).status()).isEmpty())
        check(f.profiles(f.ids[0]) == listOf(config(111)) && f.profiles(f.ids[1]) == listOf(config(2)))
        check(f.opened == listOf(1, 3, 1) && f.store.writes == f.originalWrites + 1)
    }
    Fixture(5).use { f ->
        for (number in 1..5) f.responses[number] = ResponseSpec(status = 503)
        val status = f.invoke("refreshDue").status()
        check(f.opened == listOf(1, 2, 3, 4, 5))
        check(f.errors(status) == f.ids.associateWith { "SUBSCRIPTION_NETWORK_ERROR" })
        check(f.store.writes == f.originalWrites)
        for (number in 1..5) check(f.profiles(f.ids[number - 1]) == listOf(config(number)))
        check(f.errors(f.invoke("refreshDue").status()) == f.errors(status) && f.opened.size == 5)
    }
}

private fun manualRecoveryAndDeletionOnlyClearTheirOwnErrors() {
    Fixture(3).use { f ->
        for (number in 1..3) f.responses[number] = ResponseSpec(status = 401)
        f.invoke("refreshDue").status()
        f.responses[1] = ResponseSpec(body = config(111))
        val status = f.invoke("refreshSubscription", mapOf("id" to f.ids[0])).status()
        check(f.errors(status) == f.ids.drop(1).associateWith { "SUBSCRIPTION_AUTH_REQUIRED" })
        check(f.profiles(f.ids[0]) == listOf(config(111)))
        f.responses[2] = ResponseSpec(body = "%bad%")
        check(f.invoke("refreshSubscription", mapOf("id" to f.ids[1])).code == "SUBSCRIPTION_INVALID")
        check(f.errors() == mapOf(f.ids[1] to "SUBSCRIPTION_INVALID", f.ids[2] to "SUBSCRIPTION_AUTH_REQUIRED"))
        val deleted = f.invoke("deleteSubscription", mapOf("id" to f.ids[1])).status()
        check(f.errors(deleted) == mapOf(f.ids[2] to "SUBSCRIPTION_AUTH_REQUIRED"))
        check(f.activity.preferences.getLong("attempt_${f.ids[1]}", 0) == 0L)
        // Catalog changes outside this bridge cannot retain errors for missing IDs.
        f.store.deleteSubscription(f.ids[2])
        check(f.errors().isEmpty())
        f.invoke("setAutomaticUpdates", mapOf("enabled" to false)).status()
        f.responses[1] = ResponseSpec(body = config(112))
        val manual = f.invoke("refreshSubscription", mapOf("id" to f.ids[0])).status()
        check(manual["automaticUpdatesEnabled"] == false && f.profiles(f.ids[0]) == listOf(config(112)))
    }
}

private fun globalFailuresStopTheBatch() {
    for (code in listOf("VPN_ACTIVE", "VPN_BUSY", "VPN_STATE_UNAVAILABLE", "SUBSCRIPTION_BUSY")) {
        Fixture(gateCode = code).use { f ->
            check(f.invoke("refreshDue").code == code)
            check(f.opened.isEmpty() && f.store.writes == f.originalWrites)
            check(f.errors().isEmpty())
            check(f.activity.preferences.getLong("attempt_${f.ids[0]}", 0) == 0L)
        }
    }
    Fixture().use { f ->
        f.activity.preferences.failWrites = true
        check(f.invoke("refreshDue").code == "SUBSCRIPTION_STORE_FAILED")
        check(f.opened.isEmpty() && f.store.writes == f.originalWrites && f.errors().isEmpty())
    }
    // Even a code that is safe when produced by a provider is fatal when produced by storage.
    for (failure in listOf(SubscriptionFailure("SUBSCRIPTION_INVALID"), SubscriptionFailure("SUBSCRIPTION_CHANGED"),
        IllegalStateException("synthetic private-token must never escape"))) Fixture().use { f ->
        f.store.refreshFailure = failure
        val expected = if (failure is SubscriptionFailure) failure.code else "SUBSCRIPTION_UNAVAILABLE"
        check(f.invoke("refreshDue").code == expected)
        check(f.opened == listOf(1) && f.store.writes == f.originalWrites && f.errors().isEmpty())
    }
    Fixture().use { f ->
        repeat(18) { f.store.catalogStore.save("manual-$it", name = "Manual $it", createNew = true) }
        f.responses[1] = ResponseSpec(body = config(101) + "\n" + config(201))
        val before = f.store.writes
        check(f.invoke("refreshDue").code == "PROFILE_LIMIT_REACHED")
        check(f.opened == listOf(1) && f.store.writes == before && f.errors().isEmpty())
    }
    Fixture().use { f ->
        f.store.failWrites = true
        check(f.invoke("refreshDue").code == "PROFILE_STORE_UNAVAILABLE")
        check(f.opened == listOf(1))
    }
    Fixture().use { f ->
        f.responses[1] = ResponseSpec(onStatus = { f.store.deleteSubscription(f.ids[0]) })
        check(f.invoke("refreshDue").code == "SUBSCRIPTION_NOT_FOUND")
        check(f.opened == listOf(1) && f.errors().isEmpty())
    }
    Fixture().use { f ->
        f.responses[1] = ResponseSpec(status = 401, onStatus = {
            f.store.replaceUrlForTest(f.ids[0], "https://provider1.example/new-private-token")
        })
        check(f.invoke("refreshDue").code == "SUBSCRIPTION_CHANGED")
        check(f.opened == listOf(1) && f.errors().isEmpty())
    }
    Fixture().use { f ->
        f.responses[1] = ResponseSpec(status = 401)
        f.responses[2] = ResponseSpec(status = 503)
        f.invoke("refreshDue").status()
        f.store.replaceUrlForTest(f.ids[0], "https://provider1.example/new-private-token")
        check(f.errors() == mapOf(f.ids[1] to "SUBSCRIPTION_NETWORK_ERROR"))
    }
}

private fun interruptionBetweenProvidersStopsFurtherTraffic() {
    for (turnOff in listOf(false, true)) Fixture().use { f ->
        f.responses[1] = ResponseSpec(status = 401)
        val refresh = f.start("refreshDue")
        Handler.runNext() // Authorize the first provider.
        val next = Handler.takeNextForTest() // The second provider's authoritative gate is queued.
        val off = if (turnOff) f.start("setAutomaticUpdates", mapOf("enabled" to false)) else null
        if (!turnOff) f.bridge.setForeground(false)
        next.run()
        drainUntil { refresh.completions == 1 && (off == null || off.completions == 1) }
        check(refresh.code == "SUBSCRIPTION_INTERRUPTED")
        check(f.opened == listOf(1) && f.store.writes == f.originalWrites)
        check(f.activity.preferences.getLong("attempt_${f.ids[1]}", 0) == 0L)
        if (turnOff) {
            check(!f.activity.preferences.getBoolean("enabled", true))
            f.invoke("refreshDue").status()
            check(f.opened == listOf(1))
        }
    }
}

private fun cancellationDominatesABlockedProviderFailure() {
    for (action in listOf("off", "pause", "dispose")) Fixture().use { f ->
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val departed = CountDownLatch(1)
        f.responses[1] = ResponseSpec(status = 401, onDisconnect = {
            entered.countDown()
            try {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
                while (release.count > 0) {
                    check(System.nanoTime() < deadline)
                    try { release.await(20, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
                }
            } finally { departed.countDown() }
        })
        val refresh = f.start("refreshDue")
        Handler.runNext()
        check(entered.await(2, TimeUnit.SECONDS))
        try {
            val off = if (action == "off") f.start("setAutomaticUpdates", mapOf("enabled" to false)) else null
            if (action == "pause") f.bridge.setForeground(false)
            if (action == "dispose") f.bridge.dispose()
            drainUntil { refresh.completions == 1 && (off == null || off.completions == 1) }
            check(refresh.code == "SUBSCRIPTION_INTERRUPTED")
            check(f.opened == listOf(1) && f.store.writes == f.originalWrites)
            check(release.count == 1L && departed.count == 1L)
            if (action != "dispose") check(f.errors().isEmpty())
        } finally {
            release.countDown()
            check(departed.await(2, TimeUnit.SECONDS))
        }
    }
}

private fun mixedImportsAndRefreshesReportSkippedProfilesWithoutPartialFailures() {
    Fixture().use { f ->
        f.responses[3] = ResponseSpec(body = "vmess://synthetic\n" + config(3) + "\n" +
            config(4).replace("type=tcp", "type=xhttp"))
        val status = f.invoke("importSubscription", mapOf("name" to "Mixed",
            "url" to "https://provider3.example/sub/private-token-3")).status()
        val imported = f.store.subscriptionRecords().single { it.id !in f.ids }
        check(imported.skippedProfileCount == 2 && f.profiles(imported.id) == listOf(config(3)))
        val metadata = (status["subscriptions"] as List<*>).map { it as Map<*, *> }.single { it["id"] == imported.id }
        check(metadata["skippedProfileCount"] == 2 && metadata["profileCount"] == 1)
        check(!status.toString().contains("private-token") && !status.toString().contains("synthetic"))
        check(f.profiles(f.ids[0]) == listOf(config(1)) && f.profiles(f.ids[1]) == listOf(config(2)))
        val selected = (f.store.catalogStore.metadata()["profiles"] as List<*>).map { it as Map<*, *> }
            .single { it["subscriptionId"] == imported.id }["id"] as String
        f.store.catalogStore.select(selected)
        val writes = f.store.writes
        for ((code, body) in listOf(
            "SUBSCRIPTION_UNSUPPORTED" to "trojan://synthetic\nvmess://synthetic",
            "SUBSCRIPTION_INVALID" to config(30) + "\nvless://broken",
            "SUBSCRIPTION_INVALID" to config(30) + "\nnot a profile",
        )) {
            f.responses[3] = ResponseSpec(body = body)
            check(f.invoke("refreshSubscription", mapOf("id" to imported.id)).code == code)
            check(f.store.writes == writes && f.profiles(imported.id) == listOf(config(3)))
            check(f.store.catalogStore.metadata()["activeProfileId"] == selected)
            check(f.store.subscriptionRecords().single { it.id == imported.id }.skippedProfileCount == 2)
        }
        f.responses[3] = ResponseSpec(body = config(3))
        val clean = f.invoke("refreshSubscription", mapOf("id" to imported.id)).status()
        check(f.store.subscriptionRecords().single { it.id == imported.id }.skippedProfileCount == 0)
        check((clean["subscriptions"] as List<*>).map { it as Map<*, *> }
            .single { it["id"] == imported.id }["skippedProfileCount"] == 0)
        check(f.store.catalogStore.metadata()["activeProfileId"] == selected && f.errors(clean).isEmpty())
    }
}

private fun shopRequiresAnAccountAndCannotLeakOrDuplicateExistingSubscriptions() {
    Fixture().use { f ->
        val state = FlowAccountCoordinator.fixture
        val previous = state.current
        try {
            state.current = null
            FlowShopBridgeClient.requests = 0
            val oldWrites = f.store.writes
            val denied = f.invoke("syncShop")
            check(denied.code == "SHOP_LOGIN_REQUIRED")
            check(FlowShopBridgeClient.requests == 0)
            check(f.store.writes == oldWrites)

            state.current = FlowShopSessionLease("10000000-0000-4000-8000-000000000001",
                "pfa_" + "0".repeat(64))
            FlowShopBridgeClient.response = FlowShopBridgePolicy.Reply("disabled", null)
            val response = f.invoke("syncShop").status()
            check(response["shopSyncState"] == "disabled")
            check(FlowShopBridgeClient.requests == 1)
            check(f.store.writes == oldWrites)
            check(!response.toString().contains("pfa_"))
            check(!response.toString().contains("private-token"))

            val enabled = f.invoke("setShopAutoSync", mapOf("enabled" to true)).status()
            check(enabled["shopAutoSyncEnabled"] == true)
            val unlinked = f.invoke("unlinkShop").status()
            check(unlinked["shopSyncState"] == "idle")
            check(f.store.subscriptionRecords().size == f.ids.size)

            val binding = FlowShopBindingStore(f.activity)
            val account = "10000000-0000-4000-8000-000000000001"
            val address = "https://pushok.shop/shop/flow/wireguard/" + "X".repeat(43)
            binding.bind(account, address)
            check(binding.binding()?.accountId == account)
            binding.bind(account, address)
            try {
                binding.bind("10000000-0000-4000-8000-000000000002", address)
                error("Other Shop account replaced the previous owner")
            } catch (failure: FlowShopFailure) { check(failure.code == "SHOP_ACCOUNT_CHANGED") }
            check(!binding.binding().toString().contains(address))
            binding.unlink(f.store)
            check(binding.binding() == null)
        } finally {
            state.current = previous
            FlowShopBridgeClient.response = FlowShopBridgePolicy.Reply("disabled", null)
            FlowShopBridgeClient.requests = 0
        }
    }
}

private fun authenticatedCachedFeedMigratesAndKeepsAccountOwnership() {
    Fixture(managed = true).use { f ->
        val account = FlowAccountCoordinator.fixture
        val prior = account.current
        val owner = "10000000-0000-4000-8000-000000000001"
        val binding = FlowShopBindingStore(f.activity)
        val url = "https://provider1.example/sub/private-token-1"
        val selected = f.store.metadata()["activeProfileId"] as String
        try {
            account.current = FlowShopSessionLease(owner, "pfa_" + "0".repeat(64))
            binding.bind(owner, url)
            f.responses[1] = ResponseSpec(body = managedBody(1, version = 2))
            FlowShopBridgeClient.requests = 0
            check(f.invoke("syncShop").status()["shopSyncState"] == "active")
            check(FlowShopBridgeClient.requests == 0 && f.opened == listOf(1))
            check(f.store.subscriptionRecords().first().format == "wireguard-v2")
            check(f.store.metadata()["activeProfileId"] == selected)
            val config = f.store.load(selected)!!
            account.current = null
            val denied = runCatching { binding.requireConnectionAllowed(config, selected, f.store, account) }.exceptionOrNull()
            check(denied is FlowShopFailure && denied.code == "SHOP_LOGIN_REQUIRED")
            check(f.invoke("syncShop").code == "SHOP_LOGIN_REQUIRED")
            account.current = FlowShopSessionLease(owner, "pfa_" + "1".repeat(64), epoch = 2)
            f.responses[1] = ResponseSpec(body = managedBody(1, revision = 2, version = 2))
            f.invoke("syncShop").status()
            check(FlowShopBridgeClient.requests == 0 && f.store.subscriptionRecords().first().revision == 2L)
            account.current = FlowShopSessionLease("10000000-0000-4000-8000-000000000002", "pfa_" + "2".repeat(64))
            check(f.invoke("syncShop").code == "SHOP_ACCOUNT_CHANGED")
            f.invoke("unlinkShop").status()
            check(binding.binding() == null)
            check(f.store.subscriptionRecords().map { it.id } == listOf(f.ids[1]))
        } finally {
            account.current = prior
            FlowShopBridgeClient.requests = 0
        }
    }
}

private fun downloadedEntitlementWinsOverInitialActiveExchange() {
    val account = FlowAccountCoordinator.fixture
    val prior = account.current
    val owner = "10000000-0000-4000-8000-000000000001"
    val url = "https://pushok.shop/shop/flow/wireguard/" + "X".repeat(43)
    try {
        account.current = FlowShopSessionLease(owner, "pfa_" + "0".repeat(64))
        for ((providerState, expires, expected) in listOf(
            Triple("expired", 4_102_444_800L, "expired"),
            Triple("revoked", 4_102_444_800L, "revoked"),
            Triple("active", 1L, "expired"),
            Triple("active", 4_102_444_800L, "active"),
        )) Fixture(count = 0).use { f ->
            FlowShopBridgeClient.response = FlowShopBridgePolicy.Reply("active", url)
            f.responses[100] = ResponseSpec(body = managedBody(1,
                state = providerState, expirySeconds = expires))
            val status = f.invoke("syncShop").status()
            check(status["shopSyncState"] == expected) {
                "First Shop sync reported ${status["shopSyncState"]} for $providerState/$expires"
            }
            check(f.store.subscriptionRecords().single().state == providerState)
            check(f.opened == listOf(100))
        }

        Fixture(managed = true).use { f ->
            FlowShopBindingStore(f.activity).bind(owner, f.store.subscriptionRecords().first().url)
            f.responses[1] = ResponseSpec(body = managedBody(1, revision = 2, expirySeconds = 1))
            check(f.invoke("syncShop").status()["shopSyncState"] == "expired")
        }

        account.current = null
        Fixture(count = 0).use { f ->
            FlowShopBridgeClient.response = FlowShopBridgePolicy.Reply("active", url)
            f.responses[100] = ResponseSpec(body = managedBody(1, expirySeconds = 1))
            check(f.invoke("syncGuest").status()["shopSyncState"] == "expired")
            check(FlowShopBindingStore(f.activity).binding() == null)
        }
    } finally {
        account.current = prior
        FlowShopBridgeClient.response = FlowShopBridgePolicy.Reply("disabled", null)
        FlowShopBridgeClient.requests = 0
    }
}

private fun rememberedOwnerUsesOnlyAnExistingBoundFeed() {
    val account = FlowAccountCoordinator.fixture
    val previous = account.current
    val priorRemembered = account.remembered
    val owner = "10000000-0000-4000-8000-000000000001"
    fun remember() {
        account.current = null
        account.remembered = FlowShopConnectionLease(owner, 10)
        FlowShopBridgeClient.requests = 0
    }
    try {
        remember()
        Fixture(managed = true).use { f ->
            val source = f.store.subscriptionRecords().first()
            val profile = f.store.metadata()["activeProfileId"] as String
            FlowShopBindingStore(f.activity).bind(owner, source.url)
            f.invoke("syncShop").status()
            f.invoke("prepareConnection", mapOf("profileId" to profile)).status()
            check(FlowShopBridgeClient.requests == 0)
            check(f.store.subscriptionRecords().first().revision == 2L)
            // Network loss may reuse only a still-valid independently issued lease.
            f.responses[1] = ResponseSpec(status = 503)
            f.invoke("prepareConnection", mapOf("profileId" to profile)).status()
            check(FlowShopBridgeClient.requests == 0)
            FlowShopBindingStore(f.activity).requireConnectionAllowed(f.store.load(profile)!!,
                profile, f.store, account)
        }
        remember()
        Fixture(count = 0).use { f ->
            check(f.invoke("syncShop").code == "SHOP_LOGIN_REQUIRED")
            check(FlowShopBridgeClient.requests == 0 && f.store.writes == 0)
        }
        for (state in listOf("expired", "revoked")) {
            remember()
            Fixture(managed = true).use { f ->
                val source = f.store.subscriptionRecords().first()
                val profile = f.store.metadata()["activeProfileId"] as String
                FlowShopBindingStore(f.activity).bind(owner, source.url)
                f.responses[1] = ResponseSpec(body = managedBody(1, revision = 2, state = state))
                check(f.invoke("prepareConnection", mapOf("profileId" to profile)).code ==
                    "SUBSCRIPTION_${state.uppercase()}")
                check(f.store.subscriptionRecords().first().state == state)
            }
        }
        for (command in listOf("syncShop", "prepareConnection", "refreshSubscription", "refreshDue")) {
            remember()
            Fixture(managed = true).use { f ->
                val source = f.store.subscriptionRecords().first()
                val profile = f.store.metadata()["activeProfileId"] as String
                FlowShopBindingStore(f.activity).bind(owner, source.url)
                val writes = f.store.writes
                f.responses[1] = ResponseSpec(body = managedBody(101, revision = 2), onStatus = {
                    account.remembered = null // An explicit logout wins the in-flight request.
                })
                val result = f.invoke(command, when (command) {
                    "prepareConnection" -> mapOf("profileId" to profile)
                    "refreshSubscription" -> mapOf("id" to source.id)
                    else -> null
                })
                check(result.code == "SHOP_ACCOUNT_CHANGED")
                check(f.store.writes == writes && f.store.subscriptionRecords().first().revision == 1L)
                check(FlowShopBridgeClient.requests == 0)
            }
        }
        remember()
        Fixture(managed = true).use { f ->
            FlowShopBindingStore(f.activity).bind(owner, f.store.subscriptionRecords().first().url)
            account.remembered = FlowShopConnectionLease("10000000-0000-4000-8000-000000000002", 11)
            check(f.invoke("syncShop").code == "SHOP_ACCOUNT_CHANGED")
            check(f.opened.isEmpty() && FlowShopBridgeClient.requests == 0)
        }
    } finally {
        account.current = previous
        account.remembered = priorRemembered
        FlowShopBridgeClient.requests = 0
    }
}

private fun providerDenialSurvivesRestartUntilValidatedRefresh() {
    for (status in listOf(401, 403, 410)) {
        lateinit var disk: SecureWireGuardStore
        lateinit var selected: String
        lateinit var id: String
        lateinit var other: String
        lateinit var manual: String
        Fixture(managed = true).use { f ->
            disk = f.store
            selected = f.store.metadata()["activeProfileId"] as String
            id = f.ids[0]
            other = (f.store.metadata()["profiles"] as List<*>).map { it as Map<*, *> }
                .first { it["subscriptionId"] == f.ids[1] }["id"] as String
            f.store.catalogStore.save(config(900), name = "Manual", createNew = true)
            manual = (f.store.metadata()["profiles"] as List<*>).map { it as Map<*, *> }
                .first { it["subscriptionId"] == null }["id"] as String
            f.responses[1] = ResponseSpec(status = status)
            check(f.invoke("prepareConnection", mapOf("profileId" to selected)).code == "SUBSCRIPTION_AUTH_REQUIRED")
            check(f.store.subscriptionRecords().first().accessDenied)
        }
        Fixture(count = 0, store = SecureWireGuardStore(disk)).use { fresh ->
            check(fresh.errors().isEmpty()) // All Activity/session error memory is gone.
            check(fresh.store.subscriptionRecords().first().accessDenied)
            fresh.responses[1] = ResponseSpec(onStatus = { throw SocketTimeoutException("fixture") })
            check(fresh.invoke("prepareConnection", mapOf("profileId" to selected)).code == "SUBSCRIPTION_NETWORK_ERROR")
            check((runCatching { fresh.store.load(selected) }.exceptionOrNull() as ProfileCatalogFailure).code == "SUBSCRIPTION_REVOKED")
            check(fresh.store.load(other) != null && fresh.store.load(manual) == config(900))
            fresh.responses[1] = ResponseSpec(body = managedBody(200, revision = 1))
            check(fresh.invoke("refreshSubscription", mapOf("id" to id)).code == "SUBSCRIPTION_INVALID")
            check(fresh.store.subscriptionRecords().first().accessDenied)
            // The exact same valid provider revision restores access; denial did not fabricate a revision.
            fresh.responses[1] = ResponseSpec(body = managedBody(1, revision = 1))
            fresh.invoke("refreshSubscription", mapOf("id" to id)).status()
            check(!fresh.store.subscriptionRecords().first().accessDenied && fresh.store.load(selected) != null)
            fresh.responses[1] = ResponseSpec(status = 503)
            fresh.invoke("prepareConnection", mapOf("profileId" to selected)).status()
        }
    }
    val account = FlowAccountCoordinator.fixture
    val previous = account.current
    val remembered = account.remembered
    val owner = "10000000-0000-4000-8000-000000000001"
    try {
        account.current = null
        account.remembered = FlowShopConnectionLease(owner, 29)
        lateinit var disk: SecureWireGuardStore
        lateinit var activity: Activity
        Fixture(managed = true).use { f ->
            disk = f.store; activity = f.activity
            FlowShopBindingStore(f.activity).bind(owner, f.store.subscriptionRecords().first().url)
            f.invoke("syncShop").status()
            check(f.status()["shopSyncState"] == "active")
            f.responses[1] = ResponseSpec(status = 403)
            check(f.invoke("syncShop").code == "SUBSCRIPTION_AUTH_REQUIRED")
            check(f.status()["shopSyncState"] == "revoked")
        }
        Fixture(count = 0, store = SecureWireGuardStore(disk), activity = activity).use { f ->
            check(f.errors().isEmpty() && f.status()["shopSyncState"] == "revoked")
            f.responses[1] = ResponseSpec(body = managedBody(101, revision = 2))
            check(f.invoke("syncShop").status()["shopSyncState"] == "active")
            check(!f.store.subscriptionRecords().first().accessDenied)
        }
        account.remembered = null
        val guestUrl = "https://pushok.shop/shop/flow/wireguard/" + "G".repeat(43)
        FlowShopBridgeClient.response = FlowShopBridgePolicy.Reply("active", guestUrl)
        Fixture(count = 0).use { f ->
            f.responses[100] = ResponseSpec(body = managedBody(1))
            f.invoke("syncGuest").status()
            val selected = f.store.metadata()["activeProfileId"] as String
            f.responses[100] = ResponseSpec(status = 410)
            check(f.invoke("syncGuest").code == "SUBSCRIPTION_AUTH_REQUIRED")
            check(f.store.subscriptionRecords().single().accessDenied)
            Fixture(count = 0, store = SecureWireGuardStore(f.store)).use { restarted ->
                restarted.responses[100] = ResponseSpec(status = 503)
                check(restarted.invoke("prepareConnection", mapOf("profileId" to selected)).code == "SUBSCRIPTION_NETWORK_ERROR")
                check((runCatching { restarted.store.load(selected) }.exceptionOrNull() as ProfileCatalogFailure).code == "SUBSCRIPTION_REVOKED")
            }
        }
    } finally {
        account.current = previous; account.remembered = remembered
        FlowShopBridgeClient.response = FlowShopBridgePolicy.Reply("disabled", null)
    }
}

private fun statusReadsAreBoundedWithoutCancellingMutations() {
    Fixture().use { f ->
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        executor("reads").execute {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        try {
            check(entered.await(2, TimeUnit.SECONDS))
            val first = f.start("status")
            check(first.completions == 0)
            repeat(100) {
                val rejected = f.start("status")
                check(rejected.completions == 1 && rejected.code == "SUBSCRIPTION_STATE_UNAVAILABLE")
            }
            // The read-only admission does not reject, cancel or move a settings
            // mutation already using the original serial executor.
            val mutation = f.start("setAutomaticUpdates", mapOf("enabled" to false))
            check(mutation.completions == 0)
            check(f.activity.preferences.getBoolean("enabled", true))
            release.countDown()
            drainUntil { first.completions == 1 && mutation.completions == 1 }
            first.status()
            check(mutation.status()["automaticUpdatesEnabled"] == false)
            check(!f.activity.preferences.getBoolean("enabled", true))
            check(f.status()["automaticUpdatesEnabled"] == false)
        } finally { release.countDown() }
    }

    Fixture().use { original ->
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        executor("reads").execute {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        try {
            check(entered.await(2, TimeUnit.SECONDS))
            val first = original.start("status")
            original.bridge.dispose()
            check(first.completions == 1 && first.code == "SUBSCRIPTION_INTERRUPTED")
            Fixture().use { replacement ->
                // Destroying the original Activity completes its result, but
                // cannot free the admission of a native task still in the queue.
                val blocked = replacement.start("status")
                check(blocked.completions == 1 && blocked.code == "SUBSCRIPTION_STATE_UNAVAILABLE")
                release.countDown()
                executor("reads").submit {}.get(3, TimeUnit.SECONDS)
                replacement.status()
                check(first.completions == 1)
            }
        } finally { release.countDown() }
    }
}

fun main() {
    try {
        connectPreflightUpdatesOrUsesOnlyAnUnexpiredNetworkCache()
        shopRequiresAnAccountAndCannotLeakOrDuplicateExistingSubscriptions()
        authenticatedCachedFeedMigratesAndKeepsAccountOwnership()
        downloadedEntitlementWinsOverInitialActiveExchange()
        rememberedOwnerUsesOnlyAnExistingBoundFeed()
        partialRefreshContinues()
        providerFailuresAreBoundedAndPreserveProfiles()
        manualRecoveryAndDeletionOnlyClearTheirOwnErrors()
        globalFailuresStopTheBatch()
        interruptionBetweenProvidersStopsFurtherTraffic()
        cancellationDominatesABlockedProviderFailure()
        mixedImportsAndRefreshesReportSkippedProfilesWithoutPartialFailures()
        statusReadsAreBoundedWithoutCancellingMutations()
        actualCoordinatorKeepsOneClockAcrossSleep()
        providerDenialSurvivesRestartUntilValidatedRefresh()
        println("Actual subscription coordinator checks passed: 15 regression groups")
    } finally {
        for (name in listOf("network", "reads")) {
            executor(name).shutdownNow()
            check(executor(name).awaitTermination(3, TimeUnit.SECONDS))
        }
        Handler.clearForTest()
    }
}
