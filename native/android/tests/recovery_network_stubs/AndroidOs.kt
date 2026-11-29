package android.os

class Parcel private constructor() {
    private var value: Int? = null
    private var recycled = false
    fun writeInt(value: Int) { check(!recycled); this.value = value }
    fun readInt(): Int { check(!recycled); return value!! }
    fun setDataPosition(position: Int) { check(!recycled && position == 0) }
    fun recycle() { check(!recycled); recycled = true; recycledCount++ }
    companion object {
        var obtainedCount = 0
        var recycledCount = 0
        fun obtain(): Parcel = Parcel().also { obtainedCount++ }
    }
}
