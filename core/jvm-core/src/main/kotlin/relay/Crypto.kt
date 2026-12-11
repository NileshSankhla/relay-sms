package relay

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Cryptographic primitive boundary for Relay SMS v2.
 * Stage 4 Android supplies Lazysodium (Android); JVM tests supply Lazysodium (Java).
 */
interface Crypto {
    fun blake2b256(input: ByteArray): ByteArray
    fun signKeypair(): Pair<ByteArray, ByteArray>
    fun boxKeypair(): Pair<ByteArray, ByteArray>
    fun signDetached(message: ByteArray, secretKey: ByteArray): ByteArray
    fun verifyDetached(signature: ByteArray, message: ByteArray, publicKey: ByteArray): Boolean
    fun boxSeal(plaintext: ByteArray, recipientBoxPk: ByteArray): ByteArray
    fun boxSealOpen(ciphertext: ByteArray, recipientBoxPk: ByteArray, recipientBoxSk: ByteArray): ByteArray?
}

private const val HEX_CHARS = "0123456789abcdef"

internal fun ByteArray.hex(): String {
    val chars = CharArray(size * 2)
    for (i in indices) {
        val b = this[i].toInt() and 0xff
        chars[i * 2] = HEX_CHARS[b ushr 4]
        chars[i * 2 + 1] = HEX_CHARS[b and 0x0f]
    }
    return String(chars)
}

private fun decodeHexNibble(c: Char): Int = when (c) {
    in '0'..'9' -> c - '0'
    in 'a'..'f' -> c - 'a' + 10
    else -> throw IllegalArgumentException("Invalid lowercase hex character")
}

internal fun String.bytes(): ByteArray {
    require(length % 2 == 0) { "Odd hex length" }
    val out = ByteArray(length / 2)
    for (i in out.indices) {
        out[i] = ((decodeHexNibble(this[i * 2]) shl 4) or decodeHexNibble(this[i * 2 + 1])).toByte()
    }
    return out
}

internal fun hexField(value: String, bytes: Int): Boolean =
    value.length == bytes * 2 && value.all { it in '0'..'9' || it in 'a'..'f' }

internal fun strictText(bytes: ByteArray): String =
    Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()

internal fun decodeStrictUtf8(bytes: ByteArray, offset: Int, length: Int) {
    Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes, offset, length))
}

/** Encode valid UTF-8 truncated on a Unicode code-point boundary; reject lone surrogates. */
internal fun encodeTruncatedUtf8(text: String, maxBytes: Int): Pair<ByteArray, Boolean> {
    require(maxBytes >= 0)
    // Validate entire input has no unpaired UTF-16 surrogates before encoding/truncating.
    var check = 0
    while (check < text.length) {
        val c = text[check]
        if (Character.isHighSurrogate(c)) {
            require(check + 1 < text.length && Character.isLowSurrogate(text[check + 1])) { "Invalid UTF-16 surrogate" }
            check += 2
        } else {
            require(!Character.isLowSurrogate(c)) { "Invalid UTF-16 surrogate" }
            check += 1
        }
    }
    val encoder = Charsets.UTF_8.newEncoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    val full = try {
        val bb = encoder.encode(java.nio.CharBuffer.wrap(text))
        ByteArray(bb.remaining()).also { bb.get(it) }
    } catch (_: CharacterCodingException) {
        throw IllegalArgumentException("Invalid UTF-8 text")
    }
    if (full.size <= maxBytes) return full to false
    var end = maxBytes
    // Step back from any UTF-8 continuation bytes (10xxxxxx) to the code-point boundary.
    while (end > 0 && (full[end].toInt() and 0xC0) == 0x80) end--
    // Notice: if full[end] starts a multi-byte sequence whose length exceeds maxBytes, `end` is its start byte,
    // so copying 0..<end cuts before that incomplete code point cleanly.
    return full.copyOf(end) to true
}

internal fun domain(kind: String) = "relaysms/v2/$kind\u0000".toByteArray(Charsets.US_ASCII)

internal fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(8192)
    var total = 0
    while (true) {
        val read = input.read(buf)
        if (read < 0) break
        total += read
        require(total <= maxBytes) { "Response exceeded $maxBytes bytes" }
        out.write(buf, 0, read)
    }
    return out.toByteArray()
}
