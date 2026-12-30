package edu.cornell.cs.multilist.model

import kotlin.jvm.JvmField
import kotlin.jvm.JvmStatic

/**
 * A checklist item. Every item can also have children, so it is a checklist as well. Items form a
 * directed acyclic graph: an item can have several parents. A root item has no parents.
 *
 * Invariant: an item is among this item's children if and only if this item is among its parents,
 * and the display order lists exactly the children.
 */
class Item : Iterable<Item>, JavaSerializable {
    // The ID fields are transient: Java serialization, which only reads saved state from versions
    // that had no IDs, writes items as those versions did.
    @kotlin.jvm.Transient
    private var id: Id? = null
    @kotlin.jvm.Transient
    private var linkIds: MutableMap<Id, Id>? = null
    @kotlin.jvm.Transient
    private var additionalLinkIds: MutableMap<Id, MutableList<Id>>? = null
    private var name: String = "ALL"
    private var parents: MutableSet<Item> = newItems()
    private var kids: MutableSet<Item> = newItems()

    /** The order in which the children are presented. */
    private var kid_ordering: ArrayList<Item> = ArrayList()
    private var due_date: ItemDate? = null
    private var quantity = 1
    private var fulfilled = true
    @kotlin.jvm.Transient
    private var completionIds: MutableSet<Id>? = null
    private var note: String = ""

    /** Whether to show completed children. */
    internal var showFulfilled = true

    /**
     * How the children are shown, or null for the order in which they were added. Kept on this
     * device in its JSON state, and absent from the legacy Java serialized form.
     */
    @kotlin.jvm.Transient
    internal var sortOrder: SortOrder? = null

    /**
     * Whether the item, when open, shows its children's descendants indented under them. Kept on
     * this device in its JSON state, like [sortOrder].
     */
    @kotlin.jvm.Transient
    internal var showSubitems = false

    /** Whether completing this item removes it from its parents. */
    @JvmField
    var removeOnFulfill = false

    /**
     * Whether the item is an annotation: information attached to its parents, which has no
     * completion of its own and does not count toward theirs. Set when the item is made.
     */
    @kotlin.jvm.Transient
    private var annotation = false

    @kotlin.jvm.Transient
    private var unfulfilledKids = false

    @kotlin.jvm.Transient
    private var unfulfilledKids_computed = false

    /** Make a new root item. */
    constructor() {
        debugAssert { invariant() }
    }

    /** Make a new item named [name] as the last child of [parent]. */
    constructor(name: String, parent: Item) {
        this.name = name
        parent.addKid(this)
        debugAssert { invariant() }
    }

    /** A recoverable problem with a requested change, with a message for the user. */
    open class Warning(msg: String) : Exception(msg)

    /**
     * Return whether the link between this item and [k] is consistent: [k] is a child exactly when
     * this item is its parent, and the ordering lists as many children as there are. A cheap part of
     * [invariant], checked after each change to one link, so that large lists stay fast to build.
     */
    private fun linkInvariant(k: Item): Boolean =
        kids.size == kid_ordering.size && kids.contains(k) == k.parents.contains(this)

    /** Return whether this item satisfies the class invariant. */
    fun invariant(): Boolean {
        if (quantity < 1) return false
        for (p in parents) if (!p.hasKid(this)) return false
        if (kids.size != kid_ordering.size) return false
        for (k in kids) if (!k.hasParent(this)) return false
        // The ordering lists each child once: as a set, it equals kids.
        return HashSet(kid_ordering) == kids
    }

    /** Return an independent copy of this item and its descendants, preserving child order and shared descendants. */
    fun copyChecklist(): Item = copyChecklist(HashMap(), newItems(), false)

    /** Return the stable item ID, assigning one when reading a legacy item. */
    fun id(): Id = id ?: randomId().also { id = it }

    /** Return the ID of the link to the child [child], assigning one for legacy data. */
    fun linkId(child: Item): Id {
        val ids = linkIds ?: HashMap<Id, Id>().also { linkIds = it }
        val childId = child.id()
        return ids[childId] ?: randomId().also { ids[childId] = it }
    }

    /**
     * Assign missing item and link IDs throughout the graph below this item, skipping items in [seen]
     * and adding the rest to it. Return whether any IDs were assigned.
     */
    internal fun assignIdentifiers(seen: MutableSet<Item>): Boolean {
        if (!seen.add(this)) return false
        var changed = id == null
        id()
        for (child in kids) {
            changed = changed or child.assignIdentifiers(seen)
            changed = changed or (linkIds?.containsKey(child.id()) != true)
            linkId(child)
        }
        return changed
    }

    /** Attach [child], which must not create a cycle, through the existing shared link ID [linkId]. */
    fun addSharedKid(child: Item, linkId: Id) {
        if (addKid(child, linkId) || linkIds(child).contains(linkId)) return
        val extras = additionalLinkIds ?: HashMap<Id, MutableList<Id>>().also { additionalLinkIds = it }
        extras.getOrPut(child.id()) { ArrayList() }.add(linkId)
    }

    /** Return the IDs of every link to the child [child], which one display row represents. */
    fun linkIds(child: Item): List<Id> {
        val extra = additionalLinkIds?.get(child.id()) ?: return listOf(linkId(child))
        val result = ArrayList<Id>()
        result.add(linkId(child))
        result.addAll(extra)
        return result
    }

    /** Remove the link [id] to [child], detaching the child when it loses its last link. */
    fun removeSharedLink(child: Item, id: Id) {
        val extra = additionalLinkIds?.get(child.id())
        if (linkId(child) == id) {
            if (extra == null) {
                detachKid(child)
                return
            }
            linkIds!![child.id()] = extra.removeAt(0)
        } else {
            extra?.remove(id)
        }
        if (extra != null && extra.isEmpty()) additionalLinkIds!!.remove(child.id())
    }

    /** Set the shared completion state, including for a published root. */
    fun applySharedCompleted(completed: Boolean) {
        completionIds = null
        fulfilled = completed
        invalidateAncestors(newItems())
    }

    /**
     * Return the active completion IDs. A completed item without recorded completion IDs, such as
     * one saved before they existed, has [legacyVersion], its saved version, as its only ID; that
     * version must then be non-null. It is null for an item the server has not confirmed.
     */
    fun completionIds(legacyVersion: Id?): Set<Id> {
        completionIds?.let { return it.toSet() }
        return if (fulfilled) setOf(legacyVersion!!) else emptySet()
    }

    /** Replace the active completion IDs with [ids] and update the completion state to match. */
    fun applyCompletionIds(ids: Collection<Id>) {
        completionIds = sortedIds(ids)
        val completed = !ids.isEmpty()
        if (fulfilled != completed) {
            fulfilled = completed
            invalidateAncestors(newItems())
        }
    }

    /** Return the completion IDs the server last set, or null if a local change or no server set them. */
    internal fun storedCompletionIds(): Set<Id>? = completionIds?.toSet()

    /** Restore the saved completion state: [completed], with the server's completion IDs [ids] if not null. */
    internal fun restoreCompletion(completed: Boolean, ids: Collection<Id>?) {
        fulfilled = completed
        completionIds = ids?.let { sortedIds(it) }
        invalidateAncestors(newItems())
    }

    private fun invalidateAncestors(seen: MutableSet<Item>) {
        if (!seen.add(this)) return
        unfulfilledKids_computed = false
        for (parent in parents) parent.invalidateAncestors(seen)
    }

    /**
     * Return a copy of this imported checklist with parent links rebuilt from child links. Links back
     * to an ancestor are dropped. Throws IllegalArgumentException if the stored item is malformed.
     */
    fun copyChecklistForImport(): Item = copyChecklist(HashMap(), newItems(), true)

    /** Copy this checklist into [copies], dropping links back to [ancestors] if [repairCycles] and otherwise rejecting them. */
    private fun copyChecklist(copies: MutableMap<Item, Item>, ancestors: MutableSet<Item>, repairCycles: Boolean): Item {
        copies[this]?.let { return it }
        val members: Set<Any?> = kids
        if (missing(name) || missing(note) || quantity < 1 || missing(kids) || missing(kid_ordering) ||
            kids.size != kid_ordering.size || kids != HashSet(kid_ordering) || members.contains(null)
        ) {
            throw IllegalArgumentException("Invalid list item.")
        }
        val copy = Item()
        copy.name = name
        copy.note = note
        copy.quantity = quantity
        copy.due_date = due_date
        copy.fulfilled = fulfilled
        copy.showFulfilled = showFulfilled
        copy.sortOrder = sortOrder
        copy.showSubitems = showSubitems
        copy.removeOnFulfill = removeOnFulfill
        copy.annotation = annotation
        copies[this] = copy
        ancestors.add(this)
        for (kid in kid_ordering) {
            if (ancestors.contains(kid)) {
                if (!repairCycles) throw IllegalArgumentException("List contains a cycle.")
                continue
            }
            copy.addKid(kid.copyChecklist(copies, ancestors, repairCycles))
        }
        ancestors.remove(this)
        return copy
    }

    /** Return a new empty set of items. */
    fun newItems(): MutableSet<Item> = HashSet()

    /** Return whether [k] is a child of this item. */
    fun hasKid(k: Item): Boolean = kids.contains(k)

    /** Iterate over the children in no particular order. */
    override fun iterator(): Iterator<Item> = kids.iterator()

    /** Return whether [p] is a parent of this item. */
    fun hasParent(p: Item): Boolean = parents.contains(p)

    /** Return the parents, in no particular order. */
    fun parents(): Iterable<Item> = parents

    /** Return the name. */
    override fun toString(): String = name

    /** Return the note, which is empty if there is none. */
    fun note(): String = note

    /** Set the note. */
    fun setNote(n: String) {
        note = n
    }

    /** Return whether this item has no parents. */
    fun isRoot(): Boolean = parents.isEmpty()

    /** Add [k], which must not create a cycle, as the last child. Return whether it was not already a child. */
    fun addKid(k: Item): Boolean = addKid(k, null)

    /** Attach [k] as the last child with the link ID [existingLinkId], or a new one if null. Return whether it was added. */
    private fun addKid(k: Item, existingLinkId: Id?): Boolean {
        val result = kids.add(k)
        if (result) {
            kid_ordering.add(k)
            if (existingLinkId == null) {
                linkId(k)
            } else {
                val ids = linkIds ?: HashMap<Id, Id>().also { linkIds = it }
                ids[k.id()] = existingLinkId
            }
        }
        k.parents.add(this)
        if (result) invalidateAncestors(newItems())
        debugAssert { linkInvariant(k) }
        return result
    }

    /** Show the child [k] first among the children, in the order they were added. */
    internal fun moveKidToFront(k: Item) {
        if (kid_ordering.remove(k)) kid_ordering.add(0, k)
    }

    /** Move the children of [importedRoot], the root of a separately imported model, to the end of this item's children. */
    internal fun adoptKids(importedRoot: Item) {
        for (kid in importedRoot.kid_ordering) {
            addKid(kid)
            kid.parents.remove(importedRoot)
        }
        importedRoot.kids.clear()
        importedRoot.kid_ordering.clear()
        importedRoot.linkIds?.clear()
        importedRoot.additionalLinkIds?.clear()
        importedRoot.unfulfilledKids_computed = false
    }

    /** Remove the link to the child [k], which must be a child. Return true. */
    fun detachKid(k: Item): Boolean {
        val result = kids.remove(k)
        debugAssert { result }
        kid_ordering.remove(k)
        k.parents.remove(this)
        linkIds?.remove(k.id())
        additionalLinkIds?.remove(k.id())
        invalidateAncestors(newItems())
        debugAssert { linkInvariant(k) }
        return result
    }

    /**
     * Remove the links to this item from [candidates], its parents, except that one is kept if the
     * children of this item would otherwise become unreachable from [root]. Return the parents
     * whose links were removed.
     */
    fun detachCompletedLinks(root: Item, candidates: Set<Item>): List<Item> {
        var keep: Item? = null
        if (!kids.isEmpty() && !candidates.isEmpty()) {
            val remaining = root.reachableWithout(this, candidates)
            if (!remaining.containsAll(kids)) {
                for (parent in candidates) {
                    if (remaining.contains(parent) &&
                        (keep == null || parent.linkId(this) < keep.linkId(this))
                    ) {
                        keep = parent
                    }
                }
            }
        }
        val removed = ArrayList<Item>()
        for (parent in candidates) {
            if (parent !== keep && parent.detachKid(this)) removed.add(parent)
        }
        return removed
    }

    /** Return the items reachable from this item without following links from [excludedParents] to [target]. */
    private fun reachableWithout(target: Item?, excludedParents: Set<Item>): MutableSet<Item> {
        val reachable = newItems()
        val remaining = ArrayDeque<Item>()
        remaining.add(this)
        while (!remaining.isEmpty()) {
            val parent = remaining.removeFirst()
            if (!reachable.add(parent)) continue
            for (child in parent.kids) {
                if (child !== target || !excludedParents.contains(parent)) remaining.add(child)
            }
        }
        return reachable
    }

    /** Return the items reachable from this item, including this item. */
    fun reachableItems(): Set<Item> = reachableWithout(null, emptySet())

    /** Return the items reachable from this item without passing through [excluded]. */
    fun reachableExcluding(excluded: Set<Item>): Set<Item> {
        val reachable = newItems()
        val remaining = ArrayDeque<Item>()
        remaining.add(this)
        while (!remaining.isEmpty()) {
            val item = remaining.removeFirst()
            if (!excluded.contains(item) && reachable.add(item)) remaining.addAll(item.kids)
        }
        return reachable
    }

    /** Return the items reachable from this item if the links from [parent] to [children] were removed. */
    internal fun reachableWithoutChildren(parent: Item, children: Set<Item>): Set<Item> {
        val reachable = newItems()
        val remaining = ArrayDeque<Item>()
        remaining.add(this)
        while (!remaining.isEmpty()) {
            val item = remaining.removeFirst()
            if (!reachable.add(item)) continue
            for (child in item.kids) {
                if (item !== parent || !children.contains(child)) remaining.add(child)
            }
        }
        return reachable
    }

    private fun numParents(): Int = parents.size

    /** Return the name. */
    fun name(): String = name

    /** Set the name. */
    fun setName(n: String) {
        name = n
    }

    /** Return the number of children. */
    fun numKids(): Int = kids.size

    /** Return whether completing this item removes it from its parents. */
    fun removeWhenComplete(): Boolean = removeOnFulfill

    /** Set whether completing this item removes it from its parents. */
    fun setRemoveOnFulfill(b: Boolean) {
        removeOnFulfill = b
    }

    /** Return whether the item is an annotation, which has no completion and does not count toward its parents'. */
    fun isAnnotation(): Boolean = annotation

    /** Set whether the item is an annotation. Requires that it has no parents yet. */
    fun setAnnotation(b: Boolean) {
        debugAssert { parents.isEmpty() }
        annotation = b
    }

    /** Return whether this item and [other] are of the same kind: both one-shot or not, and both annotations or not. */
    fun sameKind(other: Item): Boolean = removeOnFulfill == other.removeOnFulfill && annotation == other.annotation

    /** Make this item, which must have no parents yet, of the same kind as [other]. */
    fun copyKind(other: Item) {
        removeOnFulfill = other.removeOnFulfill
        setAnnotation(other.annotation)
    }

    /** Return whether some child is not an annotation, so that the children decide this item's completion. */
    fun hasTasks(): Boolean = kids.any { !it.annotation }

    /** Set whether this item is complete, as [setCompleted] with [mayRemove] does, removing every completed one-shot. */
    fun setCompleted(f: Boolean, now: ItemDate): Boolean = setCompleted(f, now) { true }

    /**
     * Set whether this item is complete, as of the date [now], and update the completion of its
     * ancestors. Reopening an overdue item moves its due date to [now], or later to match its
     * children. Completing an item that is removed when complete, this one or an ancestor, removes
     * it from all its parents if [mayRemove] returns true for it; its children go with it unless
     * they have other parents. Return whether any items were removed as a result. A root item
     * and an annotation cannot be completed.
     */
    fun setCompleted(f: Boolean, now: ItemDate, mayRemove: (Item) -> Boolean): Boolean {
        if (isRoot() || annotation) return false
        if (fulfilled == f) return false
        var ret = false
        val due = due_date
        if (!f && due != null && due.isBefore(now)) {
            var bumpedDue: ItemDate = now
            var bumped = false
            for (k in kids) {
                val kidDue = k.due_date
                if (kidDue != null && bumpedDue.isBefore(kidDue)) {
                    bumpedDue = kidDue
                    bumped = true
                }
            }
            due_date = if (bumped) bumpedDue else now.plusDays(1)
        }
        fulfilled = f
        completionIds = null
        val remove = removeWhenComplete() && fulfilled && mayRemove(this)
        // Removing this item from a parent also removes that parent from parents.
        val currentParents: Iterable<Item> = if (remove) ArrayList(parents) else parents
        outer@ for (p in currentParents) {
            p.unfulfilledKids_computed = false
            if (remove) ret = ret or p.detachKid(this)
            for (k in p) {
                if (!k.fulfilled && !k.annotation) {
                    ret = ret or p.setCompleted(false, now, mayRemove)
                    continue@outer
                }
            }
            ret = ret or p.setCompleted(true, now, mayRemove)
        }
        return ret
    }

    /** Return the due date, or null if there is none. */
    fun dueDate(): ItemDate? = due_date

    /** Sort the children in display order by [order]. */
    fun sortKids(order: SortOrder) {
        kid_ordering = ArrayList(kids.sortedWith(comparator(order)))
    }

    /** Return how the children are shown, or null if in the order they were added. */
    fun sortOrder(): SortOrder? = sortOrder

    /** Show the children sorted by [order], or in the order they were added if it is null. */
    fun setSortOrder(order: SortOrder?) {
        sortOrder = order
    }

    /** Return whether the item, when open, shows its children's descendants indented under them. */
    fun showsSubitems(): Boolean = showSubitems

    /** Return the children in the order they are shown: by [sortOrder], with ties in the order added. */
    fun shownKids(): List<Item> = sortOrder?.let { kid_ordering.sortedWith(comparator(it)) } ?: kid_ordering

    private fun comparator(order: SortOrder): Comparator<Item> = when (order) {
        SortOrder.ALPHABETIC -> Comparator { o1, o2 ->
            o1.name().lowercase().compareTo(o2.name().lowercase())
        }
        SortOrder.DUE_DATE -> Comparator { o1, o2 ->
            val d1 = o1.dueDate()
            val d2 = o2.dueDate()
            when {
                d1 == null && d2 == null -> 0
                d1 == null -> -1
                d2 == null -> 1
                else -> d1.compareTo(d2)
            }
        }
    }

    /** Return the child at display position [i]. */
    internal fun get(i: Int): Item {
        debugAssert { i >= 0 && i < kids.size }
        return kid_ordering[i]
    }

    /** Return the display position of the child [kid], or -1 if it is not a child. */
    internal fun indexOfKid(kid: Item): Int = kid_ordering.indexOf(kid)

    /** Return the children in display order. */
    fun orderedKids(): Iterable<Item> = kid_ordering

    /** Set the due date, or clear it if [d] is null. */
    fun setDueDate(d: ItemDate?) {
        due_date = d
    }

    /** Return whether this item is complete. */
    fun isComplete(): Boolean = fulfilled

    /** Return whether every immediate child that is not an annotation is complete. */
    fun childrenComplete(): Boolean = kids.all { it.annotation || it.fulfilled }

    /** Return whether any descendant is incomplete, not counting annotations and what is under them. */
    fun hasIncompleteKids(): Boolean {
        if (unfulfilledKids_computed) return unfulfilledKids
        unfulfilledKids_computed = true
        unfulfilledKids = false
        unfulfilledKids = kids.any { !it.annotation && (!it.fulfilled || it.hasIncompleteKids()) }
        return unfulfilledKids
    }

    /** Return whether completed children are shown. */
    fun showComplete(): Boolean = showFulfilled

    /** Set whether completed children are shown. */
    fun setShowComplete(c: Boolean) {
        showFulfilled = c
    }

    companion object {
        private const val serialVersionUID = -7216453968867906427L

        /** The due date of an item that has none. */
        @JvmField
        val NO_DATE: ItemDate? = null

        /** Make a new root item with the existing shared ID [id]. */
        @JvmStatic
        fun sharedItem(id: Id): Item {
            val item = Item()
            item.id = id
            return item
        }
    }
}

/** Return a mutable copy of [ids] that iterates in sorted order, as the completion IDs are kept. */
internal fun sortedIds(ids: Collection<Id>): MutableSet<Id> = ids.sorted().toCollection(LinkedHashSet())
