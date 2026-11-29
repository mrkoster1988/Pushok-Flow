package android.os

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

object Build {
    object VERSION { const val SDK_INT = 35 }
    object VERSION_CODES { const val P = 28 }
}
class Looper { companion object { fun getMainLooper() = Looper() } }
class Handler(looper: Looper) {
    fun post(action: Runnable): Boolean { queue.put(action); return true }
    companion object {
        private val queue = LinkedBlockingQueue<Runnable>()
        fun runNext() = (queue.poll(2, TimeUnit.SECONDS) ?: error("Missing main callback")).run()
        fun drain() { while (true) (queue.poll() ?: return).run() }
    }
}
