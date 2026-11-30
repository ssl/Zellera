package zel.wired.chest

internal object ChestRows {
    const val MAX_TEXT = 255

    fun tiny(value: Int): Int = value.coerceIn(Byte.MIN_VALUE.toInt(), Byte.MAX_VALUE.toInt())
}
