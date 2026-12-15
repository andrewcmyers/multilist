package edu.cornell.cs.multilist.app

import edu.cornell.cs.multilist.model.Item
import edu.cornell.cs.multilist.model.MilliDate
import edu.cornell.cs.multilist.model.Model
import edu.cornell.cs.multilist.model.Position
import edu.cornell.cs.multilist.model.Sharing
import edu.cornell.cs.multilist.model.Sharing.Subscription
import edu.cornell.cs.multilist.model.SortOrder
import edu.cornell.cs.multilist.model.StorageJson
import edu.cornell.cs.multilist.model.SyncEdit
import edu.cornell.cs.multilist.model.currentTimeMillis
import edu.cornell.cs.multilist.model.randomId
import edu.cornell.cs.multilist.sharing.HttpRequest
import edu.cornell.cs.multilist.sharing.JsonFormatException
import edu.cornell.cs.multilist.sharing.SharingException
import edu.cornell.cs.multilist.sharing.SharingProtocol
import edu.cornell.cs.multilist.sharing.SyncCadence
import edu.cornell.cs.multilist.sharing.SyncReport
import edu.cornell.cs.multilist.sharing.SyncRun
import edu.cornell.cs.multilist.sharing.WireJson
import kotlin.jvm.JvmField
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** The publishing keys saved on this device, by the canonical origin of their server. */
interface KeyStore {
    /** Return the key saved for [origin], or null if there is none. */
    fun key(origin: String): String?

    /** Save [key] as the key for [origin]. */
    fun saveKey(origin: String, key: String)
}

/** An edit needs the publishing key of the server at [origin], and none is saved. */
class KeyRequired(val origin: String) : Item.Warning("Enter the sharing key for this server.")

/**
 * What the user can do with their checklists, independent of how they are shown: the editing
 * operations, which apply locally or are queued for the server depending on whether the items
 * are shared, and the operations that talk to the server. The server operations return
 * [Exchange]s, whose requests the caller sends.
 *
 * Operations that the user cannot perform in the current state throw Item.Warning with a message
 * for the user; KeyRequired, a kind of Warning, means the user must enter a publishing key and
 * try again. Operations that find the server address or response invalid throw SharingException.
 * Changes to the checklists are not saved: call [save] to get the state to store.
 */
class Workspace(model: Model, private val keys: KeyStore) {
    /** The checklists. */
    var model: Model = model
        private set

    /** The current view of [model]. */
    var position: Position = Position(model)
        private set

    private val cadence = SyncCadence()
    private var busy = false

    /** A request to the server and what to do with its response. */
    abstract inner class Exchange internal constructor(
        /** The request to send. */
        @JvmField val request: HttpRequest,
    ) {
        init {
            checkIdle()
            busy = true
        }

        /**
         * Apply the response, with HTTP status [status] and body [body], to the request. Throws
         * SharingException if the request failed and Item.Warning if its result no longer applies.
         */
        @Throws(Item.Warning::class, SharingException::class)
    fun finish(status: Int, body: String) {
            try {
                apply(status, body)
            } finally {
                busy = false
            }
        }

        /** Give up on the request, for example because it could not be sent. */
        fun abandon() {
            busy = false
        }

        protected abstract fun apply(status: Int, body: String)
    }

    /** Publication of the current checklist at [link], completed by [finish]. */
    inner class Publish internal constructor(
        /** The share link of the checklist. */
        @JvmField val link: String,
        request: HttpRequest,
        private val complete: (Sharing.Snapshot) -> Unit,
    ) : Exchange(request) {
        override fun apply(status: Int, body: String) = complete(SharingProtocol.snapshot(status, body))
    }

    /** Attachment of a shared checklist under the current checklist, completed by [finish]. */
    inner class Attach internal constructor(
        private val link: String,
        private val parent: Item,
        private val view: Subscription?,
        request: HttpRequest,
    ) : Exchange(request) {
        override fun apply(status: Int, body: String) {
            val snapshot = SharingProtocol.snapshot(status, body)
            val root = sharing().open(model.root, link, snapshot)!!
            if (view == null) {
                sharing().attach(parent, root)
            } else if (!parent.hasKid(root)) {
                if (!sharing().canLink(view, parent, root)) throw Item.Warning(CANNOT_LINK)
                sharing().queueEdit(view, SyncEdit.add(randomId(), parent.id(), root.id(), randomId()))
            }
            if (position.current() === parent) position.moveDownTo(root)
        }
    }

    private fun sharing(): Sharing = model.sharing()

    /** Throw Item.Warning if a request to the server is in progress. */
    private fun checkIdle() {
        if (busy) throw Item.Warning("Sharing is busy. Try again shortly.")
    }

    /** Return whether [item] is part of a shared checklist. */
    fun isShared(item: Item): Boolean = sharing().subscription(item) != null

    /** Return the subscription through which the user reached [item], which must be shared. */
    private fun view(item: Item): Subscription =
        position.sharingView(item) ?: throw Item.Warning("The shared item is no longer available.")

    /** Return the publishing key for the server of the shared checklists, or null if none is saved. */
    fun storageKey(): String? = sharing().home()?.let { keys.key(it) }

    /** Return the publishing key for the server of the shared checklists. */
    private fun requireKey(): String {
        val home = sharing().home() ?: throw Item.Warning("Open or share a list first.")
        return keys.key(home) ?: throw KeyRequired(home)
    }

    /** Save [key] as the publishing key for the server of the shared checklists. */
    @Throws(Item.Warning::class)
    fun saveStorageKey(key: String) {
        val home = sharing().home() ?: throw Item.Warning("Open or share a list first.")
        keys.saveKey(home, key)
    }

    /** Return the publishing key saved for the server at the address [address], or "" if there is none or the address is invalid. */
    fun savedKeyFor(address: String): String = try {
        keys.key(SharingProtocol.origin(address)) ?: ""
    } catch (e: SharingException) {
        ""
    }

    // Navigation

    /** Show [item], a child of the current item, finishing any edit. */
    fun open(item: Item) {
        finishEditing()
        position.moveDownTo(item)
    }

    /** Show the parent through which the current item was reached. Requires that the current item is not the root. */
    fun up() {
        finishEditing()
        position.moveUp()
    }

    // Completion

    /**
     * Respond to a tap on the check box of [item], a child of the current item: show it if it has
     * incomplete descendants, and otherwise toggle whether it is complete. A completed shared item
     * that is removed when complete asks again for its removal. Return whether the view moved to [item].
     */
    fun tap(item: Item): Boolean {
        if (item.hasIncompleteKids()) {
            open(item)
            return true
        }
        val completed = (isShared(item) && item.removeWhenComplete() && item.isComplete()) || !item.isComplete()
        setCompleted(item, completed)
        return false
    }

    /** Set whether [item] is complete: locally, or through the shared action queue if it is shared. */
    fun setCompleted(item: Item, completed: Boolean) {
        if (isShared(item)) sharing().checkOff(position.sharingView(item), item, completed)
        else position.setCompleted(item, completed, MilliDate(currentTimeMillis()))
    }

    // Editing

    /**
     * Add a new child to the current item, removed when complete if [oneShot]. A shared item needs
     * [name], which must not be blank, and a publishing key. A private item is named [name], or if
     * [name] is null, is left unnamed with an edit started on it.
     */
    @Throws(Item.Warning::class)
    fun newItem(oneShot: Boolean, name: String?) {
        finishEditing()
        val parent = position.current()
        if (isShared(parent)) {
            val trimmed = name?.trim() ?: ""
            if (trimmed.isEmpty()) throw Item.Warning("Enter a name for the new item.")
            requireKey()
            sharing().queueEdit(
                view(parent), SyncEdit.create(randomId(), randomId(), parent.id(), randomId(), trimmed, "", null, oneShot),
            )
            return
        }
        val item = position.createKid()
        if (oneShot) item.setRemoveOnFulfill(true)
        position.setCompleted(item, false, MilliDate(currentTimeMillis()))
        if (name == null) position.startEditing(item) else position.setName(item, name)
    }

    /** Start editing the name of [item], a private child of the current item, in place. */
    @Throws(Item.Warning::class)
    fun startEditing(item: Item) {
        finishEditing()
        if (isShared(item)) throw Item.Warning("Rename shared items with a name change.")
        position.startEditing(item)
    }

    /** Return the item whose name is being edited in place, or null if none is. */
    fun editedItem(): Item? = if (position.isEditing()) position.editItem() else null

    /** Finish the edit in place, if any, naming the item [name], or keeping its name if [name] is null. */
    fun finishEditing(name: String? = null) {
        val item = editedItem() ?: return
        position.finishEditing(name ?: item.name())
    }

    /** Rename [item]: locally, or through the shared queue, which needs a publishing key if the name grows. */
    @Throws(Item.Warning::class)
    fun rename(item: Item, name: String) {
        editText(item, "name", item.name(), name)
    }

    /** Set the note of the current item, as [rename] does for names. */
    @Throws(Item.Warning::class)
    fun setNote(note: String) {
        val item = position.current()
        editText(item, "note", item.note(), note)
    }

    private fun editText(item: Item, field: String, before: String, after: String) {
        if (after == before) return
        if (!isShared(item)) {
            if (field == "name") position.setName(item, after) else position.setNote(after)
            return
        }
        if (WireJson.textBytes(after) > WireJson.textBytes(before)) requireKey()
        sharing().queueEdit(view(item), SyncEdit.content(randomId(), item.id(), field, before, after))
    }

    /**
     * Set the due date of the current item to [after], in milliseconds since the Unix epoch, or clear
     * it if [after] is null. [before] is the due date the user saw, which a shared change records.
     */
    @Throws(Item.Warning::class)
    fun setDueDate(before: Long?, after: Long?) {
        val item = position.current()
        if (SyncEdit.sameDue(before, after)) return
        if (isShared(item)) sharing().queueEdit(view(item), SyncEdit.due(randomId(), item.id(), before, after))
        else position.setDate(after?.let { MilliDate(it) })
    }

    // Selection

    /** Return whether [item] is selected. */
    fun isSelected(item: Item): Boolean = position.copyBuffer().contains(item)

    /** Return the number of selected items. */
    fun selectionSize(): Int = position.copyBuffer().size

    /** Select [item] if it is not selected, and otherwise deselect it. */
    fun toggleSelected(item: Item) {
        finishEditing()
        if (!position.copyBuffer().remove(item)) position.extendCopy(item)
    }

    /** Select every child of the current item. */
    fun selectAll() {
        finishEditing()
        for (item in position.current()) position.extendCopy(item)
    }

    /** Deselect everything. */
    fun clearSelection() {
        finishEditing()
        position.stopCopying()
    }

    /** Add the selected items as children of the current item, as shared links if it is shared. */
    @Throws(Item.Warning::class)
    fun paste() {
        finishEditing()
        val parent = position.current()
        if (!isShared(parent)) {
            position.doCopy()
            return
        }
        val subscription = view(parent)
        val children = ArrayList(position.copyBuffer())
        for (child in children) {
            if (!sharing().canLink(subscription, parent, child)) throw Item.Warning(CANNOT_LINK)
        }
        requireKey()
        for (child in children) {
            if (!parent.hasKid(child)) {
                sharing().queueEdit(subscription, SyncEdit.add(randomId(), parent.id(), child.id(), randomId()))
            }
        }
    }

    /** Set whether each selected item is complete. */
    fun setSelectedCompleted(completed: Boolean) {
        finishEditing()
        for (item in ArrayList(position.copyBuffer())) setCompleted(item, completed)
    }

    /**
     * Remove [children] from the current item: through the shared queue if it is shared, and
     * otherwise locally. Unless [confirmed], a local removal that would lose shared children or
     * pending shared edits throws Position.SharedRemovalWarning instead.
     */
    @Throws(Item.Warning::class)
    fun remove(children: Collection<Item>, confirmed: Boolean) {
        finishEditing()
        val parent = position.current()
        val subscription = position.sharingView(parent)
        if (subscription == null) {
            position.removeKids(children, confirmed)
            return
        }
        for (child in children) {
            if (!parent.hasKid(child)) continue
            for (link in parent.linkIds(child)) sharing().queueEdit(subscription, SyncEdit.remove(randomId(), parent.id(), link))
        }
    }

    /** Remove the selected items from the current item, as [remove] does. */
    @Throws(Item.Warning::class)
    fun removeSelected(confirmed: Boolean) {
        remove(ArrayList(position.copyBuffer()), confirmed)
    }

    /** Show the current item's children sorted by [order] on this device, or in the order added if already sorted so. */
    fun sort(order: SortOrder) {
        finishEditing()
        position.setSortOrder(if (position.current().sortOrder() == order) null else order)
    }

    /** Toggle whether the current item shows its completed children. */
    fun toggleShowCompleted() {
        finishEditing()
        position.toggleShowCompleted()
    }

    // Files

    /** Return the state to save on this device, as JSON text. */
    fun save(): String = StorageJson.model(model).toString()

    /** Return an export of the current item as the indented JSON text of a file: a full backup from the root, and otherwise a checklist. */
    fun export(): String {
        finishEditing()
        val item = position.current()
        val copy = item.copyChecklist()
        val json = if (item.isRoot()) StorageJson.model(Model(copy)) else StorageJson.checklist(copy)
        return pretty.encodeToString(JsonElement.serializer(), json)
    }

    /**
     * Read the exported file [text] for import into the current item, which must be private.
     * Return a full backup as a Model, and otherwise the checklist's root Item. The result has new
     * item IDs and no sharing state.
     */
    @Throws(Item.Warning::class)
    fun readImport(text: String): Any {
        if (isShared(position.current())) throw Item.Warning("Open a private list to import a file.")
        finishEditing()
        try {
            val json = Json.parseToJsonElement(text) as? JsonObject ?: throw JsonFormatException("Expected a JSON object.")
            return if (StorageJson.isModel(json)) Model(StorageJson.model(json).root.copyChecklistForImport())
            else StorageJson.checklist(json).copyChecklistForImport()
        } catch (e: JsonFormatException) {
            throw Item.Warning("This is not a MultiLists file. " + (e.message ?: ""))
        } catch (e: kotlinx.serialization.SerializationException) {
            throw Item.Warning("This is not a MultiLists file.")
        }
    }

    /** Add the top-level checklists of [backup], from [readImport], to the current item. */
    fun addBackup(backup: Model) {
        position.importChecklists(backup)
    }

    /** Add [checklist], from [readImport], as a child of the current item. */
    fun addChecklist(checklist: Item) {
        position.current().addKid(checklist)
    }

    /** Replace the checklists with [backup], from [readImport], showing its root. */
    fun restore(backup: Model) {
        model = backup
        position = Position(backup)
    }

    // Sharing

    /** Return the server address to suggest for publishing: the established server, or else [last], the last one used. */
    fun publishingServer(last: String?): String = sharing().home() ?: last ?: ""

    /** Return the origin of the server this device shares with, or null if it has none yet. */
    fun server(): String? = sharing().home()

    /**
     * Stop following every shared list and forget the server, so that lists can be shared with
     * another. The lists stay here as private lists. Return the server forgotten, or null if there
     * was none. Throws Item.Warning if a request is in progress or edits are waiting to be sent.
     */
    @Throws(Item.Warning::class)
    fun disconnect(): String? {
        checkIdle()
        finishEditing()
        return sharing().disconnect()
    }

    /** Return the share link of the current item if it is published, and otherwise null. */
    fun publishedLink(): String? = sharing().publishedRoot(position.current())?.url

    /**
     * Publish the current item, which must not already be published. A shared item gets its own
     * link on its server, which needs a saved publishing key; a private one is published on the
     * server at [server] with the publishing key [key], which is saved for that server when the
     * publication succeeds.
     */
    @Throws(Item.Warning::class, SharingException::class)
    fun publish(server: String, key: String): Publish {
        checkIdle()
        finishEditing()
        val item = position.current()
        if (publishedLink() != null) throw Item.Warning("This list is already shared.")
        if (isShared(item)) {
            val link = SharingProtocol.link(sharing().home()!!, item.id())
            return Publish(link, SharingProtocol.publishExisting(link, requireKey())) { snapshot ->
                sharing().open(model.root, link, snapshot)
            }
        }
        if (item === model.root) throw Item.Warning("Open the list you want to share.")
        val site = SharingProtocol.origin(server)
        sharing().checkServer(site)
        val local = sharing().preparePublish(item)
        val link = SharingProtocol.link(site, item.id())
        val trimmed = key.trim()
        return Publish(link, SharingProtocol.publish(link, trimmed, local.snapshot)) { snapshot ->
            sharing().acceptPublication(link, local, snapshot)
            keys.saveKey(site, trimmed)
        }
    }

    /**
     * Attach the shared list at the share link [input] under the current item, and show it. Under a
     * shared item, the link is queued for the server, so everyone who shares that item sees it.
     */
    @Throws(Item.Warning::class, SharingException::class)
    fun attach(input: String): Attach {
        checkIdle()
        finishEditing()
        val parent = position.current()
        val view = if (isShared(parent)) view(parent) else null
        val link = SharingProtocol.canonicalLink(input)
        sharing().checkServer(SharingProtocol.originOfLink(link))
        if (view != null) requireKey()
        return Attach(link, parent, view, SharingProtocol.fetch(link))
    }

    /** Note that the user interacted with the app at [now], a monotonic time in milliseconds, so that syncing resumes promptly. */
    fun interacted(now: Long) {
        cadence.interacted(now)
    }

    /**
     * Return the delay in milliseconds, as of [now], a monotonic time, until the next automatic
     * sync, or null if none is due because nothing shared is in view.
     */
    fun automaticSyncDelay(now: Long): Long? =
        if (sharing().subscriptionsInView(position.current()).isEmpty()) null else cadence.delay(now)

    /**
     * Start syncing at [now], a monotonic time in milliseconds: every shared checklist if [manual],
     * since the user asked, and otherwise those in view, if an automatic sync is due. Return the
     * run, or null if there is nothing to sync now. Pending edits should be saved before the run's
     * requests are sent.
     */
    @Throws(Item.Warning::class)
    fun startSync(manual: Boolean, now: Long): SyncRun? {
        if (busy) {
            if (manual) throw Item.Warning("Sync is already in progress.")
            return null
        }
        if (!manual && cadence.delay(now) > 0) return null
        val eligible = if (manual) sharing().subscriptions() else sharing().subscriptionsInView(position.current())
        val requests = sharing().syncPlan(eligible, SYNC_LIMIT)
        if (requests.isEmpty()) {
            if (manual) throw Item.Warning("No shared lists yet.")
            return null
        }
        cadence.attempted(now)
        busy = true
        return SyncRun(requests, storageKey())
    }

    /** Apply the results of [run], from [startSync], and keep the view on an item that still exists. */
    fun finishSync(run: SyncRun): SyncReport {
        busy = false
        val report = run.finish(sharing(), model.root)
        if (report.changed) position.reconcileSharedChanges()
        return report
    }

    /** Return a description of each edit the server rejected, kept for review. */
    fun drafts(): List<String> {
        val items = model.root.reachableItems().associateBy { it.id() }
        val result = ArrayList<String>()
        for (subscription in sharing().subscriptions()) {
            for (draft in subscription.drafts()) {
                val label = items[draft.target()]?.name() ?: "Unavailable item"
                result.add(
                    when (draft.kind) {
                        SyncEdit.Kind.CREATE -> "New item: " + draft.name
                        SyncEdit.Kind.CONTENT -> label + " — " + draft.field + ": " + draft.after
                        SyncEdit.Kind.DUE -> label + " — due: " + (draft.afterDue?.let { MilliDate(it).toString() } ?: "none")
                        SyncEdit.Kind.ADD -> "Link under $label"
                        SyncEdit.Kind.REMOVE -> "Unlink from $label"
                    },
                )
            }
        }
        return result
    }

    /** Discard the edits kept for review. */
    fun clearDrafts() {
        for (subscription in sharing().subscriptions()) subscription.clearDrafts()
    }

    companion object {
        /** The most pending actions sent in one sync. */
        private const val SYNC_LIMIT = 64

        private const val CANNOT_LINK =
            "Only shared items can be added to a shared list, and not inside themselves."

        private val pretty = Json { prettyPrint = true }

        /** Return a workspace for the state saved by [save], or for a new, empty model if [saved] is null. */
        @Throws(JsonFormatException::class)
        fun load(saved: String?, keys: KeyStore): Workspace {
            if (saved == null) return Workspace(Model(Item()), keys)
            val json = Json.parseToJsonElement(saved) as? JsonObject ?: throw JsonFormatException("Expected a JSON object.")
            return Workspace(StorageJson.model(json), keys)
        }
    }
}
