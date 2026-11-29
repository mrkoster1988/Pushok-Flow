package android.provider

object Settings {
    object Global {
        const val BOOT_COUNT = "boot_count"
        fun getInt(resolver: android.content.ContentResolver, key: String, fallback: Int): Int = fallback
    }
}
