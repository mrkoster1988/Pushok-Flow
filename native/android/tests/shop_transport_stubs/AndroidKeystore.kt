package android.security.keystore

class KeyGenParameterSpec : java.security.spec.AlgorithmParameterSpec {
    class Builder(alias: String, purposes: Int) {
        fun setDigests(vararg digests: String) = this
        fun build() = KeyGenParameterSpec()
    }
}
object KeyProperties {
    const val PURPOSE_SIGN = 4
    const val DIGEST_SHA256 = "SHA-256"
}
