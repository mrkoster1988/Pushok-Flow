package android.os
object SystemClock {
    var elapsed = 0L
    fun elapsedRealtime() = elapsed
}
