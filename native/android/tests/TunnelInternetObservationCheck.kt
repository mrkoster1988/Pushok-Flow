package shop.pushok.flow

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

fun main() {
    for (status in listOf("ok", "dns", "https", "service", "unknown")) {
        val owned = AtomicBoolean(true)
        val observation = TunnelInternetObservation(status, owned::get)
        check(observation.currentResult() == status)
        owned.set(false)
        check(observation.currentResult() == "unknown")
    }
    check(TunnelInternetObservation("PRIVATE_DETAIL") { true }.currentResult() == "unknown")
    check(TunnelInternetObservation("ok") { throw IOException("PRIVATE_STATE") }
        .currentResult() == "unknown")
    check(TunnelInternetObservation.unknown.currentResult() == "unknown")

    // Model the same combined ticket used by MainActivity, including its final
    // evaluation after Android has queued delivery to the screen.
    for (status in listOf("ok", "service")) {
        for (change in listOf("stop", "profile", "pause", "destroy", "backend")) {
            val lifecycle = TunnelDiagnosticLifecycle().apply { resume() }
            val activity = checkNotNull(lifecycle.capture())
            val gate = ProfileOperationGate()
            val operation = checkNotNull(gate.captureObservation())
            val up = AtomicBoolean(true)
            val observation = TunnelInternetObservation(status) {
                lifecycle.isCurrent(activity) && gate.isObservationCurrent(operation) && up.get()
            }
            check(observation.currentResult() == status)
            when (change) {
                "stop" -> gate.finishStop(gate.requestStop())
                "profile" -> gate.release(checkNotNull(gate.acquire()))
                "pause" -> { lifecycle.pause(); lifecycle.resume() }
                "destroy" -> { lifecycle.destroy(); lifecycle.resume() }
                "backend" -> up.set(false)
            }
            check(observation.currentResult() == "unknown") { "$change revived an obsolete Internet check" }
        }
    }
    val paused = TunnelDiagnosticLifecycle()
    check(paused.capture() == null)
    val replacement = TunnelDiagnosticLifecycle().apply { resume() }
    check(!paused.isCurrent(checkNotNull(replacement.capture())))
    println("Internet result contract and delayed Stop, profile, lifecycle and backend delivery checks passed")
}
