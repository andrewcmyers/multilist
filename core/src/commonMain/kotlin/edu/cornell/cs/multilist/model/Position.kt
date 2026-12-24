package edu.cornell.cs.multilist.model

import kotlin.jvm.JvmField

/**
 * The current view of a [Model]: the item being shown, the path to it from the root, the item
 * being edited, and the items selected for copying. Listeners are notified when the view's items
 * change. This state is not saved with the model.
 */
class Position(private val model: Model) {
    /** The ancestors of [current], from the root down. */
    private val path = ArrayList<Item>()
    private var current: Item = model.root
    private var editing = false

    /** The child of [current] being edited, if [editing]. */
    private var edit_item: Item? = null
    private val copy_buffer: MutableSet<Item> = HashSet()
    private val listeners = ArrayList<() -> Unit>()

    init {
        debugAssert { invariant() }
    }

    /** Return the item being shown. */
    fun current(): Item = current

    /** Return the model this view shows. */
    fun model(): Model = model

    /** Check the class invariant with assertions, and return true. */
    fun invariant(): Boolean {
        if (!current.isRoot()) debugAssert { path[path.size - 1].hasKid(current) }
        for (i in 0 until path.size - 1) debugAssert { path[i].hasKid(path[i + 1]) }
        if (isEditing()) debugAssert { edit_item != null && current.hasKid(edit_item!!) }
        return true
    }

    /** Show the parent of the current item, through which it was reached. Requires that the current item is not the root. */
    fun moveUp() {
        debugAssert { invariant() }
        current = path.removeAt(path.size - 1)
        debugAssert { invariant() }
    }

    /** Trim the current path at its first link that no longer exists. */
    private fun moveUpUntilOk() {
        for (i in path.indices) {
            val parent = path[i]
            val child = if (i + 1 < path.size) path[i + 1] else current
            if (!parent.hasKid(child)) {
                current = parent
                path.subList(i, path.size).clear()
                return
            }
        }
    }

    /** Recover the current view and selection after the server removes links. Return whether the view moved. */
    fun reconcileSharedChanges(): Boolean {
        val previous = current
        moveUpUntilOk()
        copy_buffer.retainAll(model.root.reachableItems())
        return current !== previous
    }

    /** Show [k], which must be a child of the current item. */
    fun moveDownTo(k: Item) {
        debugAssert { invariant() }
        debugAssert { current.hasKid(k) }
        path.add(current)
        current = k
        debugAssert { invariant() }
    }

    /** Return the current location as child display positions from the root. */
    fun location(): IntArray = IntArray(path.size) { i ->
        val child = if (i + 1 < path.size) path[i + 1] else current
        path[i].indexOfKid(child)
    }

    /** Show the location [indexes] from [location], stopping at the deepest valid item. Requires that no edit is active. */
    fun restoreLocation(indexes: IntArray) {
        path.clear()
        current = model.root
        for (index in indexes) {
            if (index < 0 || index >= current.numKids()) return
            moveDownTo(current.get(index))
        }
    }

    /** Return the children of the current item in display order. */
    fun items(): Iterable<Item> = current.shownKids()

    /** Return the subscription through which the user reached [item], or null if it is not shared. */
    fun sharingView(item: Item): Sharing.Subscription? {
        val sharing = model.sharing()
        for (ancestor in path) {
            val root = sharing.publishedRoot(ancestor)
            if (root != null && root.reaches(item)) return root
        }
        val root = sharing.publishedRoot(current)
        return if (root != null && root.reaches(item)) root else sharing.subscription(item)
    }

    /** Add a new unnamed child to the current item and return it. */
    fun createKid(): Item {
        val result = Item("", current)
        current.addKid(result)
        notifyChanged()
        return result
    }

    /** Add [k] to the items selected for copying. Requires that no edit is active. */
    fun extendCopy(k: Item) {
        debugAssert { !isEditing() }
        copy_buffer.add(k)
    }

    /** Return a description of the selection, such as "2 items". */
    fun copybufferDesc(): String = copy_buffer.size.toString() + if (copy_buffer.size == 1) " item" else " items"

    /** Add the selected items as children of the current item. Throws Warning if none are selected or one would contain itself. */
    @Throws(Item.Warning::class)
    fun doCopy() {
        if (!isCopying()) throw Item.Warning("Nothing ready to copy.")
        for (k in copy_buffer) {
            if (reachable(k, current)) throw Item.Warning(k.name() + " cannot be under itself.")
        }
        for (k in copy_buffer) addKid(k)
    }

    private fun reachable(k1: Item, k2: Item): Boolean = reachable1(k1, k2, HashSet())

    private fun reachable1(k1: Item, k2: Item, seen: MutableSet<Item>): Boolean {
        if (k1 === k2) return true
        if (!seen.add(k1)) return false
        return k1.any { reachable1(it, k2, seen) }
    }

    /** Return whether the current item shows its completed children. */
    fun showCompleted(): Boolean = current.showComplete()

    /** Toggle whether the current item shows its completed children. */
    fun toggleShowCompleted() {
        current.showFulfilled = !current.showFulfilled
    }

    /** Return whether [k] is being edited. */
    fun isEditing(k: Item): Boolean = editing && k === edit_item

    /** Finish the active edit by setting the edited item's name to [value]. */
    fun finishEditing(value: String) {
        debugAssert { editing }
        setName(edit_item!!, value)
        editing = false
    }

    /** Start editing [k], a child of the current item. Requires that no edit is active. */
    fun startEditing(k: Item) {
        debugAssert { !editing }
        editing = true
        edit_item = k
    }

    /** Call [listener] whenever the view's items change. */
    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    private fun notifyChanged() {
        for (listener in ArrayList(listeners)) listener()
    }

    /** The earliest and latest due dates among an item's incomplete descendants, and the items that have them. */
    class DateAnalysis {
        @JvmField var first_k: Item? = null
        @JvmField var last_k: Item? = null
        @JvmField var first: ItemDate? = null
        @JvmField var last: ItemDate? = null
    }

    /** Return the due-date analysis of [item], using and adding to [cache]. */
    fun analyzeDates(cache: MutableMap<Item, DateAnalysis>, item: Item): DateAnalysis {
        cache[item]?.let { return it }
        val r = DateAnalysis()
        for (k in item) {
            val a = analyzeDates(cache, k)
            val descendant = a.first_k
            if (descendant != null && isEarlier(descendant.dueDate()!!, r.first)) {
                r.first = descendant.dueDate()
                r.first_k = descendant
            }
            val due = k.dueDate()
            if (due != null && !k.isComplete() && isEarlier(due, r.first)) {
                r.first = due
                r.first_k = k
            }
            val last = r.last
            if (due != null && !k.isComplete() && (last == null || due.isAfter(last))) {
                r.last = due
                r.last_k = k
            }
        }
        cache[item] = r
        return r
    }

    /**
     * Return whether [item] is late at [now]: it is incomplete, and its own due date or that of
     * an incomplete descendant is before [now]. Uses and adds to [cache], as [analyzeDates] does.
     */
    fun isLate(cache: MutableMap<Item, DateAnalysis>, item: Item, now: ItemDate): Boolean {
        if (item.isComplete()) return false
        val due = item.dueDate()
        if (due != null && due.isBefore(now)) return true
        val first = analyzeDates(cache, item).first
        return first != null && first.isBefore(now)
    }

    /** Return whether [item] is late at [now], as [isLate] with a cache of its own defines it. */
    fun isLate(item: Item, now: ItemDate): Boolean = isLate(HashMap(), item, now)

    /** Return whether [date] is earlier than [first], or [first] is absent. */
    private fun isEarlier(date: ItemDate, first: ItemDate?): Boolean = first == null || date.isBefore(first)

    /** Return the due-date analysis of the current item. */
    fun analyzeDates(): DateAnalysis = analyzeDates(HashMap(), current)

    /** Return a description of [k] and its parents other than the root, such as "Milk→Groceries, Errands". */
    fun topline(k: Item): String {
        val b = StringBuilder(k.name())
        var first = true
        for (parent in k.parents()) {
            // Like the top level, Shared goes without saying: it holds every list the user shares.
            if (parent === model.root || model.sharing().isFolder(parent)) continue
            b.append(if (first) "→" else ", ")
            first = false
            b.append(parent.name())
        }
        return b.toString()
    }

    /** Return whether an edit is active. */
    fun isEditing(): Boolean = editing

    /** Return the item being edited, or null if no edit is active. */
    fun editItem(): Item? = edit_item

    /** Return the display form of [date]. */
    fun dateString(date: ItemDate): String = date.toString()

    /** Return whether any items are selected for copying. */
    fun isCopying(): Boolean = copy_buffer.isNotEmpty()

    /** Return the items selected for copying. Changes to the returned set change the selection. */
    fun copyBuffer(): MutableSet<Item> = copy_buffer

    /** Clear the selection. */
    fun stopCopying() {
        copy_buffer.clear()
    }

    /** Set the current item's note. */
    fun setNote(text: String) {
        current.setNote(text)
        notifyChanged()
    }

    /**
     * Set whether [item] is complete as of [now]; see [Item.setCompleted]. A completed one-shot is
     * removed only if no shared item would become unreachable here. If items were removed, move the
     * view up out of removed items and drop subscriptions that became unreachable. Return whether
     * items were removed.
     */
    fun setCompleted(item: Item, b: Boolean, now: ItemDate): Boolean {
        val sharing = model.sharing()
        val r = item.setCompleted(b, now) { sharing.keepsSharedReachable(model.root, it) }
        if (r) {
            moveUpUntilOk()
            model.sharing().pruneDetached(model.root)
        }
        notifyChanged()
        return r
    }

    /**
     * Add [k] as the last child of the current item, which must not be shared and must not be
     * reachable from [k]. If [k] or one of its descendants is incomplete, reopen the current item
     * and its ancestors, as reopening a child does.
     */
    fun addKid(k: Item) {
        current.addKid(k)
        reopenFor(listOf(k))
        notifyChanged()
    }

    /**
     * Move the top-level checklists of the separately loaded model [imported] into the current
     * item, reopening it and its ancestors if any of them has incomplete items.
     */
    fun importChecklists(imported: Model) {
        val checklists = imported.root.orderedKids().toList()
        current.adoptKids(imported.root)
        reopenFor(checklists)
        notifyChanged()
    }

    /** Reopen the current item, and so its ancestors, if it is complete and one of [added], its new children, is not entirely complete. */
    private fun reopenFor(added: List<Item>) {
        if (!current.isComplete() || added.all { it.isComplete() && !it.hasIncompleteKids() }) return
        setCompleted(current, false, MilliDate(currentTimeMillis()))
    }

    /** A warning that a shared removal would lose locally visible children or pending edits. */
    class SharedRemovalWarning internal constructor(message: String) : Item.Warning(message) {
        private companion object {
            private const val serialVersionUID = 1L
        }
    }

    /** Remove the child [k] of the current item, with the checks of [removeKids]. */
    @Throws(Item.Warning::class)
    fun removeKid(k: Item) {
        removeKids(setOf(k), false)
    }

    /**
     * Remove the links from the current item to [children] and drop subscriptions whose last
     * attachment disappears. Throws Warning if a child is not a child of the current item, or is
     * private and has children that would no longer be reachable from the root. Unless
     * [confirmed], throws SharedRemovalWarning if the removal would lose shared children or
     * pending shared edits from this device.
     */
    @Throws(Item.Warning::class)
    fun removeKids(children: Collection<Item>, confirmed: Boolean) {
        val removed: Set<Item> = HashSet(children)
        val sharing = model.sharing()
        var hasShared = false
        for (child in removed) {
            if (!current.hasKid(child)) throw Item.Warning("Can't remove from another view")
            if (sharing.subscription(child) != null) hasShared = true
        }
        val reachable = model.root.reachableWithoutChildren(current, removed)
        for (child in removed) {
            if (sharing.subscription(child) == null && !reachable.contains(child) && child.any { !reachable.contains(it) }) {
                throw Item.Warning("Item has children that will be lost.")
            }
        }
        if (sharing.subscriptions().isEmpty()) {
            for (child in removed) current.detachKid(child)
        } else {
            if (!confirmed) {
                var losesChildren = false
                if (hasShared) {
                    for (item in removed) {
                        if (sharing.subscription(item) == null) continue
                        for (child in item) losesChildren = losesChildren or !reachable.contains(child)
                    }
                }
                val losesEdits = sharing.losesPendingEdits(reachable)
                if (losesChildren || losesEdits) {
                    var message = if (losesChildren) "Item has children that will be lost from this device." else ""
                    if (losesEdits) {
                        if (losesChildren) message += "\n\n"
                        message += "Pending shared edits will be discarded."
                    }
                    throw SharedRemovalWarning(message)
                }
            }
            for (child in removed) current.detachKid(child)
            sharing.pruneDetached(reachable)
            copy_buffer.retainAll(reachable)
        }
        notifyChanged()
    }

    /** Show the current item's children sorted by [order], or in the order they were added if it is null. */
    fun setSortOrder(order: SortOrder?) {
        current.sortOrder = order
        notifyChanged()
    }

    /** Set the name of [k]. */
    fun setName(k: Item, text: String) {
        k.setName(text)
        notifyChanged()
    }

    /** Set the current item's due date, or clear it if [d] is null. */
    fun setDate(d: ItemDate?) {
        current.setDueDate(d)
        notifyChanged()
    }
}
