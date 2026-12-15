package edu.cornell.cs.multilist.model

import kotlin.jvm.JvmStatic

/**
 * A UUID, which names an item, link, operation, completion, or user. It holds its 128 bits as
 * four words, most significant first. Its text, on the wire and in saved state, is the canonical
 * form: lowercase hexadecimal digits in groups of 8, 4, 4, 4, and 12. IDs order as their text does.
 */
class Id private constructor(
    private val w0: Int,
    private val w1: Int,
    private val w2: Int,
    private val w3: Int,
) : Comparable<Id> {
    override fun equals(other: Any?): Boolean =
        other is Id && w0 == other.w0 && w1 == other.w1 && w2 == other.w2 && w3 == other.w3

    override fun hashCode(): Int = ((w0 * 31 + w1) * 31 + w2) * 31 + w3

    override fun compareTo(other: Id): Int {
        if (w0 != other.w0) return unsigned(w0).compareTo(unsigned(other.w0))
        if (w1 != other.w1) return unsigned(w1).compareTo(unsigned(other.w1))
        if (w2 != other.w2) return unsigned(w2).compareTo(unsigned(other.w2))
        return unsigned(w3).compareTo(unsigned(other.w3))
    }

    private fun word(i: Int): Int = when (i) {
        0 -> w0
        1 -> w1
        2 -> w2
        else -> w3
    }

    /** Return the 16 bytes, most significant first. */
    fun toBytes(): ByteArray {
        val bytes = ByteArray(16)
        for (i in 0 until 16) bytes[i] = (word(i / 4) ushr (24 - 8 * (i % 4))).toByte()
        return bytes
    }

    /** Return the canonical text. */
    override fun toString(): String {
        val text = CharArray(36)
        var at = 0
        for (i in 0 until 32) {
            if (i == 8 || i == 12 || i == 16 || i == 20) text[at++] = '-'
            text[at++] = HEX[(word(i / 8) ushr (28 - 4 * (i % 8))) and 0xf]
        }
        return text.concatToString()
    }

    companion object {
        private const val HEX = "0123456789abcdef"

        private fun unsigned(word: Int): Int = word xor Int.MIN_VALUE

        /** Return the ID whose canonical text is [text], or null if [text] is not canonical. */
        @JvmStatic
        fun parseOrNull(text: String): Id? {
            if (text.length != 36) return null
            val words = IntArray(4)
            var digits = 0
            for (at in 0 until 36) {
                val c = text[at]
                if (at == 8 || at == 13 || at == 18 || at == 23) {
                    if (c != '-') return null
                    continue
                }
                val value = when (c) {
                    in '0'..'9' -> c - '0'
                    in 'a'..'f' -> c - 'a' + 10
                    else -> return null
                }
                words[digits / 8] = (words[digits / 8] shl 4) or value
                digits++
            }
            return Id(words[0], words[1], words[2], words[3])
        }

        /** Return the ID whose canonical text is [text]. Throws IllegalArgumentException if it is not canonical. */
        @JvmStatic
        fun parse(text: String): Id = parseOrNull(text) ?: throw IllegalArgumentException("Expected a canonical UUID.")

        /** Return the ID with the 16 [bytes], most significant first. */
        @JvmStatic
        fun of(bytes: ByteArray): Id {
            require(bytes.size == 16) { "An ID has 16 bytes." }
            val words = IntArray(4)
            for (i in 0 until 16) words[i / 4] = (words[i / 4] shl 8) or (bytes[i].toInt() and 0xff)
            return Id(words[0], words[1], words[2], words[3])
        }

        /** Return a new random (version 4) ID from a cryptographically strong source, since IDs are capabilities. */
        @JvmStatic
        fun random(): Id {
            val bytes = secureRandomBytes(16)
            bytes[6] = ((bytes[6].toInt() and 0x0f) or 0x40).toByte() // Version 4.
            bytes[8] = ((bytes[8].toInt() and 0x3f) or 0x80).toByte() // The RFC 4122 variant.
            return of(bytes)
        }
    }
}
