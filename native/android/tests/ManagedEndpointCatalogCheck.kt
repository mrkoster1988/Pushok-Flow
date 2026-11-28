package shop.pushok.flow

private const val endpointUrl = "https://example.com/private-endpoint-feed"
private val candidate4 = ManagedEndpointCandidate("primary", 9, 4, "8.8.8.8", 51820)
private val candidate6 = ManagedEndpointCandidate("alternate", 2, 6, "2606:4700:4700::1111", 51820)
private val endpointConfig = "[Interface]\n" +
    "PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=\nAddress = 10.77.0.2/32\n" +
    "[Peer]\nPublicKey = AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI=\n" +
    "AllowedIPs = 0.0.0.0/0, ::/0\nEndpoint = vpn.example.invalid:51820\n"

private fun endpointFeed(version: Int, revision: Long, candidates: List<ManagedEndpointCandidate> = emptyList(),
    state: String = "active", expiresAt: Long = 10_000) = SubscriptionFeed.Parsed(
    if (state == "active") listOf(SubscriptionFeed.Entry("Device", endpointConfig, "provider-profile", candidates))
        else emptyList(), null, expiresAt, null, null,
    format = if (version == 1) SubscriptionFeed.MANAGED_WIREGUARD_FORMAT else SubscriptionFeed.MANAGED_WIREGUARD_V2_FORMAT,
    state = state, revision = revision)

private class EndpointCatalogFixture {
    private var ciphertext: String? = null
    val records = mutableMapOf<String, ProfileCatalog>()
    var now = 5_000L
    var writes = 0
    var last: ProfileCatalog? = null
    private var sequence = 0
    val store = ProfileCatalogStore(object : ProfileCatalogStorage {
        override fun read() = EncryptedProfileRecords(ciphertext, null)
        override fun replaceCatalog(encrypted: String): Boolean { ciphertext = encrypted; writes++; return true }
    }, object : ProfileCatalogCipher {
        override fun encrypt(catalog: ProfileCatalog): String {
            last = catalog
            return "record-${records.size}".also { records[it] = catalog }
        }
        override fun decrypt(encrypted: String) = records.getValue(encrypted)
        override fun decryptLegacy(encrypted: String) = error("No legacy fallback")
    }, ProfileCatalogState(), { now }, { "90000000-0000-0000-0000-" + (++sequence).toString().padStart(12, '0') })
}

private fun rejectsEndpoint(code: String, action: () -> Unit) {
    val failure = runCatching(action).exceptionOrNull()
    check(when (failure) {
        is SubscriptionFailure -> failure.code == code
        is ProfileCatalogFailure -> failure.code == code
        else -> false
    }) { "Expected fixed catalog failure $code" }
}

private fun migrateWithoutLosingIdentityAndFenceDowngrades() {
    val fixture = EndpointCatalogFixture()
    val store = fixture.store
    val subscription = store.importSubscription("Managed", endpointUrl, endpointFeed(1, 500), 1)
    val selected = store.metadata()["activeProfileId"] as String
    check(store.endpointCandidates(selected, endpointConfig).isEmpty())
    store.refreshSubscription(subscription, endpointUrl, endpointFeed(2, 1, listOf(candidate4, candidate6)), 2)
    check(store.metadata()["activeProfileId"] == selected && store.load() == endpointConfig)
    check(store.subscriptionRecords().single().format == SubscriptionFeed.MANAGED_WIREGUARD_V2_FORMAT)
    check(store.subscriptionRecords().single().revision == 1L)
    check(store.endpointCandidates(selected, endpointConfig) == listOf(candidate4, candidate6))
    store.validateActive(selected, endpointConfig, listOf(candidate4, candidate6))
    rejectsEndpoint("PROFILE_CHANGED") { store.validateActive(selected, endpointConfig, emptyList()) }
    rejectsEndpoint("PROFILE_CHANGED") { store.endpointCandidates(selected, endpointConfig + "\n") }
    val before = fixture.writes
    for (revision in listOf(1L, 501L, SubscriptionFeed.MAX_REVISION)) {
        rejectsEndpoint("SUBSCRIPTION_INVALID") {
            store.refreshSubscription(subscription, endpointUrl, endpointFeed(1, revision), 3)
        }
    }
    for (changed in listOf(listOf(candidate6, candidate4), listOf(candidate4),
        listOf(candidate4.copy(version = 10), candidate6), listOf(candidate4.copy(id = "changed"), candidate6),
        listOf(candidate4.copy(address = "1.1.1.1"), candidate6), emptyList())) {
        rejectsEndpoint("SUBSCRIPTION_INVALID") {
            store.refreshSubscription(subscription, endpointUrl, endpointFeed(2, 1, changed), 3)
        }
    }
    check(fixture.writes == before)
    store.refreshSubscription(subscription, endpointUrl, endpointFeed(2, 1, listOf(candidate4, candidate6)), 3)
    check(store.subscriptionRecords().single().updatedAt == 3L)
    store.refreshSubscription(subscription, endpointUrl, endpointFeed(2, 2), 4)
    check(store.metadata()["activeProfileId"] == selected && store.endpointCandidates(selected, endpointConfig).isEmpty())
    rejectsEndpoint("SUBSCRIPTION_INVALID") {
        store.refreshSubscription(subscription, endpointUrl, endpointFeed(2, 1, listOf(candidate4)), 5)
    }
    val public = store.metadata().toString() + store.subscriptions().toString()
    for (secret in listOf("private-endpoint-feed", "provider-profile", "alternate", "8.8.8.8", "2606:4700", "PrivateKey"))
        check(!public.contains(secret))
}

private fun v2RetainsEntitlementAndAtomicValidation() {
    val fixture = EndpointCatalogFixture()
    val store = fixture.store
    val subscription = store.importSubscription("Managed", endpointUrl, endpointFeed(2, 1, listOf(candidate4)), 1)
    val selected = store.metadata()["activeProfileId"] as String
    val before = fixture.writes
    rejectsEndpoint("SUBSCRIPTION_INVALID") {
        store.refreshSubscription(subscription, endpointUrl, endpointFeed(2, 2, listOf(candidate4.copy(port = 1))), 2)
    }
    check(fixture.writes == before && store.endpointCandidates(selected, endpointConfig) == listOf(candidate4))
    fixture.now = 10_000
    for (action in listOf<() -> Unit>({ store.load() }, { store.select(selected) },
        { store.validateActive(selected, endpointConfig) }, { store.endpointCandidates(selected, endpointConfig) }))
        rejectsEndpoint("SUBSCRIPTION_EXPIRED", action)
    check(fixture.writes == before)
    store.refreshSubscription(subscription, endpointUrl, endpointFeed(2, 2, state = "revoked"), 2)
    check(!store.exists() && store.metadata()["activeProfileId"] == null && store.load() == null)
    check(store.subscriptionRecords().single().state == "revoked")
    store.deleteSubscription(subscription)
    check(store.subscriptionRecords().isEmpty())
}

fun main() {
    migrateWithoutLosingIdentityAndFenceDowngrades()
    v2RetainsEntitlementAndAtomicValidation()
    println("Shipping managed catalog: one-way v2 migration, independent revisions, endpoint equality, identity and entitlement fences passed")
}
