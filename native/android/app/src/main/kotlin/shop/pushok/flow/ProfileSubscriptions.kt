package shop.pushok.flow

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Explicit imports and opted-in checks while Flow is visible; never starts a tunnel. */
class ProfileSubscriptions(
    activity: Activity,
    private val store: SecureWireGuardStore,
    // MainActivity supplies its process-wide tunnel/profile operation gate and native DOWN check.
    private val commit: (action: () -> Unit, completed: (String?) -> Unit) -> Unit,
) {
    private val context = activity.applicationContext
    private val activityReference = WeakReference(activity)
    private val main = Handler(Looper.getMainLooper())
    private val settings = context.getSharedPreferences("flow_subscription_settings", Context.MODE_PRIVATE)
    private val lifecycleLock = Any()
    private val disposed = AtomicBoolean(false)
    private val foreground = AtomicBoolean(false)
    private val epoch = AtomicLong(0)
    private val downloader = SubscriptionDownloader(elapsedMs = SystemClock::elapsedRealtime,
        endpointClock = { AndroidEndpointClock.initialize(context) })
    private val shopBridge = FlowShopBridgeClient(context)
    private val shopBinding = FlowShopBindingStore(context)
    @Volatile private var shopSyncState: String = "idle"
    private val pendingResults = mutableSetOf<MethodChannel.Result>()
    private var channel: MethodChannel? = null
    @Volatile private var automatic = false
    @Volatile private var enabled = readEnabled()
    @Volatile private var errorCode: String? = null
    // Session-only outcomes, protected by lifecycleLock. Identity includes the private URL,
    // but the public snapshot contains only current IDs and constant error codes.
    private class RefreshError(val url: String, val code: String) {
        override fun toString() = "RefreshError(<redacted>)"
    }
    private val refreshErrors = mutableMapOf<String, RefreshError>()

    companion object {
        private val network = Executors.newSingleThreadExecutor()
        private val reads = Executors.newSingleThreadExecutor()
        // A Dart read deadline does not cancel queued/running native work. Keep
        // one snapshot admitted across Activity instances until that work ends.
        private val statusReadPending = AtomicBoolean(false)
        private val busy = AtomicBoolean(false)
        private var pendingDraft: SubscriptionLinks.Draft? = null
        private var pendingTicket: String? = null
        private var resolvingTicket: String? = null
        private var pendingAt = 0L
        private const val PENDING_LINK_TTL_MS = 10 * 60_000L
        private val PROVIDER_ERRORS = setOf("SUBSCRIPTION_URL_INVALID", "SUBSCRIPTION_INVALID",
            "SUBSCRIPTION_TOO_LARGE", "SUBSCRIPTION_EMPTY", "SUBSCRIPTION_UNSUPPORTED",
            "SUBSCRIPTION_NETWORK_ERROR", "SUBSCRIPTION_TLS_ERROR", "SUBSCRIPTION_AUTH_REQUIRED")
    }

    fun register(messenger: BinaryMessenger) {
        channel?.setMethodCallHandler(null)
        channel = MethodChannel(messenger, "shop.pushok.flow/subscriptions").also { registered ->
            registered.setMethodCallHandler { call, result ->
                when (call.method) {
                    "status" -> status(result)
                    "telegramProxyState" -> result.success(settings.getString("mtproxy_choice", "ready"))
                    "setTelegramProxyConfirmed" -> {
                        val state = if (call.arguments == true) "confirmed" else "ready"
                        if (settings.edit().putString("mtproxy_choice", state).commit()) result.success(true)
                        else failure(result,"SUBSCRIPTION_STORE_FAILED")
                    }
                    "openTelegramProxy" -> openTelegramProxy(result)
                    "hasTelegram" -> result.success(shopBridge.telegramAvailable())
                    "syncGuest" -> request(result) { operationEpoch ->
                        syncGuest(operationEpoch)
                    }
                    "syncShop" -> request(result) { operationEpoch ->
                        syncShop(operationEpoch)
                    }
                    "unlinkShop" -> request(result) { operationEpoch ->
                        guardedWrite(operationEpoch) {
                            // Deleting the local managed profile must NOT reimport it
                            // on the next account refresh. Disable auto-sync durably first.
                            if (!settings.edit().putBoolean("shop_auto_sync", false).commit()) {
                                throw SubscriptionFailure("SUBSCRIPTION_STORE_FAILED")
                            }
                            shopBinding.unlink(store)
                            shopSyncState = "idle"
                        }
                    }
                    "setShopAutoSync" -> {
                        val args = call.arguments as? Map<*, *>
                        val enabled = args?.get("enabled") as? Boolean
                        if (args?.keys != setOf("enabled") || enabled == null) {
                            failure(result, "SUBSCRIPTION_INVALID")
                        } else setShopAutoSync(enabled, result)
                    }
                    "takePendingLink" -> deliverPendingLink(result)
                    "openPushokAccount" -> openPushokLink(PushokExternalLinks.Destination.ACCOUNT, result)
                    "openPushokHub" -> openPushokLink(PushokExternalLinks.Destination.HUB, result)
                    "openSupport" -> openPushokLink(PushokExternalLinks.Destination.SUPPORT, result)
                    "openPushokShop" -> openPushokLink(PushokExternalLinks.Destination.SHOP, result)
                    "setAutomaticUpdates" -> {
                        val value = (call.arguments as? Map<*, *>)?.get("enabled") as? Boolean
                        if (value == null) failure(result, "SUBSCRIPTION_INVALID")
                        else setAutomaticUpdates(value, result)
                    }
                    "importSubscription" -> {
                        val args = call.arguments as? Map<*, *>
                        val name = args?.get("name") as? String
                        val url = args?.get("url") as? String
                        if (name == null || url == null) failure(result, "SUBSCRIPTION_INVALID")
                        else request(result) { operationEpoch ->
                            val validatedName = ProfileCatalogStore.normalizedName(name)
                            val normalizedUrl = SubscriptionPolicy.normalizeUrl(url)
                            if (store.subscriptionRecords().any { it.url == normalizedUrl }) {
                                throw SubscriptionFailure("SUBSCRIPTION_EXISTS")
                            }
                            guardedWrite(operationEpoch) { }
                            val response = downloader.fetch(normalizedUrl) { ensureActive(operationEpoch) }
                            val feed = try { SubscriptionFeed.parse(response.body, response.userInfo, response.title, response.endpointReceipt) }
                                finally { response.body.fill(0) }
                            guardedWrite(operationEpoch) {
                                store.importSubscription(validatedName, normalizedUrl, feed, System.currentTimeMillis())
                            }
                        }
                    }
                    "prepareConnection" -> {
                        val id = (call.arguments as? Map<*, *>)?.get("profileId") as? String
                        if (id == null || !ProfileCatalogStore.validId(id)) failure(result, "SUBSCRIPTION_NOT_FOUND")
                        else request(result) { operationEpoch -> prepareConnection(id, operationEpoch) }
                    }
                    "refreshSubscription" -> {
                        val id = (call.arguments as? Map<*, *>)?.get("id") as? String
                        if (id == null || !ProfileCatalogStore.validId(id)) failure(result, "SUBSCRIPTION_NOT_FOUND")
                        else request(result) { operationEpoch ->
                            val record = store.subscriptionRecords().firstOrNull { it.id == id }
                                ?: throw SubscriptionFailure("SUBSCRIPTION_NOT_FOUND")
                            refresh(record, operationEpoch)
                        }
                    }
                    "deleteSubscription" -> {
                        val id = (call.arguments as? Map<*, *>)?.get("id") as? String
                        if (id == null || !ProfileCatalogStore.validId(id)) failure(result, "SUBSCRIPTION_NOT_FOUND")
                        else request(result) { operationEpoch ->
                            guardedWrite(operationEpoch) {
                                val binding = shopBinding.binding()
                                val linked = binding != null && store.subscriptionRecords().any {
                                    it.id == id && FlowShopBindingStore.fingerprint(it.url) == binding.urlHash
                                }
                                if (linked) {
                                    if (!settings.edit().putBoolean("shop_auto_sync", false).commit())
                                        throw SubscriptionFailure("SUBSCRIPTION_STORE_FAILED")
                                    shopBinding.unlink(store)
                                    shopSyncState = "idle"
                                } else store.deleteSubscription(id)
                                refreshErrors.remove(id)
                            }
                            settings.edit().remove("attempt_$id").apply()
                        }
                    }
                    "refreshDue" -> {
                        if (!enabled || hasPendingLink()) status(result)
                        else request(result, isAutomatic = true) { operationEpoch ->
                            for (record in store.subscriptionRecords()) {
                                ensureActive(operationEpoch)
                                val now = System.currentTimeMillis()
                                val attempt = settings.getLong("attempt_${record.id}", 0L)
                                if (SubscriptionRefreshPolicy.due(now, record.updatedAt, attempt)) {
                                    refresh(record, operationEpoch, isolateProviderFailure = true)
                                }
                            }
                        }
                    }
                    else -> result.notImplemented()
                }
            }
        }
    }

    fun setForeground(value: Boolean) {
        synchronized(lifecycleLock) {
            if (!value) epoch.incrementAndGet()
            if (value) enabled = readEnabled()
            foreground.set(value && !disposed.get())
        }
        if (!value) downloader.cancel()
        else if (hasPendingLink()) channel?.invokeMethod("pendingLinkAvailable", null)
    }

    fun acceptLink(raw: String?) {
        val ticket = FlowShopBridgePolicy.cabinetTicket(raw)
        val parsed = if (ticket == null) SubscriptionLinks.parse(raw) ?: return else null
        synchronized(ProfileSubscriptions::class.java) {
            pendingTicket = ticket
            pendingDraft = parsed
            pendingAt = SystemClock.elapsedRealtime()
        }
        if (foreground.get()) channel?.invokeMethod("pendingLinkAvailable", null)
    }

    private fun hasPendingLink(): Boolean = synchronized(ProfileSubscriptions::class.java) {
        val elapsed = SystemClock.elapsedRealtime() - pendingAt
        if (elapsed < 0 || elapsed > PENDING_LINK_TTL_MS) pendingDraft = null
        pendingDraft != null || pendingTicket != null
    }

    private fun deliverPendingLink(result: MethodChannel.Result) {
        if (!foreground.get() || disposed.get()) { result.success(null); return }
        val ticket = synchronized(ProfileSubscriptions::class.java) {
            val value = pendingTicket
            if (value != null && resolvingTicket == value) { result.success(null); return }
            if (value != null) resolvingTicket = value
            value
        }
        if (ticket == null) { result.success(takePendingLink()); return }
        if (FlowShopBridgePolicy.isMiniAppTicket(ticket)) {
            deliverMiniAppTicket(ticket, result)
            return
        }
        pendingResults.add(result)
        network.execute {
            var draft: SubscriptionLinks.Draft? = null
            var alreadyAdded = false
            try {
                val reply = shopBridge.redeem(ticket) {
                    if (synchronized(ProfileSubscriptions::class.java) { pendingTicket != ticket })
                        throw FlowShopFailure("SHOP_ACCOUNT_CHANGED")
                }
                val url = reply.url
                if (reply.state == "active" && url != null && FlowShopBridgePolicy.personalFeed(url)) {
                    alreadyAdded = store.subscriptionRecords().any { prior ->
                        prior.state == "active" && FlowShopBridgePolicy.personalFeed(prior.url) &&
                            prior.url.substringAfterLast('/') == url.substringAfterLast('/')
                    }
                    draft = SubscriptionLinks.Draft(url, "Моя подписка Pushok")
                }
            } catch (_: Exception) { /* Report only the handoff failure, never its credentials. */ }
            main.post {
                val current = synchronized(ProfileSubscriptions::class.java) {
                    if (resolvingTicket == ticket) resolvingTicket = null
                    (pendingTicket == ticket).also { matched ->
                        if (matched) { pendingTicket = null; pendingDraft = draft; pendingAt = SystemClock.elapsedRealtime() }
                    }
                }
                if (pendingResults.remove(result)) {
                    if (current && alreadyAdded && foreground.get()) {
                        takePendingLink()
                        failure(result, "SHOP_ALREADY_IMPORTED")
                    } else if (current && draft == null) failure(result, "SHOP_IMPORT_UNAVAILABLE")
                    else result.success(if (current) takePendingLink() else null)
                }
                if (!current && foreground.get() && !disposed.get() && hasPendingLink())
                    channel?.invokeMethod("pendingLinkAvailable", null)
            }
        }
    }

    /** Only the Shop exchange authorizes one-tap connection. Ordinary deep links stay drafts. */
    private fun deliverMiniAppTicket(ticket: String, result: MethodChannel.Result) {
        val operation = epoch.get()
        fun requireCurrent() {
            ensureActive(operation, automaticOverride = false)
            synchronized(ProfileSubscriptions::class.java) {
                if (pendingTicket != ticket) throw SubscriptionFailure("SUBSCRIPTION_INTERRUPTED")
            }
        }
        pendingResults.add(result)
        network.execute {
            var id: String? = null
            var error = "SHOP_IMPORT_UNAVAILABLE"
            try {
                val url = shopBridge.redeemMiniApp(ticket, ::requireCurrent)
                requireCurrent()
                // Pre-migration records can contain the exact same feed under the legacy host.
                val legacyUrl = "https://pushok.shop/shop/" + url.removePrefix("https://shop.pushok.shop/")
                val existing = store.subscriptionRecords().firstOrNull { it.url == url || it.url == legacyUrl }
                if (existing != null && existing.state == "active" &&
                    (existing.expiresAt == null || existing.expiresAt > System.currentTimeMillis())) {
                    // This path also runs when the requested tunnel is already connected.
                    id = existing.id
                } else {
                    val response = downloader.fetch(url, ::requireCurrent)
                    val feed = try {
                        SubscriptionFeed.parse(response.body, response.userInfo, response.title, response.endpointReceipt)
                    } finally { response.body.fill(0) }
                    guardedWrite(operation) {
                        synchronized(ProfileSubscriptions::class.java) {
                            requireCurrent()
                            val now = System.currentTimeMillis()
                            id = if (existing == null) {
                                store.importSubscription("Моя подписка Pushok", url, feed, now)
                            } else {
                                store.refreshSubscription(existing.id, existing.url, feed, now)
                                existing.id
                            }
                        }
                    }
                }
            } catch (problem: Exception) {
                if (problem is SubscriptionFailure || problem is ProfileCatalogFailure) error = safeError(problem)
            }
            main.post {
                val current = synchronized(ProfileSubscriptions::class.java) {
                    if (resolvingTicket == ticket) resolvingTicket = null
                    (pendingTicket == ticket).also { if (it) pendingTicket = null }
                }
                if (pendingResults.remove(result)) {
                    if (!current || operation != epoch.get() || !foreground.get() || disposed.get()) result.success(null)
                    else if (id == null) failure(result, error)
                    else result.success(mapOf("source" to "shopTicket", "subscriptionId" to id))
                }
                if (!current && foreground.get() && !disposed.get() && hasPendingLink())
                    channel?.invokeMethod("pendingLinkAvailable", null)
            }
        }
    }

    private fun takePendingLink(): Map<String, Any?>? {
        if (!foreground.get() || disposed.get()) return null
        return synchronized(ProfileSubscriptions::class.java) {
            if (!hasPendingLink()) return@synchronized null
            val draft = pendingDraft
            pendingDraft = null
            draft?.metadata()
        }
    }

    private fun openTelegramProxy(result: MethodChannel.Result) {
        val operation = epoch.get()
        reads.execute {
            val link = runCatching { TelegramProxyLink.fetch() }.getOrNull()
            main.post {
                try {
                    ensureActive(operation)
                    if (link == null) { failure(result, "MTPROXY_UNAVAILABLE"); return@post }
                    val activity = activityReference.get() ?: throw SubscriptionFailure("SUBSCRIPTION_INTERRUPTED")
                    activity.startActivity(Intent(Intent.ACTION_VIEW, link))
                    settings.edit().putString("mtproxy_choice", "pending").commit()
                    result.success(true)
                } catch (_: android.content.ActivityNotFoundException) {
                    failure(result,"MTPROXY_NO_TELEGRAM")
                } catch (_: Exception) {
                    failure(result,"SUBSCRIPTION_INTERRUPTED")
                }
            }
        }
    }

    private fun openPushokLink(destination: PushokExternalLinks.Destination, result: MethodChannel.Result) {
        try {
            ensureActive(epoch.get())
            val activity = activityReference.get() ?: throw SubscriptionFailure("SUBSCRIPTION_INTERRUPTED")
            PushokExternalLinks.open(destination) { url ->
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            }
            result.success(true)
        } catch (_: Exception) {
            failure(result, when (destination) {
                PushokExternalLinks.Destination.ACCOUNT -> "PUSHOK_ACCOUNT_UNAVAILABLE"
                PushokExternalLinks.Destination.HUB -> "PUSHOK_HUB_UNAVAILABLE"
                PushokExternalLinks.Destination.SUPPORT -> "PUSHOK_SUPPORT_UNAVAILABLE"
                PushokExternalLinks.Destination.SHOP -> "PUSHOK_SHOP_UNAVAILABLE"
            })
        }
    }

    private fun setShopAutoSync(value: Boolean, result: MethodChannel.Result) {
        if (disposed.get()) { failure(result, "SUBSCRIPTION_INTERRUPTED"); return }
        pendingResults.add(result)
        reads.execute {
            var failureCode: String? = null
            try {
                if (!settings.edit().putBoolean("shop_auto_sync", value).commit()) {
                    throw SubscriptionFailure("SUBSCRIPTION_STORE_FAILED")
                }
            } catch (_: Exception) { failureCode = "SUBSCRIPTION_STORE_FAILED" }
            main.post {
                if (pendingResults.remove(result)) {
                    if (failureCode != null) failure(result, failureCode!!)
                    else status(result)
                }
            }
        }
    }

    private fun syncShop(operationEpoch: Long) {
        ensureActive(operationEpoch)
        val coordinator = FlowAccountCoordinator.get(context)
        val lease = coordinator.shopLease() ?: throw FlowShopFailure("SHOP_LOGIN_REQUIRED")
        // Old releases could delete the encrypted subscription while retaining its owner marker.
        // Clear only an orphan or a revoked local record under the tunnel-down write gate.
        val existing = shopBinding.binding()
        if (existing != null && store.subscriptionRecords().none {
            FlowShopBindingStore.fingerprint(it.url) == existing.urlHash && it.state != "revoked"
        }) guardedWrite(operationEpoch) {
            coordinator.requireShopLease(lease)
            val bound = shopBinding.binding()
            if (bound != null && store.subscriptionRecords().none {
                FlowShopBindingStore.fingerprint(it.url) == bound.urlHash && it.state != "revoked"
            }) {
                shopBinding.unlink(store)
                shopSyncState = "idle"
            }
        }
        shopBinding.requireOwner(lease.accountId)
        // After signing out and back into the SAME account, first validate the
        // encrypted, previously issued personal feed. A fresh MTProxy ticket
        // is not needed: the Shop bearer link is independently revocable.
        // Never use a cached URL for another identity or bypass Shop expiry.
        val bound = shopBinding.binding()
        if (bound != null) {
            val prior = store.subscriptionRecords().firstOrNull {
                FlowShopBindingStore.fingerprint(it.url) == bound.urlHash
            }
            if (prior != null) {
                val response = try {
                    downloader.fetch(prior.url) {
                        ensureActive(operationEpoch)
                        coordinator.requireShopLease(lease)
                    }
                } catch (failure: SubscriptionFailure) {
                    if (failure.code != "SUBSCRIPTION_AUTH_REQUIRED" && failure.httpStatus != 404) throw failure
                    null
                }
                if (response != null) {
                    val feed = try {
                        SubscriptionFeed.parse(response.body, response.userInfo, response.title, response.endpointReceipt)
                    } finally { response.body.fill(0) }
                    if (!SubscriptionFeed.isManaged(feed.format)) throw FlowShopFailure("SHOP_PROTOCOL_INVALID")
                    guardedWrite(operationEpoch) {
                        coordinator.requireShopLease(lease)
                        shopBinding.requireOwner(lease.accountId)
                        store.refreshSubscription(prior.id, prior.url, feed, System.currentTimeMillis())
                        shopSyncState = feed.state
                    }
                    if (feed.state != "revoked") return
                }
                // The old feed cannot authorize its replacement. Resolve the current account at Shop.
                guardedWrite(operationEpoch) {
                    coordinator.requireShopLease(lease)
                    shopBinding.requireOwner(lease.accountId)
                    shopBinding.unlink(store)
                }
            }
        }
        val reply = shopBridge.exchange(lease.token) {
            ensureActive(operationEpoch)
            coordinator.requireShopLease(lease)
        }
        if (reply.state != "active") {
            synchronized(lifecycleLock) {
                ensureActive(operationEpoch)
                coordinator.requireShopLease(lease)
                shopSyncState = reply.state
            }
            return
        }
        val rawUrl = reply.url ?: throw FlowShopFailure("SHOP_PROTOCOL_INVALID")
        val url = try { SubscriptionPolicy.normalizeUrl(rawUrl) }
            catch (_: SubscriptionFailure) { throw FlowShopFailure("SHOP_PROTOCOL_INVALID") }
        // Never import a subscription from a caller-controlled domain. Shop URLs are
        // returned only from the signed identity exchange and checked again here.
        if (!FlowShopBridgePolicy.personalFeed(url)) {
            throw FlowShopFailure("SHOP_PROTOCOL_INVALID")
        }
        val response = downloader.fetch(url) {
            ensureActive(operationEpoch)
            coordinator.requireShopLease(lease)
        }
        val feed = try { SubscriptionFeed.parse(response.body, response.userInfo, response.title, response.endpointReceipt) }
            finally { response.body.fill(0) }
        if (!SubscriptionFeed.isManaged(feed.format)) {
            throw FlowShopFailure("SHOP_PROTOCOL_INVALID")
        }
        // This entire block holds the existing MainActivity operation gate and
        // verifies the tunnel is DOWN. It never starts a connection.
        guardedWrite(operationEpoch) {
            coordinator.requireShopLease(lease)
            shopBinding.requireOwner(lease.accountId)
            val previous = store.subscriptionRecords()
            val linked = previous.firstOrNull { it.url == url }
            // The binding commits BEFORE any personal configuration can be written.
            shopBinding.bind(lease.accountId, url)
            if (linked == null) {
                store.importSubscription("Моё подключение Pushok", url, feed, System.currentTimeMillis())
            } else {
                store.refreshSubscription(linked.id, linked.url, feed, System.currentTimeMillis())
            }
            shopSyncState = feed.state
        }
    }

    private fun syncGuest(operationEpoch: Long) {
        fun checkGuest() {
            ensureActive(operationEpoch)
            if (shopBinding.binding() != null || FlowAccountCoordinator.get(context).shopLease() != null) {
                throw FlowShopFailure("SHOP_LOGIN_REQUIRED")
            }
        }
        checkGuest()
        val reply = shopBridge.guest(::checkGuest)
        checkGuest()
        if (reply.state != "active") {
            shopSyncState = reply.state
            return
        }
        val url = reply.url ?: throw FlowShopFailure("SHOP_PROTOCOL_INVALID")
        if (!Regex("https://pushok[.]shop/shop/flow/wireguard/[A-Za-z0-9_-]{43}").matches(url)) {
            throw FlowShopFailure("SHOP_PROTOCOL_INVALID")
        }
        val response = downloader.fetch(url, ::checkGuest)
        val feed = try { SubscriptionFeed.parse(response.body, response.userInfo, response.title, response.endpointReceipt) }
            finally { response.body.fill(0) }
        if (!SubscriptionFeed.isManaged(feed.format)) throw FlowShopFailure("SHOP_PROTOCOL_INVALID")
        guardedWrite(operationEpoch) {
            checkGuest()
            val linked = store.subscriptionRecords().firstOrNull { it.url == url }
            val active = store.metadata()["activeProfileId"]
            if (active != null && (linked == null ||
                (store.metadata()["profiles"] as? List<*>)?.none {
                    it is Map<*, *> && it["id"] == active && it["subscriptionId"] == linked.id
                } != false)) throw FlowShopFailure("SHOP_ACCOUNT_CHANGED")
            val now = System.currentTimeMillis()
            if (linked != null) store.refreshSubscription(linked.id, url, feed, now)
            else if (feed.state == "active") store.importSubscription("Гостевой доступ Pushok", url, feed, now)
            shopSyncState = feed.state
        }
    }

    private fun setAutomaticUpdates(value: Boolean, result: MethodChannel.Result) {
        // The toggle is explicit and local. Persist OFF even if opening a system screen pauses Flow.
        if (disposed.get()) { failure(result, "SUBSCRIPTION_INTERRUPTED"); return }
        if (!value) {
            // Serialize OFF with the final guarded catalogue commit: an already started
            // atomic replacement finishes first; a later automatic commit sees OFF.
            synchronized(lifecycleLock) { enabled = false }
            if (automatic) downloader.cancel()
        }
        pendingResults.add(result)
        reads.execute {
            var code: String? = null
            try {
                if (!settings.edit().putBoolean("enabled", value).commit()) {
                    throw SubscriptionFailure("SUBSCRIPTION_STORE_FAILED")
                }
                enabled = value
            } catch (_: Exception) {
                code = "SUBSCRIPTION_STORE_FAILED"
                // Fail closed after an uncertain write, never silently restart automatic traffic.
                enabled = false
            }
            val outcome = code
            main.post {
                if (pendingResults.remove(result)) {
                    if (outcome == null) status(result) else failure(result, outcome)
                }
            }
        }
    }

    private fun status(result: MethodChannel.Result) {
        if (disposed.get()) { failure(result, "SUBSCRIPTION_INTERRUPTED"); return }
        if (!statusReadPending.compareAndSet(false, true)) {
            failure(result, "SUBSCRIPTION_STATE_UNAVAILABLE")
            return
        }
        pendingResults.add(result)
        try {
            reads.execute {
                val snapshot = try { if (disposed.get()) null else snapshot() }
                    catch (_: Exception) { null }
                    finally { statusReadPending.set(false) }
                main.post {
                    if (pendingResults.remove(result)) {
                        if (snapshot != null) result.success(snapshot)
                        else failure(result, "SUBSCRIPTION_STATE_UNAVAILABLE")
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            statusReadPending.set(false)
            if (pendingResults.remove(result)) failure(result, "SUBSCRIPTION_STATE_UNAVAILABLE")
        }
    }

    private fun readEnabled(): Boolean = try { settings.getBoolean("enabled", true) }
        catch (_: Exception) { false }

    /** The normal Connect path and Android widget use the same native preflight. */
    fun prepareForConnection(profileId: String, completed: (String?) -> Unit) {
        request(object : MethodChannel.Result {
            override fun success(result: Any?) = completed(null)
            override fun error(code: String, message: String?, details: Any?) = completed(code)
            override fun notImplemented() = completed("SUBSCRIPTION_UNAVAILABLE")
        }) { operationEpoch -> prepareConnection(profileId, operationEpoch) }
    }

    /** A deliberate Stop invalidates late network results before another connection may start. */
    fun cancelConnectionPreparation() {
        synchronized(lifecycleLock) { epoch.incrementAndGet() }
        downloader.cancel()
    }

    private fun snapshot(): Map<String, Any?> {
        val metadata = store.subscriptions()
        val records = store.subscriptionRecords()
        val visibleIds = (metadata["subscriptions"] as List<*>).map { (it as Map<*, *>)["id"] }.toSet()
        val failures = synchronized(lifecycleLock) {
            pruneRefreshErrors(records)
            refreshErrors.filterKeys { it in visibleIds }.mapValues { it.value.code }
        }
        return metadata + mapOf(
            "automaticUpdatesEnabled" to enabled,
            // First-login onboarding defaults to auto-import. Explicit user OFF persists.
            "shopAutoSyncEnabled" to settings.getBoolean("shop_auto_sync", true),
            "shopSyncState" to shopSyncState,
            "busy" to busy.get(),
            "errorCode" to errorCode,
            "refreshErrors" to failures,
        )
    }

    private fun request(result: MethodChannel.Result, isAutomatic: Boolean = false,
        action: (Long) -> Unit) {
        val operationEpoch = epoch.get()
        try { ensureActive(operationEpoch, isAutomatic) }
        catch (problem: SubscriptionFailure) { failure(result, problem.code); return }
        if (!busy.compareAndSet(false, true)) { failure(result, "SUBSCRIPTION_BUSY"); return }
        pendingResults.add(result)
        automatic = isAutomatic
        errorCode = null
        network.execute {
            var code: String? = null
            try {
                ensureActive(operationEpoch)
                action(operationEpoch)
            } catch (error: Exception) { code = safeError(error) }
            finally {
                downloader.cancel()
                automatic = false
                busy.set(false)
            }
            errorCode = code
            val completedCode = code
            val snapshot = try { snapshot() } catch (_: Exception) { null }
            main.post {
                if (pendingResults.remove(result)) {
                    if (completedCode != null) failure(result, completedCode)
                    else if (snapshot != null) result.success(snapshot)
                    else failure(result, "SUBSCRIPTION_STATE_UNAVAILABLE")
                }
            }
        }
    }

    private fun prepareConnection(profileId: String, operationEpoch: Long) {
        fun selected(): Map<*, *> {
            val metadata = store.metadata()
            if (metadata["activeProfileId"] != profileId) throw ProfileCatalogFailure("PROFILE_CHANGED")
            return (metadata["profiles"] as? List<*>)?.mapNotNull { it as? Map<*, *> }
                ?.firstOrNull { it["id"] == profileId }
                ?: throw ProfileCatalogFailure("PROFILE_NOT_FOUND")
        }
        guardedWrite(operationEpoch) { selected() }
        val subscriptionId = selected()["subscriptionId"] as? String ?: return
        val record = store.subscriptionRecords().firstOrNull { it.id == subscriptionId }
            ?: throw SubscriptionFailure("SUBSCRIPTION_NOT_FOUND")
        if (!SubscriptionFeed.isManaged(record.format)) return
        val bound = shopBinding.binding()
        if (bound != null && FlowShopBindingStore.fingerprint(record.url) == bound.urlHash) {
            val lease = FlowAccountCoordinator.get(context).shopLease()
                ?: throw FlowShopFailure("SHOP_LOGIN_REQUIRED")
            if (!lease.accountId.equals(bound.accountId, ignoreCase = true)) {
                throw FlowShopFailure("SHOP_ACCOUNT_CHANGED")
            }
        }
        refresh(record, operationEpoch,
            timeoutMs = ManagedConnectionPolicy.CONNECT_REFRESH_TIMEOUT_MS,
            allowCachedNetworkFailure = true, beforeCommit = { selected() })
        guardedWrite(operationEpoch) {
            val current = store.subscriptionRecords().firstOrNull { it.id == subscriptionId }
                ?: throw SubscriptionFailure("SUBSCRIPTION_NOT_FOUND")
            if (current.state == "revoked") throw SubscriptionFailure("SUBSCRIPTION_REVOKED")
            if (current.state != "active" || current.expiresAt == null ||
                current.expiresAt <= System.currentTimeMillis()) throw SubscriptionFailure("SUBSCRIPTION_EXPIRED")
            val metadata = store.metadata()
            val selectedId = metadata["activeProfileId"] as? String
                ?: throw SubscriptionFailure("SUBSCRIPTION_EMPTY")
            val active = (metadata["profiles"] as? List<*>)?.mapNotNull { it as? Map<*, *> }
                ?.firstOrNull { it["id"] == selectedId }
                ?: throw ProfileCatalogFailure("PROFILE_NOT_FOUND")
            if (active["subscriptionId"] != subscriptionId) throw ProfileCatalogFailure("PROFILE_CHANGED")
            store.load(selectedId) ?: throw ProfileCatalogFailure("PROFILE_NOT_FOUND")
        }
    }

    private fun refresh(record: StoredSubscription, operationEpoch: Long,
        isolateProviderFailure: Boolean = false, timeoutMs: Long = 40_000L,
        allowCachedNetworkFailure: Boolean = false, beforeCommit: () -> Unit = {}) {
        // Reserve only after the authoritative tunnel-state check succeeds. An active Flow
        // connection does not consume the retry window or lose its selected configuration.
        guardedWrite(operationEpoch) { }
        if (!settings.edit().putLong("attempt_${record.id}", System.currentTimeMillis()).commit()) {
            throw SubscriptionFailure("SUBSCRIPTION_STORE_FAILED")
        }
        val feed = try {
            val response = downloader.fetchWithin(record.url, timeoutMs) { ensureActive(operationEpoch) }
            try { SubscriptionFeed.parse(response.body, response.userInfo, response.title, response.endpointReceipt) }
                finally { response.body.fill(0) }
        } catch (failure: SubscriptionFailure) {
            if (failure.code !in PROVIDER_ERRORS) throw failure
            var cachedAllowed = false
            synchronized(lifecycleLock) {
                // OFF, pause and disposal dominate a concurrent provider error. Never
                // publish it as a completed attempt or proceed to another provider.
                ensureActive(operationEpoch)
                val records = store.subscriptionRecords()
                val current = records.firstOrNull { it.id == record.id }
                    ?: throw SubscriptionFailure("SUBSCRIPTION_NOT_FOUND")
                if (current.url != record.url) throw SubscriptionFailure("SUBSCRIPTION_CHANGED")
                pruneRefreshErrors(records)
                refreshErrors[record.id] = RefreshError(record.url, failure.code)
                cachedAllowed = allowCachedNetworkFailure &&
                    ManagedConnectionPolicy.canUseCached(failure.code, current.state,
                        current.expiresAt, System.currentTimeMillis())
            }
            // Only the network/parse boundary may choose the old, unexpired lease.
            // A similarly named storage exception below must still abort Connect.
            if (cachedAllowed) return
            if (isolateProviderFailure) return
            throw failure
        }
        // Only the download/parse boundary above may be isolated. Catalog, capacity,
        // tunnel and settings errors remain fatal even if their public code overlaps.
        guardedWrite(operationEpoch) {
            beforeCommit()
            store.refreshSubscription(record.id, record.url, feed, System.currentTimeMillis())
            refreshErrors.remove(record.id)
        }
    }

    /** Caller holds lifecycleLock; removed/replaced records never inherit an older outcome. */
    private fun pruneRefreshErrors(records: List<StoredSubscription>) {
        refreshErrors.entries.removeAll { (id, failure) ->
            records.none { it.id == id && it.url == failure.url }
        }
    }

    /** The network never owns the tunnel lock. A fresh native DOWN check gates just the commit. */
    private fun guardedWrite(operationEpoch: Long, action: () -> Unit) {
        ensureActive(operationEpoch)
        val latch = CountDownLatch(1)
        val allowed = AtomicBoolean(true)
        var error: String? = null
        main.post {
            try {
                ensureActive(operationEpoch)
                commit({
                    synchronized(lifecycleLock) {
                        ensureActive(operationEpoch)
                        if (!allowed.get()) throw SubscriptionFailure("SUBSCRIPTION_INTERRUPTED")
                        action()
                    }
                }) { code -> error = code; latch.countDown() }
            } catch (failure: Exception) {
                error = safeError(failure)
                latch.countDown()
            }
        }
        val deadline = SystemClock.elapsedRealtime() + 20_000L
        try {
            while (!latch.await(200, TimeUnit.MILLISECONDS)) {
                ensureActive(operationEpoch)
                if (SystemClock.elapsedRealtime() >= deadline) {
                    throw SubscriptionFailure("SUBSCRIPTION_BUSY")
                }
            }
            error?.let {
                if (it.startsWith("VPN_") || it.startsWith("PROFILE_")) throw ProfileCatalogFailure(it)
                throw SubscriptionFailure(it)
            }
        } finally { allowed.set(false) }
    }

    private fun ensureActive(operationEpoch: Long, automaticOverride: Boolean = automatic) {
        val activity = activityReference.get()
        if (disposed.get() || !foreground.get() || epoch.get() != operationEpoch ||
            activity == null || activity.isDestroyed || activity.isFinishing ||
            Thread.currentThread().isInterrupted || (automaticOverride && !enabled)) {
            throw SubscriptionFailure("SUBSCRIPTION_INTERRUPTED")
        }
    }

    private fun safeError(error: Exception): String = when (error) {
        is FlowShopFailure -> error.code
        is SubscriptionFailure -> error.code
        is ProfileCatalogFailure -> error.code.takeIf { it in setOf("PROFILE_NAME_INVALID",
            "PROFILE_LIMIT_REACHED", "PROFILE_STORE_UNAVAILABLE", "PROFILE_MANAGED", "PROFILE_CHANGED",
            "PROFILE_NOT_FOUND", "SUBSCRIPTION_EXPIRED", "SUBSCRIPTION_REVOKED",
            "VPN_ACTIVE", "VPN_BUSY", "VPN_STATE_UNAVAILABLE") } ?: "SUBSCRIPTION_STORE_FAILED"
        else -> "SUBSCRIPTION_UNAVAILABLE"
    }

    private fun failure(result: MethodChannel.Result, code: String) {
        result.error(code, "Не удалось выполнить действие с подпиской", null)
    }

    fun dispose() {
        synchronized(lifecycleLock) {
            if (!disposed.compareAndSet(false, true)) return
            foreground.set(false)
            epoch.incrementAndGet()
        }
        downloader.cancel()
        channel?.setMethodCallHandler(null)
        channel = null
        val results = pendingResults.toList()
        pendingResults.clear()
        results.forEach { failure(it, "SUBSCRIPTION_INTERRUPTED") }
        activityReference.clear()
    }
}
