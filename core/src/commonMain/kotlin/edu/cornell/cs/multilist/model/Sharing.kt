package edu.cornell.cs.multilist.model

import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/** Device-local subscriptions and pending actions for published checklists. */
class Sharing {
    private val subscriptions: MutableMap<String, Subscription> = LinkedHashMap()

    /** The operation IDs of pending actions in the order the user made them. */
    private var outboxOrder: MutableList<Id> = ArrayList()
    private var confirmedHome: String? = null

    /** The Shared item of the account signed in to on this device's server, or null if there is none. */
    var folder: SharedFolder? = null
        internal set

    /**
     * The private item [item], which shows the lists that the account signed in to on the server
     * at [origin] has shared, as its children. The server keeps the list; this device follows it.
     */
    class SharedFolder internal constructor(
        @JvmField val item: Item,
        @JvmField val origin: String,
    ) {
        /** Whether to ask the server to add the lists this device follows that the account created, which it does once. */
        internal var claim = true

        /** The IDs of lists removed from Shared on this device, which the server has not yet forgotten. */
        internal val removals: MutableSet<Id> = LinkedHashSet()

        /** The IDs of items added to Shared on this device, which the server has not yet recorded. */
        internal val additions: MutableSet<Id> = LinkedHashSet()
    }

    /** The complete visible graph of one publication. */
    class Snapshot @JvmOverloads constructor(
        /** The ID of the published root. */
        @JvmField val root: Id,
        /** The items, by ID. */
        @JvmField val items: MutableMap<Id, Item>,
        /** The completion version of each item, by ID. */
        @JvmField val versions: MutableMap<Id, Id>,
        /** The IDs of one-shot items known to have been retired. */
        @JvmField val retiredItems: Set<Id> = emptySet(),
    )

    /** One action in an ordered sync batch. */
    interface Action {
        /** Return the stable identity used for receipts and retries. */
        fun opId(): Id
    }

    /** A pending action paired with the subscription through which the user made it. */
    private class QueuedAction(val subscription: Subscription, val action: Action)

    /** One sync request and the subscription it was queued for. */
    class SyncBatch internal constructor(
        /** The subscription to sync. */
        @JvmField val subscription: Subscription,
    ) {
        /** The cursor of the subscription's confirmed snapshot, or null if it has none. */
        @JvmField val cursor: String? = subscription.cursor

        /** The subscription's confirmed snapshot, or null if it has none. */
        @JvmField val baseline: Snapshot? = subscription.confirmed
        internal val actions: MutableList<Action> = ArrayList()

        /** Return the actions in the order the user made them. */
        fun actions(): List<Action> = ArrayList(actions)
    }

    /** A durable check-off or reopen with a stable operation ID. */
    class Checkoff private constructor(
        @JvmField val opId: Id,
        /** The ID of the item checked off or reopened. */
        @JvmField val itemId: Id,
        /** Whether the action completes the item, rather than reopening it. */
        @JvmField val completed: Boolean,
        /** The completion IDs a reopen observed. */
        internal val observedCompletionIds: List<Id>,
    ) : Action {
        override fun opId(): Id = opId

        /** Return the completion IDs a reopen observed when it was queued. */
        fun observedCompletionIds(): List<Id> = ArrayList(observedCompletionIds)

        /** Return the completion IDs that result from applying this action to [active]. */
        fun applyTo(active: Set<Id>): Set<Id> {
            val result = HashSet(active)
            if (completed) result.add(opId) else result.removeAll(observedCompletionIds)
            return sortedIds(result)
        }

        companion object {
            /** Make a completion action, whose operation ID [opId] is also its completion ID. */
            @JvmStatic
            fun complete(opId: Id, itemId: Id): Checkoff = Checkoff(opId, itemId, true, emptyList())

            /** Make a reopen action that clears the completion IDs [observed] that the user saw. */
            @JvmStatic
            fun openItem(opId: Id, itemId: Id, observed: Collection<Id>): Checkoff =
                Checkoff(opId, itemId, false, ArrayList(observed))
        }
    }

    /** A publication snapshot and the local item instances to retain when the server accepts it. */
    class Publication internal constructor(
        /** The graph to publish. */
        @JvmField val snapshot: Snapshot,
        internal val items: MutableMap<Id, Item>,
        /** The IDs of the items that are already shared, which the server keeps as they are. */
        internal val referenced: Set<Id>,
    )

    /** One subscribed root and its local views of the published items. */
    class Subscription internal constructor(
        /** The canonical URL of the published root. */
        @JvmField val url: String,
        internal val items: MutableMap<Id, Item>,
    ) {
        internal val versions: MutableMap<Id, Id> = LinkedHashMap()
        internal val pending: MutableList<Action> = ArrayList()
        internal val drafts: MutableList<SyncEdit> = ArrayList()
        internal var refreshRequired = false
        internal var cursor: String? = null
        internal var confirmed: Snapshot? = null

        /** Return the queued operations in their original order. */
        fun pending(): List<Action> = ArrayList(pending)

        /** Return the cursor of the confirmed snapshot, or null if none has been installed. */
        fun cursor(): String? = cursor

        /** Return the detached confirmed graph, which callers must leave unchanged, or null if there is none. */
        fun confirmed(): Snapshot? = confirmed

        /** Return edits retained for review after a rejection. */
        fun drafts(): List<SyncEdit> = ArrayList(drafts)

        /** Clear the reviewed conflict drafts. */
        fun clearDrafts() {
            drafts.clear()
        }

        /** Return the items visible through the current local preview of this publication. */
        internal fun visible(): Set<Item> = items[rootId()]?.reachableItems() ?: emptySet()

        /** Return whether this instance is known to this publication, including after an unlink. */
        fun knows(item: Item): Boolean = items[item.id()] === item

        /** Return whether edits to [item] can be sent through this URL. */
        fun reaches(item: Item): Boolean = knows(item) && visible().contains(item)

        /** Return whether [item] is the exact root named by this share link. */
        fun publishes(item: Item): Boolean = rootId() == item.id()

        /** Return the ID of the published root, which ends its URL. */
        internal fun rootId(): Id = Id.parse(url.substring(url.lastIndexOf('/') + 1))
    }

    /** Return the confirmed server origin recorded when the last subscription was forgotten, or null. */
    internal fun confirmedHome(): String? = confirmedHome

    /** Return the operation IDs of all pending actions in the order the user made them. */
    internal fun outbox(): List<Id> = orderedActions().map { it.action.opId() }

    /** Install restored state: [home], the confirmed server origin, the outbox order, and the subscriptions. */
    internal fun restore(home: String?, outbox: List<Id>, restored: List<Subscription>) {
        confirmedHome = home
        outboxOrder = ArrayList(outbox)
        subscriptions.clear()
        for (subscription in restored) subscriptions[subscription.url] = subscription
    }

    /** Return the subscriptions that can be refreshed. */
    fun subscriptions(): Collection<Subscription> = ArrayList(subscriptions.values)

    /** Return pending actions in device order, including actions made through overlapping shares. */
    private fun orderedActions(): List<QueuedAction> {
        val byId = LinkedHashMap<Id, QueuedAction>()
        for (view in subscriptions.values) {
            for (action in view.pending) byId[action.opId()] = QueuedAction(view, action)
        }
        val result = ArrayList<QueuedAction>()
        for (id in outboxOrder) byId.remove(id)?.let { result.add(it) }
        result.addAll(byId.values)
        return result
    }

    /**
     * Plan sync requests: up to [limit] pending actions of the [eligible] subscriptions in outbox
     * order, followed by refreshes of the other eligible subscriptions with nothing pending.
     */
    fun syncPlan(eligible: Collection<Subscription>, limit: Int): List<SyncBatch> {
        val result = ArrayList<SyncBatch>()
        val refresh = LinkedHashSet(eligible)
        var batch: SyncBatch? = null
        var remaining = limit
        for (queued in orderedActions()) {
            if (remaining == 0) break
            if (!eligible.contains(queued.subscription)) continue
            if (batch == null || batch.subscription !== queued.subscription) {
                batch = SyncBatch(queued.subscription)
                result.add(batch)
            }
            batch.actions.add(queued.action)
            refresh.remove(queued.subscription)
            remaining--
        }
        for (view in refresh) {
            if (view.pending.isEmpty()) result.add(SyncBatch(view))
        }
        return result
    }

    /** Queue an action with its durable position in the device's outbox. */
    private fun enqueue(subscription: Subscription, action: Action) {
        subscription.pending.add(action)
        outboxOrder.add(action.opId())
    }

    /** Return the subscriptions with shared items at or under [current]. */
    fun subscriptionsInView(current: Item): Collection<Subscription> {
        val result = ArrayList<Subscription>()
        if (subscriptions.isEmpty()) return result
        val reachable = current.reachableItems()
        for (subscription in subscriptions.values) {
            if (subscription.visible().any { it in reachable }) result.add(subscription)
        }
        return result
    }

    /** Return the server established by a confirmed publication or subscription, or null if there is none. */
    fun home(): String? {
        confirmedHome?.let { return it }
        if (subscriptions.isEmpty()) return folder?.origin
        return originOf(subscriptions.values.first().url)
    }

    /** Throw Warning unless [origin] is the server of the device's confirmed subscriptions, if any. */
    @Throws(Item.Warning::class)
    fun checkServer(origin: String) {
        val home = home()
        if (home != null && home != origin) throw Item.Warning("This prototype connects to one sharing server.")
    }

    /** Return the publication backing [item], including through private attachments, or null if there is none. */
    fun subscription(item: Item): Subscription? = subscriptions.values.firstOrNull { it.reaches(item) }

    /** Return the subscription whose URL names exactly [item], or null if there is none. */
    fun publishedRoot(item: Item): Subscription? =
        subscriptions.values.firstOrNull { it.publishes(item) && it.knows(item) }

    /**
     * Return whether a shared link from [parent], reached through [subscription], to [child] can be
     * queued: the server must already have [child], through this or another shared list, and the
     * link must not make a cycle.
     */
    fun canLink(subscription: Subscription, parent: Item, child: Item): Boolean =
        (subscription.knows(child) || confirmedItem(child.id()) === child) && !child.reachableItems().contains(parent)

    /** Return the local instance of a server item that some subscription has confirmed, or null. */
    private fun confirmedItem(id: Id): Item? =
        subscriptions.values.firstOrNull { it.versions.containsKey(id) }?.items?.get(id)

    /** Return the local instance of a server item already known through any subscription, or null. */
    private fun knownItem(id: Id): Item? {
        for (subscription in subscriptions.values) subscription.items[id]?.let { return it }
        return null
    }

    /** Share newly visible instances with every root that now reaches them. */
    private fun rememberVisibleItems() {
        for (subscription in subscriptions.values) {
            for (item in subscription.visible()) subscription.items[item.id()] = item
        }
    }

    /** Return whether [subscription] is still registered, for example after an in-flight request. */
    fun isSubscribed(subscription: Subscription): Boolean = subscriptions[subscription.url] === subscription

    /** Stop syncing this publication and discard its pending queue. Return whether it was registered. */
    fun forget(subscription: Subscription): Boolean {
        if (!isSubscribed(subscription)) return false
        confirmedHome = home()
        subscriptions.remove(subscription.url)
        for (action in subscription.pending) outboxOrder.remove(action.opId())
        subscription.pending.clear()
        return true
    }

    /** Stop syncing publications that have no item reachable from [localRoot]. Return whether any were dropped. */
    fun pruneDetached(localRoot: Item): Boolean {
        if (subscriptions.isEmpty()) return false
        return pruneDetached(localRoot.reachableItems())
    }

    /** Stop syncing publications that have no item in [reachable]. Return whether any were dropped. */
    internal fun pruneDetached(reachable: Set<Item>): Boolean {
        var changed = false
        for (subscription in subscriptions()) {
            if (subscription.visible().none { it in reachable }) changed = changed or forget(subscription)
        }
        return changed
    }

    /** Return whether keeping only the items in [reachable] would discard pending edits. */
    internal fun losesPendingEdits(reachable: Set<Item>): Boolean = subscriptions.values.any {
        !it.pending.isEmpty() && it.visible().none { it in reachable }
    }

    /** Return whether any registered publication has operations waiting to be sent. */
    fun hasPending(): Boolean = subscriptions.values.any { it.refreshRequired || !it.pending.isEmpty() }

    /**
     * Prepare to publish [root], which must be private, and its descendants, capturing only their
     * outgoing links. Descendants that are already shared are included as they are known here;
     * the server keeps its own copies of them. Throws Warning if [root] is shared, or if it contains
     * shared items while edits are waiting to be sent, which the server must see first.
     */
    @Throws(Item.Warning::class)
    fun preparePublish(root: Item): Publication {
        if (subscription(root) != null) throw Item.Warning("This list is already shared.")
        val items = LinkedHashMap<Id, Item>()
        val referenced = LinkedHashSet<Id>()
        collect(root, items, referenced)
        if (referenced.isNotEmpty() && hasPending()) {
            throw Item.Warning("Sync the shared lists in this list before sharing it.")
        }
        val detached = LinkedHashMap<Id, Item>()
        val versions = LinkedHashMap<Id, Id>()
        for (item in items.values) {
            val copy = Item.sharedItem(item.id())
            copyFields(item, copy)
            copy.setRemoveOnFulfill(item.removeWhenComplete())
            detached[copy.id()] = copy
            val known = if (item.id() in referenced) subscription(item)!!.versions[item.id()] else null
            versions[copy.id()] = known ?: copy.id()
        }
        for (item in items.values) {
            val copy = detached[item.id()]!!
            for (child in item.orderedKids()) {
                for (id in item.linkIds(child)) copy.addSharedKid(detached[child.id()]!!, id)
            }
        }
        return Publication(Snapshot(root.id(), detached, versions), items, referenced)
    }

    /** Collect the items reachable through child links, adding the IDs of those already shared to [referenced]. */
    private fun collect(item: Item, items: MutableMap<Id, Item>, referenced: MutableSet<Id>) {
        if (items.containsKey(item.id())) return
        if (subscription(item) != null) referenced.add(item.id())
        items[item.id()] = item
        for (child in item.orderedKids()) collect(child, items, referenced)
    }

    /**
     * Register the publication [local], which the server accepted at [url] and returned as
     * [snapshot], keeping the local item instances. The server keeps its own copies of items it
     * already had, such as shared items here or items this device shared before it disconnected;
     * then the server's copies replace the local ones, as when opening the link. Throws Warning if
     * the server's copy is of another list or was removed, or if an item changed type.
     */
    @Throws(Item.Warning::class)
    fun acceptPublication(url: String, local: Publication, snapshot: Snapshot) {
        checkServer(originOf(url))
        checkRoot(url, snapshot)
        if (snapshot.items.isEmpty()) throw Item.Warning("This shared item was removed.")
        for (item in snapshot.items.values) {
            val mine = local.items[item.id()] ?: continue
            if (mine.removeWhenComplete() != item.removeWhenComplete()) throw Item.Warning("An item type changed on the server.")
        }
        val subscription = Subscription(url, local.items)
        subscriptions[url] = subscription
        confirmedHome = originOf(url)
        if (local.referenced.isEmpty() && matchesDraft(local.snapshot, snapshot)) {
            copyConfirmedFields(subscription, snapshot)
            for (item in subscription.items.values) refreshParents(item, true)
            return
        }
        acceptSync(null, subscription, snapshot, emptyMap())
        // Items the server did not keep are no longer part of the list.
        subscription.items.keys.retainAll(snapshot.items.keys)
    }

    /**
     * Stop following every shared list and forget the server, so that this device can share with
     * another. The items stay here as private items with their IDs, so opening their links later
     * reunites them with the server's copies. Return the server forgotten, or null if there was
     * none. Throws Warning, changing nothing, if edits are waiting to be sent.
     */
    @Throws(Item.Warning::class)
    fun disconnect(): String? {
        if (subscriptions.values.any { !it.pending.isEmpty() }) {
            throw Item.Warning("Some changes have not reached the server yet. Sync, then disconnect.")
        }
        val server = home()
        for (subscription in subscriptions()) forget(subscription)
        confirmedHome = null
        outboxOrder = ArrayList()
        return server
    }

    /** Open the publication at [url], whose server copy is [snapshot], and return the local instance of its root. */
    @Throws(Item.Warning::class)
    fun open(url: String, snapshot: Snapshot): Item? = open(null, url, snapshot)

    /**
     * Open the publication at [url], whose server copy is [snapshot], sharing existing item
     * instances and keeping private attachments under [localRoot]. Items already here, whether
     * shared or private copies under [localRoot] of a checklist this device stopped following,
     * are kept as the same instances. Return the local instance of its root. Throws Warning if the
     * server is not this device's server, the snapshot is for another root or empty, or an item
     * changed type.
     */
    @Throws(Item.Warning::class)
    fun open(localRoot: Item?, url: String, snapshot: Snapshot): Item? {
        checkServer(originOf(url))
        checkRoot(url, snapshot)
        if (snapshot.items.isEmpty()) throw Item.Warning("This shared item was removed.")
        subscriptions[url]?.let { return it.items[snapshot.root] }

        val items = LinkedHashMap(snapshot.items)
        val local = localRoot?.reachableItems()?.associateBy { it.id() } ?: emptyMap()
        var overlaps = false
        for (incoming in snapshot.items.values) {
            val existingItem = knownItem(incoming.id()) ?: local[incoming.id()] ?: continue
            if (existingItem.removeWhenComplete() != incoming.removeWhenComplete()) {
                throw Item.Warning("An item type changed on the server.")
            }
            overlaps = true
            items[incoming.id()] = existingItem
        }
        if (overlaps) {
            for (incoming in snapshot.items.values) {
                if (items[incoming.id()] === incoming) {
                    val local = Item.sharedItem(incoming.id())
                    local.setRemoveOnFulfill(incoming.removeWhenComplete())
                    items[incoming.id()] = local
                }
            }
        }
        val subscription = Subscription(url, items)
        subscriptions[url] = subscription
        if (overlaps) {
            acceptSync(localRoot, subscription, snapshot, emptyMap())
        } else {
            subscription.versions.putAll(snapshot.versions)
        }
        confirmedHome = originOf(url)
        return subscription.items[snapshot.root]
    }

    /**
     * Return whether removing [item] from all its parents would leave every shared item that is
     * reachable from [localRoot] still reachable there, so that removing a completed private
     * one-shot never drops a shared item from this device, though it may take private items.
     */
    fun keepsSharedReachable(localRoot: Item, item: Item): Boolean {
        val remaining = localRoot.reachableExcluding(setOf(item))
        return item.reachableItems().none { it !in remaining && knownItem(it.id()) === it }
    }

    /** Return whether [item] is the Shared item. */
    fun isFolder(item: Item): Boolean = folder?.item === item

    /**
     * Add the Shared item first under [localRoot], for the account signed in to on the server at
     * [origin], unless there is one or this device shares with another server. Return whether it was added.
     */
    fun createFolder(localRoot: Item, origin: String): Boolean {
        if (folder != null) return false
        val home = home()
        if (home != null && home != origin) return false
        val item = Item(FOLDER_NAME, localRoot)
        localRoot.moveKidToFront(item)
        folder = SharedFolder(item, origin)
        return true
    }

    /**
     * Stop showing the Shared item, as when signing out. It is removed from [localRoot], unless some
     * of its lists are not also elsewhere, in which case it stays as an ordinary private item, so
     * they are kept. Return whether it was removed.
     */
    fun dissolveFolder(localRoot: Item): Boolean {
        val item = folder?.item ?: return false
        folder = null
        if (!localRoot.hasKid(item)) return false
        val remaining = localRoot.reachableWithoutChildren(localRoot, setOf(item))
        if (!item.orderedKids().all { it in remaining }) return false
        localRoot.detachKid(item)
        return true
    }

    /** Show [root], a list the user has just shared, under the Shared item, if there is one. */
    fun noteShared(root: Item) {
        val item = folder?.item ?: return
        if (!item.hasKid(root) && !root.reachableItems().contains(item)) attach(item, root)
    }

    /**
     * Return the IDs of the shared items among [children], children of the Shared item, for
     * [noteRemovedFromFolder] once they are removed. Call it first, since removing an item that is
     * only under Shared stops following it.
     */
    fun folderLists(children: Collection<Item>): List<Id> = children.filter { inFolderServer(it) }.map { it.id() }

    /** Return whether [item] is shared on the Shared item's server, so that it can be under Shared. */
    private fun inFolderServer(item: Item): Boolean {
        val origin = folder?.origin ?: return false
        return subscriptions.values.any { it.url.startsWith("$origin/") && it.reaches(item) }
    }

    /** Note that the lists [ids], from [folderLists], were removed from the Shared item, so that the server forgets them. */
    fun noteRemovedFromFolder(ids: Collection<Id>) {
        val folder = folder ?: return
        folder.additions.removeAll(ids.toSet())
        folder.removals.addAll(ids)
    }

    /**
     * Show [items] under the Shared item, and ask the server to show them there on every device
     * the account signs in to, like the lists the user shares. Each must be a shared item on the
     * Shared item's server: a shared list, such as one opened from a link, or any item in one.
     * Devices then follow each through its own link, so it stays when the list it came from goes.
     * A private item is refused rather than shared, so that sharing stays a deliberate act.
     *
     * @throws Item.Warning, changing nothing, if there is no Shared item or one of [items] is not
     *   such an item.
     */
    @Throws(Item.Warning::class)
    fun addToFolder(items: Collection<Item>) {
        val folder = folder ?: throw Item.Warning("Sign in to add items to Shared.")
        for (item in items) {
            if (item === folder.item) throw Item.Warning("Shared can't be added to itself.")
            if (inFolderServer(item)) continue
            if (subscription(item) != null) {
                throw Item.Warning("${item.name()} is shared through another server, so it can't be added to Shared.")
            }
            throw Item.Warning("Only shared items can be added to Shared. Share ${item.name()} first.")
        }
        for (item in items) {
            folder.removals.remove(item.id())
            folder.additions.add(item.id())
            if (!folder.item.hasKid(item) && !item.reachableItems().contains(folder.item)) attach(folder.item, item)
        }
    }

    /**
     * Show under the Shared item the lists [lists], which the server says the account has shared,
     * in that order, given [fetched], the snapshots of those that no subscription here follows yet,
     * and [localRoot], under which subscriptions are attached. The server has forgotten
     * [removed], recorded [added], and, if [claimed], added the lists this device asked it to
     * claim. Lists that left the server's list are removed from Shared, unless edits to them are
     * still pending or they were added here since. Return whether the checklists changed.
     */
    internal fun applySharedLists(
        localRoot: Item,
        lists: List<Id>,
        fetched: Map<Id, Snapshot>,
        removed: Collection<Id>,
        added: Collection<Id>,
        claimed: Boolean,
    ): Boolean {
        val folder = folder ?: return false
        folder.removals.removeAll(removed.toSet())
        folder.additions.removeAll(added.toSet())
        if (claimed) folder.claim = false
        if (!localRoot.reachableItems().contains(folder.item)) return false
        var changed = false
        val wanted = LinkedHashSet(lists)
        for (child in folder.item.orderedKids().toList()) {
            if (!inFolderServer(child)) continue
            if (child.id() in wanted || child.id() in folder.removals || child.id() in folder.additions
                || publishedRoot(child)?.pending?.isNotEmpty() == true
            ) {
                continue
            }
            folder.item.detachKid(child)
            changed = true
        }
        for (id in lists) {
            if (id in folder.removals) continue
            val link = folder.origin + SHARE_PATH + id
            val root = subscriptions[link]?.let { it.items[it.rootId()] } ?: fetched[id]?.let {
                try {
                    open(localRoot, link, it)
                } catch (e: Item.Warning) {
                    null
                }
            } ?: continue
            if (folder.item.hasKid(root) || root.reachableItems().contains(folder.item)) continue
            attach(folder.item, root)
            changed = true
        }
        if (changed) pruneDetached(localRoot)
        return changed
    }

    /** Attach the published root [root] under the private item [parent] and update the completion of private parents. */
    fun attach(parent: Item, root: Item) {
        parent.addKid(root)
        refreshParents(root, true)
    }

    /** Queue checking off or reopening [item] through its subscription; see the other overload. */
    fun checkOff(item: Item, completed: Boolean): Boolean = checkOff(subscription(item), item, completed)

    /**
     * Queue checking off ([completed]) or reopening [item] through [subscription], and preview the
     * result locally, keeping shared links until the server confirms. Return false, changing
     * nothing, if the subscription cannot reach the item or the action does not apply.
     */
    fun checkOff(subscription: Subscription?, item: Item, completed: Boolean): Boolean {
        if (subscription == null || !isSubscribed(subscription) || !subscription.reaches(item)) return false
        val alreadyComplete = item.isComplete()
        if (completed == alreadyComplete && (!completed || !item.removeWhenComplete())) return false
        if (if (completed) item.hasIncompleteKids() else item.removeWhenComplete()) return false
        if (alreadyComplete && completed) {
            for (pending in subscription.pending) {
                if (pending is Checkoff && pending.completed && pending.itemId == item.id()) return false
            }
        }
        val id = randomId()
        val action = if (completed) {
            Checkoff.complete(id, item.id())
        } else {
            Checkoff.openItem(id, item.id(), item.completionIds(subscription.versions[item.id()]))
        }
        enqueue(subscription, action)
        preview(subscription, item, action)
        return true
    }

    /**
     * Preview [edit] immediately and queue it for sync through [subscription]. Return the local
     * instance of the edited item, or null if the edit names none. Throws Warning if the
     * subscription is no longer registered, or the edit changes links and cannot be applied.
     */
    @Throws(Item.Warning::class)
    fun queueEdit(subscription: Subscription, edit: SyncEdit): Item? {
        if (!isSubscribed(subscription)) throw Item.Warning("The shared list is unavailable.")
        if (edit.kind == SyncEdit.Kind.ADD && !subscription.items.containsKey(edit.itemId!!)) {
            // An item of another shared list: the server links it by ID.
            confirmedItem(edit.itemId)?.let { subscription.items[edit.itemId] = it }
        }
        val previewed = previewEdit(subscription, edit, HashSet(), null)
        if (!previewed && edit.kind != SyncEdit.Kind.CONTENT && edit.kind != SyncEdit.Kind.DUE) {
            throw Item.Warning("This edit cannot be applied to the current list.")
        }
        enqueue(subscription, edit)
        rememberVisibleItems()
        return edit.itemId?.let { subscription.items[it] }
    }

    /** Apply changed server state, marking the actions [resolved] accepted; see the other overloads. */
    @Throws(Item.Warning::class)
    fun acceptSync(localRoot: Item?, subscription: Subscription, snapshot: Snapshot, resolved: List<Id>): Boolean {
        val outcomes = LinkedHashMap<Id, String>()
        for (id in resolved) outcomes[id] = "accepted"
        return acceptSync(localRoot, subscription, snapshot, outcomes)
    }

    /**
     * Install the server's [snapshot] of [subscription], resolve the pending actions in [outcomes]
     * (operation ID to receipt status), keep rejected edits as drafts, replay the edits still
     * waiting for a receipt, and advance to [cursor]. Private attachments are kept under
     * [localRoot]. Return whether anything changed. Throws Warning if an item changed type.
     */
    @JvmOverloads
    @Throws(Item.Warning::class)
    fun acceptSync(
        localRoot: Item?, subscription: Subscription, snapshot: Snapshot,
        outcomes: Map<Id, String>, cursor: String? = null,
    ): Boolean {
        if (!isSubscribed(subscription)) return false
        checkRoot(subscription.url, snapshot)
        if (!subscription.refreshRequired && outcomes.isEmpty()) {
            if (cursor != null) {
                if (cursor == subscription.cursor) return false
                if (snapshot === subscription.confirmed) {
                    subscription.cursor = cursor
                    return true
                }
            } else if (subscription.cursor == null && snapshot.versions == subscription.versions) {
                return false
            }
        }

        val localDrafts = LinkedHashMap<Id, Item>()
        for (pending in subscription.pending) {
            if (pending is SyncEdit && pending.kind == SyncEdit.Kind.CREATE) {
                val itemId = pending.itemId!!
                if (!snapshot.items.containsKey(itemId)) subscription.items[itemId]?.let { localDrafts[itemId] = it }
            }
        }
        val children = LinkedHashMap<Id, List<Item>>()
        val links = LinkedHashMap<Id, List<List<Id>>>()
        for (item in snapshot.items.values) {
            val local = knownItem(item.id())
            if (local != null && item.removeWhenComplete() != local.removeWhenComplete()) {
                throw Item.Warning("An item type changed on the server. Pending edits are saved.")
            }
            val ordered = orderedChildren(item)
            children[item.id()] = ordered
            links[item.id()] = ordered.map { item.linkIds(it) }
        }

        subscription.refreshRequired = false
        val removedRoot = snapshot.items.isEmpty()
        val retired = HashSet<Item>()
        for (item in subscription.items.values) {
            val retiredHere = snapshot.retiredItems.contains(item.id()) || (removedRoot && subscription.publishes(item))
            if (retiredHere) retired.add(item)
            if (retiredHere || children.containsKey(item.id()) || localDrafts.containsKey(item.id())) {
                for (child in orderedChildren(item)) item.detachKid(child)
            }
        }
        for (item in snapshot.items.values) {
            if (!subscription.items.containsKey(item.id())) {
                var local = knownItem(item.id())
                if (local == null) {
                    local = Item.sharedItem(item.id())
                    local.setRemoveOnFulfill(item.removeWhenComplete())
                } else {
                    for (child in orderedChildren(local)) local.detachKid(child)
                }
                subscription.items[item.id()] = local
            }
        }
        copyConfirmedFields(subscription, snapshot)
        for ((id, ordered) in children) {
            val parent = subscription.items[id]!!
            val ids = links[id]!!
            for (i in ordered.indices) {
                val child = subscription.items[ordered[i].id()]!!
                for (linkId in ids[i]) parent.addSharedKid(child, linkId)
            }
        }
        for (item in retired) item.applySharedCompleted(true)
        val completedOneShots = ArrayList<Item>(retired)
        for (entry in snapshot.items.values) {
            val item = subscription.items[entry.id()]!!
            if (item.removeWhenComplete() && item.isComplete()) completedOneShots.add(item)
        }
        for (item in completedOneShots) {
            val privateParents = HashSet<Item>()
            for (parent in item.parents()) {
                if (subscription.items[parent.id()] !== parent && subscription(parent) == null) privateParents.add(parent)
            }
            if (localRoot != null) {
                for (parent in item.detachCompletedLinks(localRoot, privateParents)) refreshPrivateItem(parent)
            }
        }
        for (item in retired) {
            val sharedParents = item.parents().filter { knownItem(it.id()) === it }
            for (parent in sharedParents) parent.detachKid(item)
            for (view in subscriptions.values) view.items.remove(item.id())
        }
        for (id in localDrafts.keys) subscription.items.remove(id)
        for (item in subscription.visible()) refreshParents(item, true)

        val actions = subscription.pending.iterator()
        while (actions.hasNext()) {
            val pending = actions.next()
            val outcome = outcomes[pending.opId()] ?: continue
            if (pending is SyncEdit && outcome != "accepted") subscription.drafts.add(pending)
            actions.remove()
            outboxOrder.remove(pending.opId())
        }
        if (localRoot != null) removeConfirmedOneShots(localRoot, subscription)
        replayPending(subscription, snapshot.items.keys, localDrafts)
        rememberVisibleItems()
        subscription.confirmed = if (cursor == null) null else snapshot
        subscription.cursor = cursor
        if (removedRoot) forget(subscription)
        return true
    }

    /**
     * Remove from [localRoot] the completed private one-shots above the items of [subscription]
     * whose completion the server has confirmed, since no item under them has an action still
     * waiting for it. As when one is completed here, one stays if removing it would drop a shared
     * item from this device, and its private items go with it unless they are elsewhere.
     */
    private fun removeConfirmedOneShots(localRoot: Item, subscription: Subscription) {
        val oneShots = LinkedHashSet<Item>()
        val seen = HashSet<Item>()
        val remaining = ArrayDeque(subscription.visible())
        while (remaining.isNotEmpty()) {
            for (parent in remaining.removeFirst().parents()) {
                if (!seen.add(parent)) continue
                remaining.add(parent)
                if (!parent.isRoot() && knownItem(parent.id()) !== parent && parent.removeWhenComplete()) oneShots.add(parent)
            }
        }
        for (oneShot in oneShots) {
            if (!oneShot.isComplete() || !oneShot.childrenComplete() || oneShot.parents().none()) continue
            val inside = oneShot.reachableItems()
            val waiting = subscriptions.values.any { view ->
                view.pending.any { action -> view.items[actionTarget(action)]?.let { it in inside } == true }
            }
            if (waiting || !keepsSharedReachable(localRoot, oneShot)) continue
            for (parent in oneShot.parents().toList()) {
                parent.detachKid(oneShot)
                if (knownItem(parent.id()) !== parent) refreshPrivateItem(parent)
            }
        }
    }

    /** Return the ID of the item that [action] checks off or edits. */
    private fun actionTarget(action: Action): Id? = when (action) {
        is Checkoff -> action.itemId
        is SyncEdit -> action.target()
        else -> null
    }

    /** Restore pending previews in device order across the subscriptions that share refreshed items. */
    private fun replayPending(refreshed: Subscription, updated: Set<Id>, localDrafts: Map<Id, Item>) {
        val affected = HashSet(updated)
        val removedLinks = LinkedHashMap<Subscription, MutableSet<Id>>()
        for (queued in orderedActions()) {
            val view = queued.subscription
            val action = queued.action
            if (action is Checkoff) {
                val item = view.items[action.itemId]
                if ((view === refreshed || affected.contains(action.itemId)) && item != null && view.visible().contains(item)) {
                    preview(view, item, action)
                }
                continue
            }
            val edit = action as SyncEdit
            if (view !== refreshed && !affected.contains(edit.target())) continue
            var draft = edit.itemId?.let { localDrafts[it] }
            if (draft == null && edit.kind == SyncEdit.Kind.CREATE && view !== refreshed) draft = view.items[edit.itemId!!]
            val removed = removedLinks.getOrPut(view) { HashSet() }
            if (previewEdit(view, edit, removed, draft) && draft != null) affected.add(draft.id())
        }
    }

    /**
     * Rebase a pending edit on the current view without changing confirmed versions. A CREATE
     * installs [draft], the local instance of the new item, if given.
     */
    private fun previewEdit(subscription: Subscription, edit: SyncEdit, retiredLinks: MutableSet<Id>, draft: Item?): Boolean {
        val versions = LinkedHashMap(subscription.versions)
        versions.remove(edit.target())
        val view = Snapshot(subscription.rootId(), subscription.items, versions)
        if (edit.apply(view, retiredLinks, draft) != "accepted") return false
        if (edit.parentId != null && edit.opId == versions[edit.parentId]) {
            previewParent(subscription.items[edit.parentId]!!, edit.opId)
        }
        return true
    }

    /** Update a parent after previewing a shared attachment edit. */
    private fun previewParent(parent: Item, actionId: Id) {
        val done = parent.childrenComplete()
        if (done == parent.isComplete() || (parent.removeWhenComplete() && parent.isComplete())) return
        parent.applyCompletionIds(
            if (done) setOf(inferredCompletionId(actionId, parent.id())) else emptySet(),
        )
        refreshParents(parent, false, actionId)
    }

    /** Update the completion of a private parent after its child was removed. */
    private fun refreshPrivateItem(parent: Item) {
        if (parent.isRoot()) return
        val done = parent.childrenComplete()
        if (parent.isComplete() == done) return
        parent.applySharedCompleted(done)
        refreshParents(parent, true)
    }

    /** Preview a pending action against the IDs in the current local view. */
    private fun preview(subscription: Subscription, item: Item, action: Checkoff) {
        val wasComplete = item.isComplete()
        item.applyCompletionIds(action.applyTo(item.completionIds(subscription.versions[item.id()])))
        if (wasComplete != item.isComplete()) refreshParents(item, false, action.opId)
    }

    /**
     * Update the completion of the parents of [item], and theirs in turn. Published parents are
     * skipped if [privateOnly]; otherwise, when [actionId] is given, they get the completion IDs the
     * server will infer for that action.
     */
    private fun refreshParents(item: Item, privateOnly: Boolean, actionId: Id? = null) {
        for (parent in item.parents()) {
            val published = subscription(parent) != null
            if (parent.isRoot() && !published) continue
            if (published && (privateOnly || (parent.removeWhenComplete() && parent.isComplete()))) continue
            val done = parent.childrenComplete()
            if (parent.isComplete() != done) {
                if (published && actionId != null) {
                    val id = inferredCompletionId(actionId, parent.id())
                    parent.applyCompletionIds(if (done) setOf(id) else emptySet())
                } else {
                    parent.applySharedCompleted(done)
                }
                refreshParents(parent, privateOnly, actionId)
            }
        }
    }

    companion object {
        /** The path of share links, which end with the ID of the shared item, as SharingProtocol.link makes them. */
        private const val SHARE_PATH = "/multilist/"

        /** The name of the Shared item. */
        const val FOLDER_NAME = "Shared"

        /** Return the completion ID that both the client preview and the server's replay infer for [parentId] after [actionId]. */
        @JvmStatic
        fun inferredCompletionId(actionId: Id, parentId: Id): Id {
            val key = "multilists:parent-completion:$actionId:$parentId"
            return nameId(key)
        }

        /** Return the origin of a validated canonical checklist URL. */
        private fun originOf(url: String): String {
            val authority = url.indexOf("://") + 3
            val path = url.indexOf('/', authority)
            return if (path < 0) url else url.substring(0, path)
        }

        /** Throw Warning unless [snapshot] is of the root that ends [url]. */
        private fun checkRoot(url: String, snapshot: Snapshot) {
            if (snapshot.root.toString() != url.substring(url.lastIndexOf('/') + 1)) {
                throw Item.Warning("The server returned a different list.")
            }
        }

        /** Compare child IDs, link IDs, and display order. */
        /** Return whether the server's [stored] copy of a publication is exactly the [draft] sent. */
        private fun matchesDraft(draft: Snapshot, stored: Snapshot): Boolean {
            if (draft.items.keys != stored.items.keys) return false
            return draft.items.values.all { item ->
                val copy = stored.items[item.id()]!!
                copy.removeWhenComplete() == item.removeWhenComplete() && sameChildLinks(copy, item)
            }
        }

        private fun sameChildLinks(left: Item, right: Item): Boolean {
            if (left.numKids() != right.numKids()) return false
            val rightChildren = right.orderedKids().iterator()
            for (child in left.orderedKids()) {
                val other = rightChildren.next()
                if (child.id() != other.id() || left.linkIds(child) != right.linkIds(other)) return false
            }
            return true
        }

        /** Copy the authoritative item fields and completion versions. */
        private fun copyConfirmedFields(subscription: Subscription, snapshot: Snapshot) {
            for (item in snapshot.items.values) {
                val local = subscription.items[item.id()]!!
                val ids = item.completionIds(snapshot.versions[item.id()])
                copyFields(item, local)
                local.applyCompletionIds(ids)
            }
            subscription.versions.clear()
            subscription.versions.putAll(snapshot.versions)
        }

        /** Return the current children in display order, as a list that later link changes do not affect. */
        private fun orderedChildren(item: Item): List<Item> = item.orderedKids().toList()

        /** Copy the fields exchanged in a published snapshot. */
        private fun copyFields(from: Item, to: Item) {
            to.setName(from.name())
            to.setNote(from.note())
            to.setDueDate(from.dueDate()?.let { MilliDate(it.getTimeMillis()) })
            to.applySharedCompleted(from.isComplete())
        }
    }
}
