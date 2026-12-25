package com.frankey.bilicache

/** Converts the numeric aid stored by Bilibili cache metadata to its canonical BV id. */
object BiliIdConverter {
    private const val XOR_CODE = 23_442_827_791_579L
    private const val MAX_AID = 1L shl 51
    private const val BASE = 58L
    private const val ALPHABET = "FcwAPNKTMug3GV5Lj7EJnHpWsx4tb8haYeviqBz6rkCy12mUSDQX9RdoZf"

    fun avToBv(aid: Long): String? {
        if (aid < 1L || aid >= MAX_AID) return null
        val chars = charArrayOf('B', 'V', '1', '0', '0', '0', '0', '0', '0', '0', '0', '0')
        var value = (MAX_AID or aid) xor XOR_CODE
        var index = chars.lastIndex
        while (value > 0L && index >= 0) {
            chars[index] = ALPHABET[(value % BASE).toInt()]
            value /= BASE
            index -= 1
        }
        chars.swap(3, 9)
        chars.swap(4, 7)
        return String(chars)
    }

    private fun CharArray.swap(first: Int, second: Int) {
        val value = this[first]
        this[first] = this[second]
        this[second] = value
    }
}
