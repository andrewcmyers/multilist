package edu.cornell.cs.multilist.sharing

import edu.cornell.cs.multilist.Fixtures
import edu.cornell.cs.multilist.model.isCanonicalId
import edu.cornell.cs.multilist.model.randomId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

class WireJsonTest {
    /** The snapshots and actions recorded from the Java model decode and encode back unchanged. */
    @Test
    fun rewriteTheRecordedWireFormat() {
        var checked = 0
        for (line in Fixtures.WIRE_TXT.lines()) {
            val space = line.indexOf(' ')
            if (space < 0) continue
            val label = line.substring(0, space)
            val rest = line.substring(space + 1)
            when {
                line.startsWith("snapshot {") || line.startsWith("snapshot reparsed ") -> {
                    val json = Json.parseToJsonElement(rest.substringAfter("reparsed ")).jsonObject
                    assertEquals(json, WireJson.snapshot(WireJson.snapshot(json)))
                    checked++
                }
                line.startsWith("stored graph ") -> {
                    val json = Json.parseToJsonElement(line.removePrefix("stored graph ")).jsonObject
                    assertEquals(json, WireJson.storedGraph(WireJson.storedGraph(json)))
                    checked++
                }
                label == "actions" || line.startsWith("actions reparsed ") -> {
                    val json = Json.parseToJsonElement(rest.substringAfter("reparsed ")).jsonArray
                    assertEquals(json, WireJson.actions(json.map { WireJson.action(it.jsonObject) }))
                    checked++
                }
            }
        }
        assertEquals(7, checked)
    }

    /** Text is measured as org.json quotes it. */
    @Test
    fun measureTextAsOrgJson() {
        assertEquals(2, WireJson.textBytes(""))
        assertEquals(7, WireJson.textBytes("plain"))
        assertEquals(6, WireJson.textBytes("a\"b"))
        assertEquals(5, WireJson.textBytes("</"))
        assertEquals(4, WireJson.textBytes("a/"))
        assertEquals(4, WireJson.textBytes("é"))
        assertEquals(8, WireJson.textBytes("\u0085"))
        assertEquals(8, WireJson.textBytes(" "))
        assertEquals(5, WireJson.textBytes("中"))
        assertEquals(6, WireJson.textBytes("😀"))
        assertEquals(3, WireJson.textBytes("\ud83d"))
    }

    /** Only lowercase canonical UUIDs are IDs. */
    @Test
    fun acceptOnlyCanonicalIds() {
        val id = randomId().toString()
        assertTrue(isCanonicalId(id))
        assertEquals('4', id[14])
        assertEquals(id, WireJson.id(id).toString())
        assertFalse(isCanonicalId(id.uppercase()))
        assertFailsWith<JsonFormatException> { WireJson.id("1-1-1-1-1") }
        assertFailsWith<JsonFormatException> { WireJson.id(id + "0") }
        assertTrue((1..100).map { randomId() }.toSet().size == 100)
    }

    /** Actions with fields outside their kind are rejected. */
    @Test
    fun rejectMalformedActions() {
        val complete = Json.parseToJsonElement(
            """{"opId":"${randomId()}","itemId":"${randomId()}","type":"completeItem"}""",
        ).jsonObject
        WireJson.action(complete)
        assertFailsWith<JsonFormatException> { WireJson.action(JsonObject(complete + ("extra" to JsonArray(emptyList())))) }
        assertFailsWith<JsonFormatException> { WireJson.action(JsonObject(complete - "itemId")) }
    }
}

private typealias JsonObject = kotlinx.serialization.json.JsonObject
