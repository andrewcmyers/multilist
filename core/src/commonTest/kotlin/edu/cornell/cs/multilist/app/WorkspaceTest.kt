package edu.cornell.cs.multilist.app

import edu.cornell.cs.multilist.model.Item
import edu.cornell.cs.multilist.model.Model
import edu.cornell.cs.multilist.model.Position
import edu.cornell.cs.multilist.model.SortOrder
import edu.cornell.cs.multilist.model.randomId
import edu.cornell.cs.multilist.sharing.ChecklistUnavailable
import edu.cornell.cs.multilist.sharing.SharingException
import edu.cornell.cs.multilist.sharing.SharingProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class WorkspaceTest {
    private class Keys : KeyStore {
        val keys = HashMap<String, String>()
        override fun key(origin: String): String? = keys[origin]
        override fun saveKey(origin: String, key: String) {
            keys[origin] = key
        }
    }

    private val server = "https://lists.example"

    private fun child(workspace: Workspace, name: String): Item =
        workspace.position.current().first { it.name() == name }

    /** Private items are created, renamed in place, checked off, selected, and copied locally. */
    @Test
    fun editPrivateChecklists() {
        val workspace = Workspace.load(null, Keys())
        workspace.newItem(false, "Groceries")
        workspace.newItem(false, "Hardware")
        workspace.open(child(workspace, "Groceries"))
        workspace.newItem(false, null)
        val unnamed = workspace.editedItem()!!
        workspace.finishEditing("Milk")
        assertEquals("Milk", unnamed.name())
        assertNull(workspace.editedItem())
        assertFalse(unnamed.isComplete())

        assertFalse(workspace.tap(unnamed))
        assertTrue(unnamed.isComplete())
        assertFalse(workspace.tap(unnamed))
        assertFalse(unnamed.isComplete())

        workspace.toggleSelected(unnamed)
        assertTrue(workspace.isSelected(unnamed))
        workspace.up()
        workspace.open(child(workspace, "Hardware"))
        workspace.paste()
        assertTrue(child(workspace, "Milk") === unnamed)
        workspace.clearSelection()
        assertEquals(0, workspace.selectionSize())
        workspace.up()
        assertTrue(workspace.tap(child(workspace, "Groceries")), "An item with incomplete children opens.")
        assertEquals("Groceries", workspace.position.current().name())

        workspace.setNote("From the market")
        workspace.setDueDate(null, 1765100000000L)
        assertEquals("From the market", workspace.position.current().note())
        assertEquals(1765100000000L, workspace.position.current().dueDate()!!.getTimeMillis())

        val restored = Workspace.load(workspace.save(), Keys())
        assertEquals(listOf("Groceries", "Hardware"), restored.position.current().orderedKids().map { it.name() })
    }

    /** Sorting is a setting of each list on this device: new items follow it, and choosing it again turns it off. */
    @Test
    fun sortAsAView() {
        val workspace = Workspace.load(null, Keys())
        workspace.newItem(false, "Fruit")
        workspace.open(child(workspace, "Fruit"))
        workspace.newItem(false, "Pears")
        workspace.newItem(false, "Apples")
        fun shown() = workspace.position.items().map { it.name() }
        workspace.sort(SortOrder.ALPHABETIC)
        assertEquals(listOf("Apples", "Pears"), shown())
        workspace.newItem(false, "Figs")
        assertEquals(listOf("Apples", "Figs", "Pears"), shown())
        assertEquals(listOf("Pears", "Apples", "Figs"), workspace.position.current().orderedKids().map { it.name() })

        val restored = Workspace.load(workspace.save(), Keys())
        restored.open(child(restored, "Fruit"))
        assertEquals(SortOrder.ALPHABETIC, restored.position.current().sortOrder())
        assertEquals(listOf("Apples", "Figs", "Pears"), restored.position.items().map { it.name() })

        // Sharing a sorted list gives the server the order added, so every device starts the same.
        val publish = restored.publish("$server/", "key")
        publish.finish(200, publish.request.body!!)
        val reader = Workspace.load(null, Keys())
        reader.attach(publish.link).finish(200, publish.request.body!!)
        assertEquals(listOf("Pears", "Apples", "Figs"), reader.position.items().map { it.name() })

        workspace.sort(SortOrder.ALPHABETIC)
        assertEquals(listOf("Pears", "Apples", "Figs"), shown())
        assertFalse(workspace.save().contains("\"sort\""), "No setting is saved when unsorted.")
    }

    /** A one-shot item disappears from its parents when completed. */
    @Test
    fun completeAOneShotItem() {
        val workspace = Workspace.load(null, Keys())
        workspace.newItem(true, "Call the plumber")
        val call = child(workspace, "Call the plumber")
        workspace.tap(call)
        assertTrue(workspace.position.current().none { it === call })
    }

    /** An export imports as a copy with new IDs, added or restored. */
    @Test
    fun exportAndImport() {
        val workspace = Workspace.load(null, Keys())
        workspace.newItem(false, "Trip")
        val trip = child(workspace, "Trip")
        workspace.open(trip)
        workspace.newItem(false, "Tent")
        val checklist = workspace.export()
        workspace.up()
        val backup = workspace.export()

        val imported = workspace.readImport(checklist) as Item
        assertEquals("Trip", imported.name())
        assertTrue(imported.id() != trip.id())
        workspace.addChecklist(imported)
        assertEquals(2, workspace.position.current().numKids())
        val model = workspace.readImport(backup) as Model
        workspace.restore(model)
        assertSame(model, workspace.model)
        assertEquals(listOf("Trip"), workspace.position.current().map { it.name() })
        assertFailsWith<Item.Warning> { workspace.readImport("not json") }
        assertFailsWith<Item.Warning> { workspace.readImport("{\"format\": \"other\"}") }
    }

    /**
     * Publishing, attaching, shared edits that need a key, and a sync with a rejected edit, with
     * the server's responses made from the requests.
     */
    @Test
    fun shareThroughExchanges() {
        val authorKeys = Keys()
        val author = Workspace.load(null, authorKeys)
        author.newItem(false, "Trip")
        author.open(child(author, "Trip"))
        author.newItem(false, "Tent")
        assertFailsWith<SharingException> { author.publish("ftp://lists.example", "key") }
        val publish = author.publish("$server/", " key ")
        assertEquals("PUT", publish.request.method)
        assertEquals("key", publish.request.authorization)
        assertFailsWith<Item.Warning>("Only one request at a time.") { author.attach(publish.link) }
        publish.finish(200, publish.request.body!!)
        assertEquals(publish.link, author.publishedLink())
        assertEquals("key", authorKeys.keys[server])
        val published = publish.request.body!!

        val reader = Workspace.load(null, Keys())
        val attach = reader.attach(publish.link)
        assertEquals("GET", attach.request.method)
        attach.finish(200, published)
        val tent = child(reader, "Tent")
        assertTrue(reader.isShared(tent))
        assertFailsWith<KeyRequired> { reader.newItem(false, "Lantern") }
        assertFailsWith<Item.Warning> { reader.newItem(false, " ") }
        reader.saveStorageKey("key")
        reader.newItem(false, "Lantern")
        reader.rename(tent, "Big tent")
        assertEquals("Big tent", tent.name())

        val run = reader.startSync(true, 0)!!
        val request = run.next()!!
        assertEquals("POST", request.method)
        assertEquals(publish.link + "/sync", request.url)
        val operations = Json.parseToJsonElement(request.body!!).jsonObject["operations"]!!.jsonArray
        assertEquals(2, operations.size)
        // The server accepts the new item but rejects the rename, and sends its unchanged graph.
        val outcomes = buildJsonArray {
            for ((index, operation) in operations.withIndex()) {
                add(
                    buildJsonObject {
                        put("opId", operation.jsonObject["opId"]!!.jsonPrimitive.content)
                        put("status", if (index == 0) "accepted" else "conflict")
                    },
                )
            }
        }
        val reply = buildJsonObject {
            put("snapshot", Json.parseToJsonElement(published))
            put("cursor", randomId())
            put("outcomes", outcomes)
        }
        run.receive(200, reply.toString())
        assertNull(run.next())
        val report = reader.finishSync(run)
        assertTrue(report.conflict)
        assertEquals("Some shared edits were rejected. Review saved edits from the menu.", report.warning(false))
        assertEquals("Tent", child(reader, "Tent").name())
        assertEquals(listOf("Tent — name: Big tent"), reader.drafts())
        reader.clearDrafts()
        assertTrue(reader.drafts().isEmpty())
    }

    /** A checklist the server no longer has is dropped, keeping its local copy. */
    @Test
    fun dropAnUnavailableChecklist() {
        val author = Workspace.load(null, Keys())
        author.newItem(false, "Trip")
        author.open(child(author, "Trip"))
        val publish = author.publish(server, "key")
        publish.finish(200, publish.request.body!!)

        val run = author.startSync(true, 0)!!
        run.receive(404, "")
        val report = author.finishSync(run)
        assertTrue(report.unavailable && report.changed)
        assertEquals("A shared list is unavailable. Its local copy was kept.", report.warning(true))
        assertNull(author.publishedLink())
        assertFalse(author.isShared(author.position.current()))
        assertFailsWith<Item.Warning> { author.startSync(true, 0) }
    }

    /** Automatic syncs wait for the cadence and only include checklists in view. */
    @Test
    fun scheduleAutomaticSyncs() {
        val author = Workspace.load(null, Keys())
        author.newItem(false, "Trip")
        author.newItem(false, "Private")
        assertNull(author.automaticSyncDelay(0))
        author.open(child(author, "Trip"))
        val publish = author.publish(server, "key")
        publish.finish(200, publish.request.body!!)
        assertEquals(0L, author.automaticSyncDelay(0))
        val run = author.startSync(false, 1000)!!
        run.fail()
        author.finishSync(run)
        assertNull(author.startSync(false, 2000), "The next automatic sync waits.")
        assertEquals(4000L, author.automaticSyncDelay(2000))
        author.up()
        author.open(child(author, "Private"))
        assertNull(author.automaticSyncDelay(10_000), "Nothing shared is in view.")
    }

    /** A local removal that would discard pending shared edits asks for confirmation. */
    @Test
    fun confirmLosingPendingEdits() {
        val author = Workspace.load(null, Keys())
        author.newItem(false, "Trip")
        author.open(child(author, "Trip"))
        author.newItem(false, "Tent")
        val publish = author.publish(server, "key")
        publish.finish(200, publish.request.body!!)
        author.tap(child(author, "Tent"))
        author.up()
        val trip = child(author, "Trip")
        assertFailsWith<Position.SharedRemovalWarning> { author.remove(listOf(trip), false) }
        author.remove(listOf(trip), true)
        assertTrue(author.position.current().none { it === trip })
    }

    /** Server responses are interpreted by status. */
    @Test
    fun interpretResponses() {
        assertFailsWith<ChecklistUnavailable> { SharingProtocol.response(410, "") }
        val busy = assertFailsWith<SharingException> { SharingProtocol.response(429, "") }
        assertEquals("The server is busy. Try syncing again shortly.", busy.message)
        val large = assertFailsWith<SharingException> { SharingProtocol.response(413, """{"message":"Too many items."}""") }
        assertEquals("Too many items.", large.message)
        val proxy = assertFailsWith<SharingException> { SharingProtocol.response(413, "<html>") }
        assertEquals("The request exceeds the server's size limits.", proxy.message)
        assertFailsWith<SharingException> { SharingProtocol.response(200, "[]") }
        assertEquals(JsonArray(emptyList()), SharingProtocol.response(200, """{"a":[]}""")["a"])
        assertEquals("https://lists.example:8443", SharingProtocol.origin(" HTTPS://Lists.Example:8443/ "))
        assertEquals("http://localhost:8765", SharingProtocol.origin("http://localhost:8765"))
        assertFailsWith<SharingException> { SharingProtocol.origin("http://lists.example") }
        val id = randomId()
        assertEquals("$server/multilist/$id", SharingProtocol.canonicalLink("https://LISTS.example:443/multilist/$id"))
        val body = Json.parseToJsonElement(SharingProtocol.sync(server, emptyList(), null).body!!).jsonObject
        assertEquals(setOf("operations"), body.keys)
    }
}
