package android.net

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

class Uri private constructor(private val value: String) {
    private val parsed = URI(value)
    val scheme: String? get() = parsed.scheme
    val encodedAuthority: String? get() = parsed.rawAuthority
    val path: String? get() = parsed.path
    fun getQueryParameter(name: String): String? = parsed.rawQuery?.split('&')?.firstNotNullOfOrNull {
        val pair = it.split('=', limit = 2)
        if (URLDecoder.decode(pair[0], "UTF-8") == name) URLDecoder.decode(pair.getOrElse(1) { "" }, "UTF-8") else null
    }
    override fun toString() = value
    companion object { fun parse(value: String) = Uri(value) }
    class Builder {
        private var scheme = ""
        private var authority = ""
        private val query = mutableListOf<String>()
        fun scheme(value: String) = apply { scheme = value }
        fun authority(value: String) = apply { authority = value }
        fun appendQueryParameter(name: String, value: String) = apply {
            query += URLEncoder.encode(name, "UTF-8") + "=" + URLEncoder.encode(value, "UTF-8")
        }
        fun build() = Uri("$scheme://$authority?${query.joinToString("&")}")
    }
}
