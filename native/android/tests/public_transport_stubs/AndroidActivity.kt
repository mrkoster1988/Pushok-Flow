package android.app

import android.content.Context

open class Activity : Context() {
    var isFinishing = false
    var isDestroyed = false
}
