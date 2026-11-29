package android.util

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/** Real disposable files; the store suite separately covers AtomicFile failure semantics. */
class AtomicFile(val baseFile: File) {
    private val pending = File(baseFile.path + ".new")
    fun openRead() = FileInputStream(baseFile)
    fun startWrite(): FileOutputStream = FileOutputStream(pending)
    fun finishWrite(stream: FileOutputStream) { stream.close(); check(pending.renameTo(baseFile)) }
    fun failWrite(stream: FileOutputStream) { stream.close(); pending.delete() }
}
