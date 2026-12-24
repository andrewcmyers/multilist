package edu.cornell.cs.multilist.model

import edu.cornell.cs.multilist.Fixtures
import edu.cornell.cs.multilist.sharing.JsonFormatException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

class StorageJsonTest {
    private val state = Json.parseToJsonElement(Fixtures.STATE_JSON).jsonObject

    /**
     * A checklist written by another program may leave out every item field but id and name. An
     * item without completed is complete if it has children and all are, at every level.
     */
    @Test
    fun readAChecklistWithFieldsLeftOut() {
        fun id(n: Int) = "00000000-0000-4000-8000-00000000000$n"
        fun link(child: Int, n: Int) = """{"itemId": "${id(child)}", "id": "${id(n)}"}"""
        val text = """{"format": "multilist", "version": 1, "kind": "checklist", "root": "${id(1)}", "items": [
            {"id": "${id(1)}", "name": "Trip", "children": [${link(2, 5)}, ${link(3, 6)}]},
            {"id": "${id(2)}", "name": "Pack", "children": [${link(4, 7)}]},
            {"id": "${id(3)}", "name": "Book hotel", "completed": true},
            {"id": "${id(4)}", "name": "Socks", "completed": true}]}"""
        val trip = StorageJson.checklist(Json.parseToJsonElement(text).jsonObject)
        val (pack, hotel) = trip.orderedKids().toList()
        assertTrue(trip.isComplete() && pack.isComplete() && hotel.isComplete())
        assertEquals("", trip.note())
        assertEquals(null, trip.dueDate())
        assertFalse(trip.removeWhenComplete())
        assertTrue(trip.showComplete())

        val socksOpen = text.replace(""""name": "Socks", "completed": true""", """"name": "Socks"""")
        val reopened = StorageJson.checklist(Json.parseToJsonElement(socksOpen).jsonObject)
        assertFalse(reopened.isComplete(), "An open item two levels down leaves the list open.")
        assertFalse(reopened.orderedKids().first().isComplete())
    }

    /**
     * IDs may be any strings, an item without one has its name as its ID, and a link without one
     * gets a new one. A string that is not a canonical UUID stands for the same new ID wherever it
     * appears.
     */
    @Test
    fun readIdsThatAreAnyStrings() {
        val text = """{"format": "multilist", "version": 1, "kind": "checklist", "root": "Trip", "items": [
            {"name": "Trip", "children": [{"itemId": "pack", "id": "1"}, {"itemId": "Socks"}]},
            {"id": "pack", "name": "Pack", "children": [{"itemId": "Socks"}]},
            {"name": "Socks"}]}"""
        val trip = StorageJson.checklist(Json.parseToJsonElement(text).jsonObject)
        val (pack, socks) = trip.orderedKids().toList()
        assertEquals(listOf("Pack", "Socks"), listOf(pack.name(), socks.name()))
        assertTrue(pack.hasKid(socks), "Socks is one item in both lists.")
        assertEquals(3, setOf(trip.id(), pack.id(), socks.id()).size)
        assertEquals(trip.id(), StorageJson.checklist(StorageJson.checklist(trip)).id(), "Written IDs read back as themselves.")

        assertFailsWith<JsonFormatException>("Two items named Socks without IDs have the same ID.") {
            StorageJson.checklist(Json.parseToJsonElement(text.replace("""{"name": "Socks"}""", """{"name": "Socks"}, {"name": "Socks"}""")).jsonObject)
        }
        assertFailsWith<JsonFormatException>("Two links have the ID 1.") {
            StorageJson.checklist(Json.parseToJsonElement(text.replace("""{"itemId": "Socks"}]}""", """{"itemId": "Socks", "id": "1"}]}""")).jsonObject)
        }
        assertFailsWith<JsonFormatException>("A link names no item.") {
            StorageJson.checklist(Json.parseToJsonElement(text.replace(""""itemId": "pack"""", """"itemId": "Pack"""")).jsonObject)
        }
    }

    /** The saved state recorded from the Java model reads and writes back unchanged. */
    @Test
    fun rewriteTheRecordedState() {
        val model = StorageJson.model(state)
        assertEquals(state, StorageJson.model(model))
        assertEquals(state, StorageJson.model(restart(model)))
        val sharing = model.sharing()
        assertEquals(2, sharing.subscriptions().size)
        assertTrue(sharing.hasPending())
        assertEquals("https://lists.example", sharing.home())
    }

    /** The Shared item, with its server, its claim, and removals and additions not yet sent, survives a reload. */
    @Test
    fun roundTripTheSharedItem() {
        val root = Item()
        Item("Errands", root)
        val model = Model(root)
        val sharing = model.sharing()
        assertTrue(sharing.createFolder(root, "https://lists.example"))
        assertFalse(sharing.createFolder(root, "https://lists.example"), "There is one Shared item.")
        val removed = randomId()
        sharing.noteRemovedFromFolder(listOf(removed))
        val added = randomId()
        sharing.folder!!.additions.add(added)
        assertEquals(sharing.folder!!.item, root.orderedKids().first(), "Shared comes first.")
        assertEquals("https://lists.example", sharing.home())

        val saved = StorageJson.model(model)
        val restored = StorageJson.model(saved)
        assertEquals(saved, StorageJson.model(restored))
        val folder = restored.sharing().folder!!
        assertEquals("Shared", folder.item.name())
        assertEquals(restored.root.orderedKids().first(), folder.item)
        assertEquals("https://lists.example", folder.origin)
        assertTrue(folder.claim)
        assertEquals(setOf(removed), folder.removals)
        assertEquals(setOf(added), folder.additions)

        assertTrue(restored.sharing().dissolveFolder(restored.root), "An empty Shared is removed.")
        assertEquals(null, restored.sharing().folder)
        assertEquals(listOf("Errands"), restored.root.orderedKids().map { it.name() })
    }

    /** Shared children, repeated links, completion, dates, and display settings survive a reload. */
    @Test
    fun roundTripGraphFeatures() {
        val root = Item()
        val trip = Item("Trip", root)
        val packing = Item("Packing", root)
        val shoes = Item("Shoes", trip)
        packing.addKid(shoes)
        val socks = Item("Socks", shoes)
        val extraLink = randomId()
        shoes.addSharedKid(socks, extraLink)
        shoes.setNote("Walking shoes\nand \"boots\" \$5")
        shoes.setDueDate(MilliDate(1765100000000L))
        shoes.setRemoveOnFulfill(true)
        trip.setShowComplete(false)
        socks.setCompleted(true, MilliDate(0))
        val done = Item("Shared done", packing)
        done.applyCompletionIds(listOf(randomId()))

        val model = Model(root)
        val saved = StorageJson.model(model)
        val restored = StorageJson.model(saved)
        assertEquals(saved, StorageJson.model(restored))
        val restoredTrip = restored.root.orderedKids().first()
        val restoredShoes = restoredTrip.first()
        val restoredSocks = restoredShoes.first()
        assertFalse(restoredTrip.showComplete())
        assertTrue(restoredShoes.removeWhenComplete())
        assertEquals("Walking shoes\nand \"boots\" \$5", restoredShoes.note())
        assertEquals(1765100000000L, restoredShoes.dueDate()!!.getTimeMillis())
        assertTrue(restoredShoes.linkIds(restoredSocks).contains(extraLink))
        assertTrue(restoredSocks.isComplete() && restoredShoes.isComplete())
        val restoredPacking = restored.root.orderedKids().toList()[1]
        assertTrue(restoredPacking.hasKid(restoredShoes))

        val checklist = StorageJson.checklist(StorageJson.checklist(trip))
        assertTrue(checklist.isRoot() && checklist.name() == "Trip" && checklist.numKids() == 1)
        assertFalse(StorageJson.isModel(StorageJson.checklist(trip)))
    }

    /** Malformed or unsupported documents are rejected. */
    @Test
    fun rejectInvalidDocuments() {
        val root = Item()
        val a = Item("A", root)
        val b = Item("B", a)
        val valid = StorageJson.model(Model(root))
        StorageJson.model(valid)

        rejects(valid.with("version", JsonPrimitive(StorageJson.VERSION + 1)))
        rejects(valid.with("format", JsonPrimitive("other")))
        rejects(valid.with("kind", JsonPrimitive("other")))
        rejects(valid.with("root", JsonPrimitive(randomId().toString())))
        rejects(valid.withItem(b.id()) { it.with("children", JsonArray(listOf(link(a.id())))) })
        rejects(valid.withItem(a.id()) { it.with("children", JsonArray(it["children"]!!.jsonArray + link(root.id()))) })
        rejects(valid.withItem(b.id()) { it.with("children", JsonArray(listOf(link(randomId())))) })
        rejects(valid.withItem(b.id()) { it.with("completed", JsonPrimitive(true)).with("completionIds", JsonArray(emptyList())) })
        rejects(valid.withItem(b.id()) { JsonObject(it - "name") })
        rejects(valid.withItem(b.id()) { it.with("showCompleted", JsonPrimitive("yes")) })
        rejects(valid.withItem(b.id()) { it.with("sort", JsonPrimitive("size")) })
        rejects(valid.withItem(b.id()) { it.with("due", JsonPrimitive(1.5)) })
        rejects(valid.withItem(b.id()) { it.with("name", JsonPrimitive(3)) })
        assertFailsWith<JsonFormatException> { StorageJson.checklist(valid) }
    }

    private fun rejects(document: JsonObject) {
        assertFailsWith<JsonFormatException> { StorageJson.model(document) }
    }

    private fun link(child: Id): JsonObject =
        JsonObject(mapOf("itemId" to JsonPrimitive(child.toString()), "id" to JsonPrimitive(randomId().toString())))
}

/** Return a copy of this object with [key] set to [value]. */
internal fun JsonObject.with(key: String, value: kotlinx.serialization.json.JsonElement): JsonObject = JsonObject(this + (key to value))

/** Return a copy of this document with the record of the item [id] changed by [change]. */
internal fun JsonObject.withItem(id: Id, change: (JsonObject) -> JsonObject): JsonObject {
    val items = this["items"]!!.jsonArray.map {
        val record = it.jsonObject
        if ((record["id"] as JsonPrimitive).content == id.toString()) change(record) else record
    }
    return with("items", JsonArray(items))
}
