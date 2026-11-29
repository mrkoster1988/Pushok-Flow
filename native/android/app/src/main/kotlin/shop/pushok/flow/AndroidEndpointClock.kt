package shop.pushok.flow

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import java.util.UUID

/** elapsedRealtime counts sleep; BOOT_COUNT prevents a reboot from renewing a saved proof. */
internal object AndroidEndpointClock {
    private val processEpoch = "process:" + UUID.randomUUID().toString()
    @Volatile private var cachedEpoch: String? = null

    /** Call only inside the bounded subscription worker: ContentResolver may block. */
    fun initialize(context: Context): ManagedEndpointClockSample {
        if (cachedEpoch == null) {
            val boot = try { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1) }
                catch (_: Exception) { -1 }
            // No network/IPC is performed while holding this short local lock.
            synchronized(this) {
                if (cachedEpoch == null) cachedEpoch = if (boot >= 0) "boot:$boot" else processEpoch
            }
        }
        return sample()
    }

    /** Initial UP must never wait on a settings provider. Until initialized, fail closed to the process epoch. */
    fun sample() = ManagedEndpointClockSample(cachedEpoch ?: processEpoch, SystemClock.elapsedRealtime())
}
