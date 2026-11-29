package shop.pushok.flow

private const val endpointUrl = "https://example.com/private-endpoint-feed"
private val candidate4 = ManagedEndpointCandidate("primary", 9, 4, "8.8.8.8", 51820)
private val candidate6 = ManagedEndpointCandidate("alternate", 2, 6, "2606:4700:4700::1111", 51820)
private val endpointConfig = "[Interface]\n" +
    "PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=\nAddress = 10.77.0.2/32\n" +
    "[Peer]\nPublicKey = AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI=\n" +
    "AllowedIPs = 0.0.0.0/0, ::/0\nEndpoint = vpn.example.invalid:51820\n"

private fun endpointFeed(version: Int, revision: Long, candidates: List<ManagedEndpointCandidate> = emptyList(),
    state: String = "active", expiresAt: Long = 10_000, generatedAt: Long? = null,
    validUntil: Long? = null, receipt: ManagedEndpointReceipt? = null) = SubscriptionFeed.Parsed(
    if (state == "active") listOf(SubscriptionFeed.Entry("Device", endpointConfig, "provider-profile", candidates, validUntil))
        else emptyList(), null, expiresAt, null, null,
    format = when (version) { 1 -> SubscriptionFeed.MANAGED_WIREGUARD_FORMAT
        2 -> SubscriptionFeed.MANAGED_WIREGUARD_V2_FORMAT
        else -> SubscriptionFeed.MANAGED_WIREGUARD_V3_FORMAT },
    state = state, revision = revision, generatedAt = generatedAt, endpointReceipt = receipt,
    requestNonce = if (version == 3) receipt?.nonce ?: "a".repeat(32) else null)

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

private fun v3RefreshKeepsIdentityAndDoesNotConfuseProofWithEntitlement() {
    val fixture = EndpointCatalogFixture()
    val store = fixture.store
    val candidates = listOf(candidate4, candidate6)
    val subscription = store.importSubscription("Managed", endpointUrl, endpointFeed(2, 800, candidates), 1)
    val selected = store.metadata()["activeProfileId"] as String
    check(store.endpointLease(selected, endpointConfig) == null) // v2 lacks a bounded proof
    fun fresh(revision: Long = 1, receivedAt: Long = 100_000, generatedAt: Long = 1_000,
        validUntil: Long = 9_000, choices: List<ManagedEndpointCandidate> = candidates,
        nonce: String = "a".repeat(32)) =
        endpointFeed(3, revision, choices, generatedAt = generatedAt, validUntil = validUntil,
            receipt = ManagedEndpointReceipt(ManagedEndpointClockSample("boot:15", receivedAt), nonce))
    store.refreshSubscription(subscription, endpointUrl, fresh(), 2)
    val first = checkNotNull(store.endpointLease(selected, endpointConfig))
    check(store.metadata()["activeProfileId"] == selected && store.load() == endpointConfig)
    check(store.subscriptionRecords().single().revision == 1L)
    check(first.fresh(ManagedEndpointClockSample("boot:15", 106_999)))
    check(!first.fresh(ManagedEndpointClockSample("boot:15", 107_000)))
    // Wall time jumps, metadata expiry and a reboot never revoke the paid profile.
    fixture.now = 1
    check(store.load() == endpointConfig)
    store.validateActive(selected, endpointConfig, candidates)
    check(!first.fresh(ManagedEndpointClockSample("boot:16", 102_000)))
    val writes = fixture.writes
    rejectsEndpoint("SUBSCRIPTION_INVALID") {
        store.refreshSubscription(subscription, endpointUrl, fresh(choices = listOf(candidate4, candidate6.copy(version = 3))), 3)
    }
    rejectsEndpoint("SUBSCRIPTION_INVALID") {
        store.refreshSubscription(subscription, endpointUrl, endpointFeed(2, SubscriptionFeed.MAX_REVISION, candidates), 3)
    }
    check(fixture.writes == writes && store.endpointLease(selected, endpointConfig) == first)
    store.refreshSubscription(subscription, endpointUrl,
        fresh(receivedAt = 104_000, generatedAt = 5_000, validUntil = 10_000, nonce = "b".repeat(32)), 3)
    val refreshed = checkNotNull(store.endpointLease(selected, endpointConfig))
    check(refreshed.validUntilElapsedMs == 108_000L)
    check(store.metadata()["activeProfileId"] == selected && store.subscriptionRecords().single().revision == 1L)
    check(fixture.writes == writes + 1) // profile + receipt is one atomic catalog replacement
    // A v3 document without an HTTPS receipt stays usable offline but cannot mint a proof.
    store.refreshSubscription(subscription, endpointUrl,
        endpointFeed(3, 1, candidates, generatedAt = 5_000, validUntil = 10_000), 4)
    check(store.endpointLease(selected, endpointConfig) == null && store.load() == endpointConfig)
    val direct = EndpointCatalogFixture()
    val directId = direct.store.importSubscription("Managed", endpointUrl, endpointFeed(1, 900), 1)
    val directSelected = direct.store.metadata()["activeProfileId"]
    direct.store.refreshSubscription(directId, endpointUrl, fresh(), 2)
    check(direct.store.metadata()["activeProfileId"] == directSelected)
}

private fun providerDenialPreservesLedgerAndEndpointLease() {
    val fixture = EndpointCatalogFixture()
    val store = fixture.store
    val feed = endpointFeed(3, 7, listOf(candidate4, candidate6), generatedAt = 1_000,
        validUntil = 9_000, receipt = ManagedEndpointReceipt(ManagedEndpointClockSample("boot:15", 100_000), "a".repeat(32)))
    val id = store.importSubscription("Managed", endpointUrl, feed, 1)
    val selected = store.metadata()["activeProfileId"] as String
    val lease = store.endpointLease(selected, endpointConfig)
    store.save(endpointConfig, name = "Manual", createNew = true)
    val manual = (store.metadata()["profiles"] as List<*>).map { it as Map<*, *> }
        .first { it["subscriptionId"] == null }["id"] as String
    val other = store.importSubscription("Unrelated", "$endpointUrl/other", endpointFeed(2, 1), 1)
    val before = fixture.writes
    store.denySubscription(id, endpointUrl)
    check(fixture.writes == before + 1)
    store.denySubscription(id, endpointUrl)
    check(fixture.writes == before + 1)
    val denied = store.subscriptionRecords().first { it.id == id }
    check(denied.accessDenied && denied.state == "active" && denied.revision == 7L && denied.updatedAt == 1L)
    check(fixture.last!!.profiles.first { it.id == selected }.endpointLease == lease)
    for (action in listOf<() -> Unit>({ store.load(selected) }, { store.select(selected) },
        { store.validateActive(selected, endpointConfig) }, { store.endpointCandidates(selected, endpointConfig) },
        { store.endpointLease(selected, endpointConfig) })) rejectsEndpoint("SUBSCRIPTION_REVOKED", action)
    check(store.load(manual) == endpointConfig)
    check(!store.subscriptionRecords().first { it.id == other }.accessDenied)
    val metadata = (store.subscriptions()["subscriptions"] as List<*>).map { it as Map<*, *> }
    check(metadata.first { it["id"] == id }["state"] == "revoked")
    check(metadata.first { it["id"] == id }["profileCount"] == 0)
    check(metadata.first { it["id"] == other }["profileCount"] == 1)
    val profiles = (store.metadata()["profiles"] as List<*>).map { it as Map<*, *> }
    check(profiles.first { it["id"] == selected }["accessDenied"] == true)
    check(profiles.filter { it["id"] != selected }.none { it.containsKey("accessDenied") })
    rejectsEndpoint("SUBSCRIPTION_INVALID") {
        store.refreshSubscription(id, endpointUrl, endpointFeed(3, 7, listOf(candidate4),
            generatedAt = 1_000, validUntil = 9_000), 2)
    }
    check(store.subscriptionRecords().first { it.id == id }.accessDenied)
    store.refreshSubscription(id, endpointUrl, feed, 3)
    check(!store.subscriptionRecords().first { it.id == id }.accessDenied)
    check(store.load(selected) == endpointConfig && store.endpointLease(selected, endpointConfig) == lease)
    check((store.metadata()["profiles"] as List<*>).map { it as Map<*, *> }.none { it.containsKey("accessDenied") })
}

fun main() {
    providerDenialPreservesLedgerAndEndpointLease()
    migrateWithoutLosingIdentityAndFenceDowngrades()
    v2RetainsEntitlementAndAtomicValidation()
    v3RefreshKeepsIdentityAndDoesNotConfuseProofWithEntitlement()
    println("Shipping managed catalog: one-way v2 migration, independent revisions, endpoint equality, identity and entitlement fences passed")
}
