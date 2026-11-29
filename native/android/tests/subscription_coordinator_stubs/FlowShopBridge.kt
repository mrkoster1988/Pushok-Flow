package shop.pushok.flow

import android.content.Context

/** JNI/JVM coordinator fixtures; production uses actual native account authority. */
internal class FlowShopSessionLease(val accountId: String, val token: String,
    val epoch: Long = 0L, val expiresAt: Long = Long.MAX_VALUE)
internal class FlowShopConnectionLease(val accountId: String, val epoch: Long)
internal class FlowAccountCoordinator {
    companion object {
        val fixture = FlowAccountCoordinator()
        fun get(context: Context) = fixture
    }
    var current: FlowShopSessionLease? = null
    var remembered: FlowShopConnectionLease? = null
    fun shopLease() = current
    fun connectionLease() = current?.let { FlowShopConnectionLease(it.accountId, it.epoch) } ?: remembered
    fun requireConnectionLease(lease: FlowShopConnectionLease) {
        val owner = connectionLease()
        if (owner == null || owner.accountId != lease.accountId || owner.epoch != lease.epoch)
            throw FlowShopFailure("SHOP_ACCOUNT_CHANGED")
    }
    fun requireShopLease(lease: FlowShopSessionLease) {
        if (current !== lease) throw FlowShopFailure("SHOP_ACCOUNT_CHANGED")
    }
    fun <T> withConnectionLease(lease: FlowShopConnectionLease, action: () -> T): T {
        requireConnectionLease(lease)
        return action()
    }
    fun <T> withShopLease(lease: FlowShopSessionLease, action: () -> T): T {
        requireShopLease(lease)
        return action()
    }
}
internal class FlowShopBridgeClient(context: Context) {
    companion object {
        var response = FlowShopBridgePolicy.Reply("disabled", null)
        var requests = 0
    }
    fun telegramAvailable() = true
    fun guest(isCurrent: () -> Unit): FlowShopBridgePolicy.Reply {
        isCurrent()
        return response
    }
    fun exchange(token: String, isCurrent: () -> Unit): FlowShopBridgePolicy.Reply {
        requests++
        isCurrent()
        return response
    }
}

internal object TelegramProxyLink {
    fun fetch(isCurrent: () -> Unit = {}): android.net.Uri {
        isCurrent()
        return android.net.Uri.parse("tg://proxy?server=proxy.example&port=443&secret=fixture")
    }
}
