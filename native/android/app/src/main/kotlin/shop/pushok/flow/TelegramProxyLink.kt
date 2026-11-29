package shop.pushok.flow

import android.net.Uri
import android.os.SystemClock
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** Public Telegram proxy published by the cabinet. No phone or account identifiers. */
internal object TelegramProxyLink {
    private val transport = BoundedNetworkPool("pushok-telegram-proxy", workers = 2)
    private const val REQUEST_TIMEOUT_MS = 10_000L

    fun fetch(isCurrent: () -> Unit = {}): Uri {
        val request = transport.newCall<Uri>(
            SystemClock.elapsedRealtime() + REQUEST_TIMEOUT_MS, SystemClock::elapsedRealtime)
        return request.run(ensureActive = isCurrent) { active -> exchange(active, isCurrent) }
    }

    private fun exchange(active: BoundedNetworkCall<Uri>, isCurrent: () -> Unit): Uri {
        fun check() { active.check(); isCurrent() }
        var remote: HttpsURLConnection? = null
        try {
            check()
            remote = URL("https://pushok.shop/api/v1/public-config").openConnection() as HttpsURLConnection
            val owned = remote
            active.setAbort { owned.disconnect() }
            check()
            remote.instanceFollowRedirects = false
            remote.connectTimeout = active.timeout(3500)
            remote.readTimeout = active.timeout(4500)
            require(remote.responseCode == 200)
            check()
            val body = ByteArrayOutputStream()
            remote.inputStream.use { input ->
                val buffer = ByteArray(2048)
                while (true) {
                    check()
                    remote.readTimeout = active.timeout(4500)
                    val n = input.read(buffer)
                    check()
                    if (n < 0) break
                    require(body.size() + n <= 16384)
                    body.write(buffer, 0, n)
                }
            }
            check()
            val url = Uri.parse(JSONObject(body.toString("UTF-8")).getString("proxy_url"))
            require(url.scheme == "https" && url.encodedAuthority == "t.me" && url.path == "/proxy")
            val host = url.getQueryParameter("server").orEmpty()
            val port = url.getQueryParameter("port")?.toIntOrNull()
            val secret = url.getQueryParameter("secret").orEmpty()
            require(host.length in 1..253 && host.matches(Regex("[A-Za-z0-9.:-]+")))
            require(port != null && port in 1..65535 && secret.matches(Regex("[a-fA-F0-9]{32,512}")))
            return Uri.Builder().scheme("tg").authority("proxy").appendQueryParameter("server", host)
                .appendQueryParameter("port", port.toString()).appendQueryParameter("secret", secret).build()
        } finally {
            active.setAbort(null)
            // DNS, stream acquisition/close and disconnect all belong to the bounded worker.
            try { remote?.disconnect() } catch (_: Exception) { }
        }
    }
}
