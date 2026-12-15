package edu.cornell.cs.multilist.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IdTest {
    /** Text and bytes convert both ways, and the text is canonical. */
    @Test
    fun convert() {
        val text = "00ff7f80-0001-4abc-8def-fedcba987654"
        val id = Id.parse(text)
        assertEquals(text, id.toString())
        val bytes = id.toBytes()
        assertEquals(16, bytes.size)
        assertEquals(0x00, bytes[0].toInt() and 0xff)
        assertEquals(0xff, bytes[1].toInt() and 0xff)
        assertEquals(0x54, bytes[15].toInt() and 0xff)
        assertEquals(id, Id.of(bytes))
        assertEquals(id.hashCode(), Id.parse(text).hashCode())
        assertNull(Id.parseOrNull(text.uppercase()))
        assertNull(Id.parseOrNull(text.replace('-', '0')))
        assertNull(Id.parseOrNull(text + "0"))
        assertNull(Id.parseOrNull("g" + text.substring(1)))
        assertFailsWith<IllegalArgumentException> { Id.parse("") }
    }

    /** IDs order as their text does, including with the high bit of a word set. */
    @Test
    fun orderAsText() {
        val texts = listOf(
            "00000000-0000-0000-0000-000000000000", "7fffffff-ffff-ffff-ffff-ffffffffffff",
            "80000000-0000-0000-0000-000000000000", "ffffffff-0000-0000-0000-000000000000",
            "ffffffff-ffff-ffff-ffff-ffffffffffff",
        ) + (1..50).map { randomId().toString() }
        val byText = texts.sorted()
        assertEquals(byText, texts.map { Id.parse(it) }.sorted().map { it.toString() })
    }

    /** Random IDs are version 4 with the RFC 4122 variant. */
    @Test
    fun random() {
        val text = randomId().toString()
        assertEquals('4', text[14])
        assertTrue(text[19] in "89ab")
    }
}
