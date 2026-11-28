package android.content

import android.net.ConnectivityManager

class Context(private val manager: ConnectivityManager?) {
    fun <T> getSystemService(type: Class<T>): T? = manager?.let { type.cast(it) }
}
