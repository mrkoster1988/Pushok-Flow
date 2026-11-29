package android.content.pm

class Signature(private val bytes: ByteArray) { fun toByteArray() = bytes.copyOf() }
class SigningInfo(val apkContentsSigners: Array<Signature>)
class PackageInfo(val signingInfo: SigningInfo, val signatures: Array<Signature>)

class PackageManager {
    companion object {
        const val GET_SIGNING_CERTIFICATES = 1
        const val GET_SIGNATURES = 2
        var certificate = byteArrayOf()
    }
    fun getPackageInfo(name: String, flags: Int): PackageInfo {
        val signers = arrayOf(Signature(certificate))
        return PackageInfo(SigningInfo(signers), signers)
    }
}
