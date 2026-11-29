package android.provider
object Settings {
    object Global {
        const val BOOT_COUNT = "boot_count"
        var boot = 1
        var denied = false
        var reads = 0
        fun getInt(resolver: android.content.ContentResolver, key: String, fallback: Int): Int {
            check(key == BOOT_COUNT)
            reads++
            if (denied) throw SecurityException("Synthetic denied boot count")
            return boot
        }
    }
}
