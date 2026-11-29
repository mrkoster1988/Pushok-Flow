package shop.pushok.flow

import android.content.Context
import android.os.SystemClock
import android.provider.Settings

fun main(args: Array<String>) {
    val context = Context()
    val mode = args.singleOrNull() ?: "normal"
    Settings.Global.boot = if (mode == "missing") -1 else 45
    Settings.Global.denied = mode == "denied"
    SystemClock.elapsed = 900_000
    val cold = AndroidEndpointClock.sample()
    check(cold.epoch.startsWith("process:") && Settings.Global.reads == 0)
    val first = AndroidEndpointClock.initialize(context)
    check(Settings.Global.reads == 1 && first.elapsedMs == 900_000L)
    check(if (mode == "normal") first.epoch == "boot:45" else first.epoch == cold.epoch)
    val lease = checkNotNull(ManagedEndpointLease.from(1_000, 181_000,
        ManagedEndpointReceipt(first, "a".repeat(32))))
    SystemClock.elapsed += 178_999
    check(lease.fresh(AndroidEndpointClock.sample()))
    SystemClock.elapsed++
    check(!lease.fresh(AndroidEndpointClock.sample()))
    Settings.Global.denied = true
    check(AndroidEndpointClock.initialize(context).epoch == first.epoch)
    check(Settings.Global.reads == 1) // no ContentResolver calls on the initial-UP path
    println("Android endpoint clock ($mode): bounded epoch initialization, cached local reads and elapsed expiry passed")
}
