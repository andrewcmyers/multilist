package edu.cornell.cs.multilist.model

import edu.cornell.cs.multilist.model.Sharing.Snapshot
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * A durable graph or field edit with its original IDs and values. Which fields are set depends on
 * [kind]: see the factory methods.
 */
class SyncEdit private constructor(
    @JvmField val kind: Kind,
    @JvmField val opId: Id,
    @JvmField val itemId: Id?,
    @JvmField val parentId: Id?,
    @JvmField val linkId: Id?,
    @JvmField val field: String?,
    @JvmField val before: String?,
    @JvmField val after: String?,
    @JvmField val name: String?,
    @JvmField val note: String?,
    @JvmField val beforeDue: Long?,
    @JvmField val afterDue: Long?,
    @JvmField val oneShot: Boolean,
    /** For CREATE, whether the new item is an annotation. */
    @JvmField val annotation: Boolean = false,
) : Sharing.Action {
    /** The kinds of edit. */
    enum class Kind { CREATE, ADD, REMOVE, CONTENT, DUE }

    override fun opId(): Id = opId

    /** Return the ID that must be reachable through the publication to apply this edit. */
    fun target(): Id = parentId ?: itemId!!

    /**
     * Return whether applying this edit to [graph], as it is before the edit, can change the
     * completion of its parent: whether it creates, adds, or removes a child that is not an
     * annotation.
     */
    fun affectsCompletion(graph: Snapshot): Boolean = when (kind) {
        Kind.CREATE -> !annotation
        Kind.ADD -> graph.items[itemId!!]?.isAnnotation() != true
        Kind.REMOVE -> graph.items[parentId!!]?.let { childWithLink(it, linkId!!) }?.isAnnotation() != true
        Kind.CONTENT, Kind.DUE -> false
    }

    /** Return the live target within this publication, or null if the root does not reach it. */
    fun visibleTarget(graph: Snapshot): Item? {
        val root = graph.items[graph.root]
        val item = graph.items[target()]
        return if (root != null && root.reachableItems().contains(item)) item else null
    }

    /** Return the text field of [item] that this CONTENT edit changes. */
    fun textOf(item: Item): String = if (field == "name") item.name() else item.note()

    /**
     * Return the text that results from applying this CONTENT edit to [current], or null if the
     * change conflicts with it. Concurrent changes to separate parts of a note are merged.
     */
    fun mergedText(current: String): String? {
        val before = before!!
        val after = after!!
        if (current == before || current == after) return after
        if (after == before) return current
        if (field != "note") return null
        val local = Change(before, after)
        val remote = Change(before, current)
        if (local.start == remote.start) return null
        val first = if (local.start < remote.start) local else remote
        val second = if (first === local) remote else local
        if (first.end > second.start) return null
        return before.substring(0, first.start) + first.replacement + before.substring(first.end, second.start) +
            second.replacement + before.substring(second.end)
    }

    /** A contiguous replacement that turns a base text into a result. */
    private class Change(base: String, result: String) {
        val start: Int
        val end: Int
        val replacement: String

        init {
            var prefix = 0
            var baseEnd = base.length
            var resultEnd = result.length
            while (prefix < minOf(baseEnd, resultEnd) && base[prefix] == result[prefix]) prefix++
            while (baseEnd > prefix && resultEnd > prefix && base[baseEnd - 1] == result[resultEnd - 1]) {
                baseEnd--
                resultEnd--
            }
            start = prefix
            end = baseEnd
            replacement = result.substring(prefix, resultEnd)
        }
    }

    /**
     * Apply this edit to [graph] after authorization and return its receipt status, "accepted" or
     * "conflict". Links that a REMOVE detaches are added to [retiredLinks]. A CREATE installs
     * [draft], if given, instead of a new item.
     */
    @JvmOverloads
    fun apply(graph: Snapshot, retiredLinks: MutableSet<Id>, draft: Item? = null): String {
        val target = visibleTarget(graph) ?: return "conflict"
        when (kind) {
            Kind.CONTENT -> {
                val current = textOf(target)
                val updated = mergedText(current) ?: return "conflict"
                if (updated == current) return "accepted"
                if (field == "name") target.setName(updated) else target.setNote(updated)
            }
            Kind.DUE -> {
                val due = dueOf(target)
                if (sameDue(due, afterDue)) return "accepted"
                if (!sameDue(due, beforeDue)) return "conflict"
                target.setDueDate(afterDue?.let { MilliDate(it) })
            }
            Kind.REMOVE -> {
                val linkId = linkId!!
                val removed = childWithLink(target, linkId) ?: return "accepted"
                target.removeSharedLink(removed, linkId)
                retiredLinks.add(linkId)
            }
            Kind.CREATE -> {
                val itemId = itemId!!
                val linkId = linkId!!
                if (graph.items.containsKey(itemId)) {
                    val existing = childWithLink(target, linkId)
                    if (existing != null && existing.id() == itemId) return "accepted"
                    if (draft == null || graph.items[itemId] !== draft) return "conflict"
                }
                if (linkId in retiredLinks || hasLink(graph, linkId)) return "conflict"
                val created = draft ?: Item.sharedItem(itemId)
                created.setName(name!!)
                created.setNote(note!!)
                created.setDueDate(afterDue?.let { MilliDate(it) })
                created.setRemoveOnFulfill(oneShot)
                if (draft == null) created.setAnnotation(annotation)
                created.applySharedCompleted(false)
                graph.items[itemId] = created
                graph.versions[itemId] = itemId
                target.addSharedKid(created, linkId)
            }
            Kind.ADD -> {
                val linkId = linkId!!
                val child = graph.items[itemId!!] ?: return "conflict"
                if (childWithLink(target, linkId) === child || linkId in retiredLinks) return "accepted"
                if (hasLink(graph, linkId) || child.reachableItems().contains(target) || child.id() == graph.root) {
                    return "conflict"
                }
                target.addSharedKid(child, linkId)
            }
        }
        graph.versions[target.id()] = opId
        return "accepted"
    }

    companion object {
        /** Create an item, an annotation if [annotation], and its first attachment through one action. */
        @JvmStatic
        @JvmOverloads
        fun create(
            opId: Id, itemId: Id, parentId: Id, linkId: Id,
            name: String, note: String, due: Long?, oneShot: Boolean, annotation: Boolean = false,
        ): SyncEdit = SyncEdit(Kind.CREATE, opId, itemId, parentId, linkId, null, null, null, name, note, null, due, oneShot, annotation)

        /** Attach a stored item with a fresh link ID. */
        @JvmStatic
        fun add(opId: Id, parentId: Id, childId: Id, linkId: Id): SyncEdit =
            SyncEdit(Kind.ADD, opId, childId, parentId, linkId, null, null, null, null, null, null, null, false)

        /** Detach the link the user observed. */
        @JvmStatic
        fun remove(opId: Id, parentId: Id, linkId: Id): SyncEdit =
            SyncEdit(Kind.REMOVE, opId, null, parentId, linkId, null, null, null, null, null, null, null, false)

        /** Change the item's name or note. [field] must be "name" or "note". */
        @JvmStatic
        fun content(opId: Id, itemId: Id, field: String, before: String, after: String): SyncEdit {
            require(field == "name" || field == "note") { "Unknown text field." }
            return SyncEdit(Kind.CONTENT, opId, itemId, null, null, field, before, after, null, null, null, null, false)
        }

        /** Change or clear the item's due date. */
        @JvmStatic
        fun due(opId: Id, itemId: Id, before: Long?, after: Long?): SyncEdit =
            SyncEdit(Kind.DUE, opId, itemId, null, null, null, null, null, null, null, before, after, false)

        /** Return the due date of [item] in milliseconds, or null if it has none. */
        @JvmStatic
        fun dueOf(item: Item): Long? = item.dueDate()?.getTimeMillis()

        /** Compare due dates, treating two absent dates as equal. */
        @JvmStatic
        fun sameDue(left: Long?, right: Long?): Boolean = left == right

        /** Return the child that [parent] reaches through the link [linkId], or null. */
        @JvmStatic
        fun childWithLink(parent: Item, linkId: Id): Item? = parent.firstOrNull { parent.linkIds(it).contains(linkId) }

        /** Return whether any item in [graph] already uses the link ID [linkId]. */
        @JvmStatic
        fun hasLink(graph: Snapshot, linkId: Id): Boolean = graph.items.values.any { childWithLink(it, linkId) != null }
    }
}
