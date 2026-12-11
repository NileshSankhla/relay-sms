package `in`.relaysms.v2.crypto

private const val HEX_CHARS = "0123456789abcdef"

internal fun ByteArray.toHexString(): String {
    val out = CharArray(size * 2)
    for (i in indices) {
        val b = this[i].toInt() and 0xFF
        out[i * 2] = HEX_CHARS[b ushr 4]
        out[i * 2 + 1] = HEX_CHARS[b and 0x0F]
    }
    return String(out)
}

private fun hexNibble(c: Char): Int = when (c) {
    in '0'..'9' -> c - '0'
    in 'a'..'f' -> c - 'a' + 10
    else -> throw IllegalArgumentException("Invalid hex char")
}

internal fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0) { "Odd hex length" }
    val out = ByteArray(length / 2)
    for (i in out.indices) {
        out[i] = ((hexNibble(this[i * 2]) shl 4) or hexNibble(this[i * 2 + 1])).toByte()
    }
    return out
}
