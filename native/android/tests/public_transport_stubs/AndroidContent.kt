package android.content

import android.content.pm.PackageManager
import java.nio.file.Files

open class Context {
    val filesDir = Files.createTempDirectory("pushok-public-transport-").toFile()
    val packageName = "shop.pushok.flow.fixture"
    val packageManager = PackageManager()
    val applicationContext: Context get() = this
}
