package android.content

open class Context {
    val packageManager = Any()
    val contentResolver = Any()
}

class Intent(val action: String, val uri: android.net.Uri) {
    companion object { const val ACTION_VIEW = "android.intent.action.VIEW" }
    fun resolveActivity(manager: Any): Any? = Any()
}
