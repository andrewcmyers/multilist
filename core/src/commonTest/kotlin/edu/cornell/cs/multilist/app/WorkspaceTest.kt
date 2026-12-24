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
    /** Sessions in memory, with one on the test server, whose token is "key", if [signedIn]. */
    private class Sessions(signedIn: Boolean = true) : SessionStore {
        val tokens = HashMap<String, String>()
        val emails = HashMap<String, String>()

        init {
            if (signedIn) saveSession("https://lists.example", "key", "a@example.com")
        }

        override fun token(origin: String): String? = tokens[origin]
        override fun email(origin: String): String? = emails[origin]
        override fun saveSession(origin: String, token: String, email: String) {
            tokens[origin] = token
            emails[origin] = email
        }
        override fun removeSession(origin: String) {
            tokens.remove(origin)
            emails.remove(origin)
        }
    }

    private val server = "https://lists.example"

    private fun child(workspace: Workspace, name: String): Item =
        workspace.position.current().first { it.name() == name }

    /** Private items are created, renamed in place, checked off, selected, and copied locally. */
    @Test
    fun editPrivateChecklists() {
        val workspace = Workspace.load(null, Sessions())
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

        val restored = Workspace.load(workspace.save(), Sessions())
        assertEquals(listOf("Groceries", "Hardware"), restored.position.current().orderedKids().map { it.name() })
    }

    /** A private item can be removed when its children stay reachable through other lists, but not when some would be lost. */
    @Test
    fun removeAnItemWhoseChildrenLiveElsewhere() {
        val workspace = Workspace.load(null, Sessions(false))
        workspace.newItem(false, "Hardware")
        workspace.newItem(false, "Camping")
        val hardware = child(workspace, "Hardware")
        val camping = child(workspace, "Camping")
        workspace.open(hardware)
        workspace.newItem(false, "Batteries")
        workspace.toggleSelected(child(workspace, "Batteries"))
        workspace.up()
        workspace.open(camping)
        workspace.paste()
        workspace.clearSelection()
        workspace.newItem(false, "Tent")
        workspace.up()

        workspace.remove(listOf(hardware), false)
        assertFalse(workspace.position.current().hasKid(hardware))
        val warning = assertFailsWith<Item.Warning> { workspace.remove(listOf(camping), false) }
        assertEquals("Item has children that will be lost.", warning.message)
        assertTrue(workspace.position.current().hasKid(camping))

        workspace.newItem(false, "Packing")
        val packing = child(workspace, "Packing")
        workspace.toggleSelected(camping.first { it.name() == "Batteries" })
        workspace.toggleSelected(camping.first { it.name() == "Tent" })
        workspace.open(packing)
        workspace.paste()
        workspace.clearSelection()
        workspace.up()
        workspace.remove(listOf(camping), false)
        assertEquals(listOf("Batteries", "Tent"), packing.orderedKids().map { it.name() })
    }

    /** Adding an incomplete item under a completed private list reopens that list and every completed list above it. */
    @Test
    fun addingAnOpenItemReopensAncestors() {
        val workspace = Workspace.load(null, Sessions(false))
        workspace.newItem(false, "Trip")
        workspace.newItem(false, "Errands")
        val trip = child(workspace, "Trip")
        val errands = child(workspace, "Errands")
        workspace.open(trip)
        workspace.newItem(false, "Packing")
        val packing = child(workspace, "Packing")
        workspace.open(packing)
        workspace.newItem(false, "Tent")
        workspace.setCompleted(child(workspace, "Tent"), true)
        assertTrue(packing.isComplete() && trip.isComplete())

        workspace.up()
        workspace.up()
        workspace.toggleSelected(errands)
        workspace.open(trip)
        workspace.open(packing)
        workspace.paste()
        assertTrue(packing.hasKid(errands))
        assertFalse(packing.isComplete())
        assertFalse(trip.isComplete())

        workspace.setCompleted(errands, true)
        assertTrue(packing.isComplete() && trip.isComplete())
        val file = """{"format": "multilist", "version": 1, "kind": "checklist",
            "root": "6f1c2a4e-8b3d-4e5f-9a7b-1c2d3e4f5a6b", "items": [
            {"id": "6f1c2a4e-8b3d-4e5f-9a7b-1c2d3e4f5a6b", "name": "Post office",
             "children": [{"itemId": "0b9e8d7c-6a5b-4c3d-8e2f-1a0b9c8d7e6f", "id": "5d4c3b2a-1f0e-4d9c-8b7a-6f5e4d3c2b1a"}]},
            {"id": "0b9e8d7c-6a5b-4c3d-8e2f-1a0b9c8d7e6f", "name": "Stamps"}]}"""
        workspace.addChecklist(workspace.readImport(file) as Item)
        assertFalse(packing.isComplete())
        assertFalse(trip.isComplete())
    }

    /** Sorting is a setting of each list on this device: new items follow it, and choosing it again turns it off. */
    @Test
    fun sortAsAView() {
        val workspace = Workspace.load(null, Sessions())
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

        val restored = Workspace.load(workspace.save(), Sessions())
        restored.open(child(restored, "Fruit"))
        assertEquals(SortOrder.ALPHABETIC, restored.position.current().sortOrder())
        assertEquals(listOf("Apples", "Figs", "Pears"), restored.position.items().map { it.name() })

        // Sharing a sorted list gives the server the order added, so every device starts the same.
        val publish = restored.publish("$server/")
        publish.finish(200, publish.request.body!!)
        val reader = Workspace.load(null, Sessions())
        reader.attach(publish.link).finish(200, publish.request.body)
        assertEquals(listOf("Pears", "Apples", "Figs"), reader.position.items().map { it.name() })

        workspace.sort(SortOrder.ALPHABETIC)
        assertEquals(listOf("Pears", "Apples", "Figs"), shown())
        assertFalse(workspace.save().contains("\"sort\""), "No setting is saved when unsorted.")
    }

    /** A one-shot item disappears from its parents when completed. */
    @Test
    fun completeAOneShotItem() {
        val workspace = Workspace.load(null, Sessions())
        workspace.newItem(true, "Call the plumber")
        val call = child(workspace, "Call the plumber")
        workspace.tap(call)
        assertTrue(workspace.position.current().none { it === call })
    }

    /** An export imports as a copy with new IDs, added or restored. */
    @Test
    fun exportAndImport() {
        val workspace = Workspace.load(null, Sessions())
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
     * Publishing, attaching, signing in for shared edits that need it, and a sync with a rejected
     * edit, with the server's responses made from the requests.
     */
    @Test
    fun shareThroughExchanges() {
        val author = Workspace.load(null, Sessions())
        author.newItem(false, "Trip")
        author.open(child(author, "Trip"))
        author.newItem(false, "Tent")
        assertFailsWith<SharingException> { author.publish("ftp://lists.example") }
        assertFailsWith<SignInRequired> { author.publish("https://other.example") }
        val publish = author.publish("$server/")
        assertEquals("PUT", publish.request.method)
        assertEquals("key", publish.request.authorization)
        assertFailsWith<Item.Warning>("Only one request at a time.") { author.attach(publish.link) }
        publish.finish(200, publish.request.body!!)
        assertEquals(publish.link, author.publishedLink())
        val published = publish.request.body

        val reader = Workspace.load(null, Sessions(false))
        val attach = reader.attach(publish.link)
        assertEquals("GET", attach.request.method)
        attach.finish(200, published)
        val tent = child(reader, "Tent")
        assertTrue(reader.isShared(tent))
        assertEquals(server, assertFailsWith<SignInRequired> { reader.newItem(false, "Lantern") }.origin)
        assertFailsWith<Item.Warning> { reader.newItem(false, " ") }
        assertNull(reader.signedIn(server))
        val signIn = reader.signIn("$server/", " b@example.com ", "pass word")
        assertEquals("$server/multilist/account/signin", signIn.request.url)
        assertEquals("b@example.com", Json.parseToJsonElement(signIn.request.body!!).jsonObject["email"]!!.jsonPrimitive.content)
        signIn.finish(200, """{"token": "t2", "account": {"email": "b@example.com", "quota": 10240, "used": 0}}""")
        assertEquals(10240L, signIn.account!!.quota)
        assertEquals("b@example.com", reader.signedIn(server))
        reader.newItem(false, "Lantern")
        reader.rename(tent, "Big tent")
        assertEquals("Big tent", tent.name())

        val run = reader.startSync(true, 0)!!
        val request = run.next()!!
        assertEquals("t2", request.authorization)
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
                        put("status", if (index == 0) "accepted" else "forbidden")
                        if (index != 0) put("reason", "quota")
                    },
                )
            }
        }
        val reply = buildJsonObject {
            put("snapshot", Json.parseToJsonElement(published))
            put("cursor", randomId().toString())
            put("outcomes", outcomes)
        }
        run.receive(200, reply.toString())
        // Then, since the reader is signed in, the lists under Shared, claiming those it follows that the account made.
        val shared = run.next()!!
        assertEquals("$server/multilist/account/shared", shared.url)
        assertEquals("t2", shared.authorization)
        val claim = Json.parseToJsonElement(shared.body!!).jsonObject["claim"]!!.jsonArray
        assertEquals(listOf(publish.link.substringAfterLast('/')), claim.map { it.jsonPrimitive.content })
        run.receive(200, """{"lists": []}""")
        assertNull(run.next())
        val report = reader.finishSync(run)
        assertTrue(report.conflict)
        assertEquals(
            "Some shared edits were rejected because the account's space on the server is used up. " +
                "Ask the server's operator for more. Review saved edits from the menu.",
            report.warning(false),
        )
        assertFalse(report.signInNeeded)
        assertEquals("Tent", child(reader, "Tent").name())
        assertEquals(listOf("Tent — name: Big tent"), reader.drafts())
        reader.clearDrafts()
        assertTrue(reader.drafts().isEmpty())

        // A server that no longer accepts the session ends it here, so later syncs go without it.
        reader.tap(child(reader, "Tent"))
        val expired = reader.startSync(true, 1)!!
        expired.next()
        expired.receive(403, """{"message": "Your sign-in has expired. Sign in again.", "signIn": true}""")
        assertEquals("Your sign-in has ended. Sign in again to add to shared lists.", reader.finishSync(expired).warning(false))
        assertNull(reader.signedIn(server))
        assertNull(reader.startSync(true, 2)!!.next()!!.authorization)

        // Signing out forgets the session at once and asks the server to end it.
        val signOut = author.signOut(server)!!
        assertEquals("key", signOut.request.authorization)
        assertNull(author.signedIn(server))
        assertNull(author.signOut(server))
    }

    /** A checklist the server no longer has is dropped, keeping its local copy. */
    @Test
    fun dropAnUnavailableChecklist() {
        val author = Workspace.load(null, Sessions())
        author.newItem(false, "Trip")
        author.open(child(author, "Trip"))
        val publish = author.publish(server)
        publish.finish(200, publish.request.body!!)

        val run = author.startSync(true, 0)!!
        run.receive(404, "")
        val report = author.finishSync(run)
        assertTrue(report.unavailable && report.changed)
        assertEquals("A shared list is unavailable. Its local copy was kept.", report.warning(true))
        assertNull(author.publishedLink())
        assertFalse(author.isShared(author.position.current()))
        // With no shared lists left, a sync only updates Shared.
        val again = author.startSync(true, 0)!!
        assertEquals("$server/multilist/account/shared", again.next()!!.url)
        again.receive(200, """{"lists": []}""")
        assertNull(again.next())
        author.finishSync(again)

        // Without a session, there is nothing to sync.
        author.signOut(server)
        assertFailsWith<Item.Warning> { author.startSync(true, 0) }
    }

    /** Automatic syncs wait for the cadence and only include checklists in view. */
    @Test
    fun scheduleAutomaticSyncs() {
        val author = Workspace.load(null, Sessions())
        author.newItem(false, "Trip")
        author.newItem(false, "Private")
        assertNull(author.automaticSyncDelay(0))
        author.open(child(author, "Trip"))
        val publish = author.publish(server)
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
        val author = Workspace.load(null, Sessions())
        author.newItem(false, "Trip")
        author.open(child(author, "Trip"))
        author.newItem(false, "Tent")
        val publish = author.publish(server)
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
