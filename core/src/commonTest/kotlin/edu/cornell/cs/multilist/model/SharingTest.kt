package edu.cornell.cs.multilist.model

import edu.cornell.cs.multilist.model.Sharing.Checkoff
import edu.cornell.cs.multilist.model.Sharing.Snapshot
import edu.cornell.cs.multilist.sharing.WireJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

class SharingTest {
    /** A sync reply without a pending new item keeps the item's local instance and its private links. */
    @Test
    fun keepAPendingItemAcrossASync() {
        val list = Item("Shared list", Item())
        val published = Sharing().preparePublish(list).snapshot
        val server = WireJson.snapshot(published)
        val localRoot = Item()
        val errands = Item("Errands", localRoot)
        val sharing = Sharing()
        val shared = sharing.open(localRoot, url(list), published)!!
        sharing.attach(localRoot, shared)
        val subscription = sharing.subscription(shared)!!
        val itemId = randomId()
        val draft = sharing.queueEdit(
            subscription, SyncEdit.create(randomId(), itemId, list.id(), randomId(), "Buy stamps", "", null, false),
        )!!
        errands.addKid(draft)

        assertTrue(sharing.acceptSync(localRoot, subscription, WireJson.snapshot(server), emptyMap(), randomId().toString()))
        assertTrue(shared.hasKid(draft) && errands.hasKid(draft) && subscription.knows(draft))
        for (child in shared) assertTrue(child.id() != itemId || child === draft)
    }

    /** A sync through an overlapping share keeps a new item queued through another share attached. */
    @Test
    fun keepAPendingItemAcrossAnOverlappingSync() {
        val trip = Item("Trip", Item())
        val packing = Item("Packing", trip)
        Item("Tent", packing)
        val tripSnapshot = Sharing().preparePublish(trip).snapshot
        val packingSnapshot = Sharing().preparePublish(packing).snapshot
        val packingServer = WireJson.snapshot(packingSnapshot)
        val localRoot = Item()
        val sharing = Sharing()
        val localTrip = sharing.open(localRoot, url(trip), tripSnapshot)!!
        sharing.attach(localRoot, localTrip)
        val localPacking = sharing.open(localRoot, url(packing), packingSnapshot)!!
        assertSame(tripSnapshot.items[packing.id()], localPacking)
        val tripShare = sharing.publishedRoot(localTrip)!!
        val packingShare = sharing.publishedRoot(localPacking)!!
        val itemId = randomId()
        val draft = sharing.queueEdit(
            tripShare, SyncEdit.create(randomId(), itemId, packing.id(), randomId(), "Stove", "", null, false),
        )!!
        assertTrue(localPacking.hasKid(draft))

        assertTrue(sharing.acceptSync(localRoot, packingShare, WireJson.snapshot(packingServer), emptyMap(), randomId().toString()))
        assertTrue(localPacking.hasKid(draft) && tripShare.knows(draft) && localPacking.numKids() == 2)
    }

    /** Reopen and complete a shared parent while its child stays complete. */
    @Test
    fun toggleAReusableParent() {
        val root = Item()
        val parent = Item("Parent", root)
        val child = Item("Child", parent)
        val snapshot = Sharing().preparePublish(root).snapshot
        val sharing = Sharing()
        sharing.open(url(root), snapshot)
        val localParent = snapshot.items[parent.id()]!!
        val localChild = snapshot.items[child.id()]!!
        val subscription = sharing.subscription(localParent)!!

        assertTrue(localParent.isComplete() && localChild.isComplete())
        assertTrue(sharing.checkOff(localParent, false))
        assertTrue(!localParent.isComplete() && localChild.isComplete())
        assertTrue(sharing.checkOff(localParent, true))
        assertTrue(localParent.isComplete() && localChild.isComplete())
        val reopen = subscription.pending()[0] as Checkoff
        val complete = subscription.pending()[1] as Checkoff
        assertTrue(reopen.itemId == parent.id() && !reopen.completed)
        assertEquals(listOf(parent.id()), reopen.observedCompletionIds())
        assertTrue(complete.itemId == parent.id() && complete.completed)
        assertTrue(sharing.checkOff(localChild, false))
        assertTrue(!localParent.isComplete() && !sharing.checkOff(localParent, true))
    }

    /** Keep attempted addresses out of saved state and retain the confirmed origin on restart. */
    @Test
    fun pinOnlyAConfirmedServer() {
        val model = Model(Item())
        val root = Item("Camping", model.root)
        val sharing = model.sharing()
        val draft = sharing.preparePublish(root)
        val typo = "https://typo.example"
        val correct = "https://correct.example"
        sharing.checkServer(typo)
        val wrongRoot = typo + "/multilist/" + randomId()
        assertFailsWith<Item.Warning> { sharing.acceptPublication(wrongRoot, draft, draft.snapshot) }
        assertNull(sharing.home())
        assertFailsWith<Item.Warning> { sharing.open(wrongRoot, draft.snapshot) }
        assertNull(sharing.home())
        var restored = restart(model).sharing()
        assertNull(restored.home())
        restored.checkServer(correct)
        sharing.acceptPublication(correct + "/multilist/" + root.id(), draft, draft.snapshot)
        restored = restart(model).sharing()
        assertEquals(correct, restored.home())
        restored.checkServer(correct)
        assertFailsWith<Item.Warning> { restored.checkServer(typo) }
        assertEquals(correct, restored.home())
    }

    /** Keep syncing any reachable attachment and confirm before dropping the final one. */
    @Test
    fun forgetAfterTheLastAttachment() {
        val root = Item()
        val task = Item("Task", root)
        task.applySharedCompleted(false)
        val model = Model(Item())
        val first = Item("First", model.root)
        val last = Item("Last", model.root)
        val sharing = model.sharing()
        val snapshot = Sharing().preparePublish(root).snapshot
        val home = "https://server.example"
        val shared = sharing.open(home + "/multilist/" + root.id(), snapshot)!!
        sharing.attach(first, shared)
        sharing.attach(last, shared)
        val localTask = shared.iterator().next()
        assertTrue(sharing.subscription(localTask)!!.publishes(shared))
        assertTrue(!sharing.subscription(localTask)!!.publishes(localTask))
        assertTrue(sharing.checkOff(localTask, true))
        val subscription = sharing.subscription(shared)!!
        val position = Position(model)
        position.moveDownTo(first)
        position.removeKid(shared)
        assertTrue(sharing.isSubscribed(subscription) && sharing.hasPending())
        position.moveUp()
        position.moveDownTo(last)
        val warning = assertFailsWith<Position.SharedRemovalWarning> { position.removeKid(shared) }
        assertTrue(warning.message!!.contains("children") && warning.message!!.contains("Pending"))
        assertTrue(last.hasKid(shared) && sharing.isSubscribed(subscription))
        position.removeKids(setOf(shared), true)
        assertTrue(!last.hasKid(shared) && !sharing.isSubscribed(subscription) && subscription.pending().isEmpty())
        assertTrue(!sharing.acceptSync(model.root, subscription, snapshot, emptyList()))
        val restored = restart(model).sharing()
        assertTrue(restored.subscriptions().isEmpty() && !restored.hasPending() && home == restored.home())
    }

    /** Stop following a remotely tombstoned publication and discard its queued edits. */
    @Test
    fun forgetAfterRemoteRetirement() {
        val root = Item()
        root.applySharedCompleted(false)
        val snapshot = Sharing().preparePublish(root).snapshot
        val model = Model(Item())
        val sharing = model.sharing()
        val shared = sharing.open("https://server.example/multilist/" + root.id(), snapshot)!!
        sharing.attach(model.root, shared)
        assertTrue(sharing.checkOff(shared, true))
        val subscription = sharing.subscription(shared)!!
        val tombstone = Snapshot(root.id(), HashMap(), HashMap())
        assertTrue(sharing.acceptSync(model.root, subscription, tombstone, emptyList()))
        assertTrue(!model.root.hasKid(shared) && sharing.subscriptions().isEmpty() && subscription.pending().isEmpty())
    }

    /** Apply an acknowledgment to shared and private links and repair navigation. */
    @Test
    fun reconcileOneShotLinks() {
        val root = Item()
        val left = Item("Left", root)
        val right = Item("Right", root)
        val once = Item("One-shot", left)
        once.setRemoveOnFulfill(true)
        right.addKid(once)
        val child = Item("Keep", once)
        root.addKid(child)
        child.applySharedCompleted(false)
        once.applySharedCompleted(false)
        val initial = Sharing().preparePublish(root).snapshot
        val confirmed = Sharing().preparePublish(root).snapshot
        val client = Model(Item())
        val sharing = client.sharing()
        val shared = sharing.open(url(root), initial)!!
        sharing.attach(client.root, shared)
        val localOnce = initial.items[once.id()]!!
        val localChild = initial.items[child.id()]!!
        val privateList = Item("Private", client.root)
        privateList.addKid(localOnce)
        val nav = Position(client)
        nav.moveDownTo(shared)
        nav.moveDownTo(initial.items[left.id()]!!)
        nav.moveDownTo(localOnce)

        assertTrue(sharing.checkOff(localChild, true))
        assertTrue(localOnce.isComplete() && privateList.hasKid(localOnce) && nav.current() === localOnce)
        val subscription = sharing.subscription(localChild)!!
        val pending = subscription.pending()[0] as Checkoff
        assertTrue(pending.completed && pending.itemId == child.id())
        val done = confirmed.items.remove(once.id())!!
        done.applySharedCompleted(true)
        val parents = HashSet<Item>()
        for (parent in done.parents()) parents.add(parent)
        assertEquals(2, done.detachCompletedLinks(confirmed.items[root.id()]!!, parents).size)
        confirmed.items[child.id()]!!.applySharedCompleted(true)
        confirmed.versions[child.id()] = pending.opId
        confirmed.versions.remove(once.id())
        val withRetirement = Snapshot(confirmed.root, confirmed.items, confirmed.versions, setOf(once.id()))
        assertTrue(sharing.acceptSync(client.root, subscription, withRetirement, listOf(pending.opId)))

        assertTrue(nav.reconcileSharedChanges() && nav.current() === initial.items[left.id()])
        assertTrue(!initial.items[left.id()]!!.hasKid(localOnce) && !initial.items[right.id()]!!.hasKid(localOnce))
        assertTrue(!privateList.hasKid(localOnce) && privateList.isComplete())
        assertTrue(!localChild.hasParent(localOnce) && shared.hasKid(localChild) && localChild.isComplete())
        assertTrue(subscription.pending().isEmpty())
    }

    /** Keep an unobserved check-off when replaying a saved offline reopen. */
    @Test
    fun keepConcurrentCompletion() {
        val root = Item()
        val child = Item("Child", root)
        val initial = Sharing().preparePublish(root).snapshot
        val concurrent = Sharing().preparePublish(root).snapshot
        val client = Model(Item())
        var sharing = client.sharing()
        val shared = sharing.open(url(root), initial)!!
        sharing.attach(client.root, shared)
        var localChild = initial.items[child.id()]!!
        assertTrue(sharing.checkOff(localChild, false))
        assertTrue(!localChild.isComplete())

        val restored = restart(client)
        sharing = restored.sharing()
        localChild = restored.root.iterator().next().iterator().next()
        val subscription = sharing.subscription(localChild)!!
        val pending = subscription.pending()[0] as Checkoff
        assertEquals(listOf(child.id()), pending.observedCompletionIds())
        val other = randomId()
        val both = HashSet(pending.observedCompletionIds())
        both.add(other)
        concurrent.items[child.id()]!!.applyCompletionIds(both)
        concurrent.versions[child.id()] = other

        assertTrue(sharing.acceptSync(restored.root, subscription, concurrent, emptyList()))
        assertSame(pending, subscription.pending()[0])
        assertTrue(localChild.isComplete())
        assertEquals(setOf(other), localChild.completionIds(child.id()))
    }

    /** An offline reopen can name the ID of a parent completion the device inferred. */
    @Test
    fun reopenAPreviewedParent() {
        val root = Item()
        val parent = Item("Parent", root)
        val child = Item("Child", parent)
        child.applySharedCompleted(false)
        parent.applySharedCompleted(false)
        val initial = Sharing().preparePublish(root).snapshot
        val sharing = Sharing()
        sharing.open(url(root), initial)
        val localParent = initial.items[parent.id()]!!
        val localChild = initial.items[child.id()]!!
        assertTrue(sharing.checkOff(localChild, true) && localParent.isComplete())
        assertTrue(sharing.checkOff(localParent, false) && !localParent.isComplete())
        val subscription = sharing.subscription(localChild)!!
        val childCompletion = subscription.pending()[0] as Checkoff
        val parentReopen = subscription.pending()[1] as Checkoff
        val inferred = Sharing.inferredCompletionId(childCompletion.opId, parent.id())
        assertEquals(listOf(inferred), parentReopen.observedCompletionIds())
    }

    /** Inferred completion IDs are version 3 name-based UUIDs that do not depend on the platform. */
    @Test
    fun inferKnownCompletionIds() {
        // Computed with Java's UUID.nameUUIDFromBytes, which earlier servers used.
        assertEquals("8f98848a-f549-3f8e-b9d3-85271030f0b7", nameId("multilists:parent-completion:a:b").toString())
        assertEquals("d41d8cd9-8f00-3204-a980-0998ecf8427e", nameId("").toString())
        assertEquals("77363a47-52ff-3d95-a47e-c96c6b215330", nameId("café 😀").toString())
    }

    /** Allow a completed reachable one-shot to request its own removal once. */
    @Test
    fun removeAlreadyCompletedOneShot() {
        val root = Item()
        val once = Item("Completed one-shot", root)
        once.setRemoveOnFulfill(true)
        val snapshot = Sharing().preparePublish(root).snapshot
        val sharing = Sharing()
        sharing.open(url(root), snapshot)
        val local = snapshot.items[once.id()]!!
        assertTrue(local.isComplete() && sharing.checkOff(local, true))
        assertTrue(!sharing.checkOff(local, true))
        assertEquals(1, sharing.subscription(local)!!.pending().size)
        assertTrue((sharing.subscription(local)!!.pending()[0] as Checkoff).completed)
    }

    /** Preserve a deterministic link when there is no other path to a one-shot's child. */
    @Test
    fun keepOneLinkForUniqueChildren() {
        val root = Item()
        val first = Item("First", root)
        val second = Item("Second", root)
        val once = Item("One-shot", first)
        once.setRemoveOnFulfill(true)
        val child = Item("Unique child", once)
        second.addKid(once)
        val keep = if (first.linkId(once) < second.linkId(once)) first else second
        assertEquals(1, once.detachCompletedLinks(root, setOf(first, second)).size)
        assertTrue(keep.hasKid(once) && root.reachableItems().contains(child))
    }

    /** Restore a private parent's completion when the server rejects its child's check-off. */
    @Test
    fun rollBackPrivateCompletionOnConflict() {
        val authorRoot = Item()
        val leaf = Item("Leaf", authorRoot)
        leaf.applySharedCompleted(false)
        val author = Sharing()
        val initial = author.preparePublish(leaf).snapshot
        val unchanged = author.preparePublish(leaf).snapshot
        val reader = Model(Item())
        val parent = Item("Private one-shot", reader.root)
        parent.setRemoveOnFulfill(true)
        val sharing = reader.sharing()
        val shared = sharing.open(url(leaf), initial)!!
        sharing.attach(parent, shared)
        assertTrue(!parent.isComplete())
        assertTrue(sharing.checkOff(shared, true) && parent.isComplete())
        val subscription = sharing.subscription(shared)!!
        val edit = subscription.pending()[0] as Checkoff
        assertTrue(sharing.acceptSync(reader.root, subscription, unchanged, listOf(edit.opId)))
        assertTrue(!shared.isComplete() && !parent.isComplete())
        assertTrue(parent.hasKid(shared) && subscription.pending().isEmpty())
    }

    /** Keep graph identity across attachments and preserve an offline edit on restart. */
    @Test
    fun keepPrivateParentsAndPendingCheckoffsLocal() {
        val author = Model(Item())
        val privateList = Item("Private", author.root)
        val camping = Item("Camping", author.root)
        val batteries = Item("Batteries", camping)
        privateList.addKid(batteries)
        batteries.setCompleted(false, MilliDate(0))
        val publication = author.sharing().preparePublish(camping)
        val publishedRoot = publication.snapshot.items[camping.id()]!!
        val publishedChild = publication.snapshot.items[batteries.id()]!!
        assertTrue(publishedRoot.isRoot())
        assertTrue(publishedChild.hasParent(publishedRoot))
        assertEquals(camping.linkId(batteries), publishedRoot.linkId(publishedChild))
        assertEquals(2, publication.snapshot.items.size)
        assertTrue(!publication.snapshot.items.containsKey(privateList.id()))
        val url = url(camping)
        author.sharing().acceptPublication(url, publication, publication.snapshot)
        assertTrue(privateList.hasKid(batteries))

        val reader = Model(Item())
        val trips = Item("Trips", reader.root)
        val shared = reader.sharing().open(url, publication.snapshot)!!
        reader.sharing().attach(trips, shared)
        assertTrue(!trips.isComplete())
        val child = shared.iterator().next()
        assertTrue(child.id() == batteries.id() && shared.linkId(child) == camping.linkId(batteries))
        reader.sharing().checkOff(child, true)
        assertTrue(child.isComplete() && shared.isComplete() && trips.isComplete())
        val pending = reader.sharing().subscription(child)!!.pending()[0] as Checkoff
        val restored = restart(reader)
        val restoredChild = restored.root.iterator().next().iterator().next().iterator().next()
        assertTrue(restoredChild.isComplete())
        val restoredPending = restored.sharing().subscription(restoredChild)!!.pending()[0] as Checkoff
        assertEquals(pending.opId, restoredPending.opId)
        assertTrue(restoredPending.completed)
    }

    /**
     * A private checklist containing a shared one publishes with the shared items as references,
     * and takes the server's copies of them, which may be newer.
     */
    @Test
    fun publishAChecklistContainingASharedOne() {
        val model = Model(Item())
        val sharing = model.sharing()
        val gear = Item("Gear", model.root)
        val tent = Item("Tent", gear)
        gear.applySharedCompleted(false)
        tent.applySharedCompleted(false)
        val gearPublication = sharing.preparePublish(gear)
        sharing.acceptPublication(url(gear), gearPublication, WireJson.snapshot(WireJson.snapshot(gearPublication.snapshot)))

        val trip = Item("Trip", model.root)
        trip.addKid(gear)
        val tickets = Item("Tickets", trip)
        val tripPublication = sharing.preparePublish(trip)
        assertEquals(setOf(trip.id(), tickets.id(), gear.id(), tent.id()), tripPublication.snapshot.items.keys)
        val server = WireJson.snapshot(WireJson.snapshot(tripPublication.snapshot))
        server.items[gear.id()]!!.setName("Camping gear")
        sharing.acceptPublication(url(trip), tripPublication, server)
        val tripShare = sharing.publishedRoot(trip)!!
        assertTrue(tripShare.knows(trip) && tripShare.knows(tickets) && tripShare.knows(gear) && tripShare.knows(tent))
        assertSame(gear, sharing.publishedRoot(gear)!!.items[gear.id()])
        assertEquals("Camping gear", gear.name())
        assertFailsWith<Item.Warning> { sharing.preparePublish(gear) }

        // Edits waiting to be sent must reach the server before a checklist referring to them is published.
        val packing = Item("Packing", model.root)
        packing.addKid(tent)
        assertTrue(sharing.checkOff(tent, true))
        assertFailsWith<Item.Warning> { sharing.preparePublish(packing) }
    }

    /** Opening a link whose checklist this device stopped following adopts the local copy instead of duplicating its items. */
    @Test
    fun reopenAChecklistThatWasUnavailable() {
        val list = Item("Errands", Item())
        val stamps = Item("Stamps", list)
        list.applySharedCompleted(false)
        stamps.applySharedCompleted(false)
        val published = Sharing().preparePublish(list).snapshot
        val model = Model(Item())
        val sharing = model.sharing()
        val shared = sharing.open(model.root, url(list), WireJson.snapshot(WireJson.snapshot(published)))!!
        sharing.attach(model.root, shared)
        // The server no longer has the checklist, so the device keeps it as a private copy.
        assertTrue(sharing.forget(sharing.subscription(shared)!!))
        assertNull(sharing.subscription(shared))

        val reopened = sharing.open(model.root, url(list), WireJson.snapshot(WireJson.snapshot(published)))!!
        assertSame(shared, reopened)
        sharing.attach(model.root, reopened)
        assertEquals(1, model.root.numKids())
        assertSame(sharing.subscription(shared), sharing.subscription(shared.first()))
        val restored = restart(model)
        assertEquals(listOf("Stamps"), restored.root.first().map { it.name() })
    }

    /** Return the publication URL of an item. */
    private fun url(root: Item): String = "https://example.com/multilist/" + root.id()
}

/** Round-trip the device state through JSON text, as the apps save and load it. */
fun restart(model: Model): Model =
    StorageJson.model(Json.parseToJsonElement(StorageJson.model(model).toString()).jsonObject)
