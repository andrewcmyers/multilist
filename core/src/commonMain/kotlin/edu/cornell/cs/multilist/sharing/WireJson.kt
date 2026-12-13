package edu.cornell.cs.multilist.sharing

import edu.cornell.cs.multilist.model.Item
import edu.cornell.cs.multilist.model.MilliDate
import edu.cornell.cs.multilist.model.Sharing.Action
import edu.cornell.cs.multilist.model.Sharing.Checkoff
import edu.cornell.cs.multilist.model.Sharing.Snapshot
import edu.cornell.cs.multilist.model.SyncEdit
import edu.cornell.cs.multilist.model.isCanonicalId
import kotlin.jvm.JvmField
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** JSON that does not have the required form. */
class JsonFormatException(message: String) : Exception(message)

/**
 * JSON encoding for published snapshots and pending actions. Decoding methods throw
 * JsonFormatException if the JSON does not have the required form.
 */
object WireJson {
    /**
     * Return the size in UTF-8 of [text] as a quoted JSON string, escaped as org.json's
     * JSONObject.quote escapes it, which earlier clients and servers used to measure text.
     */
    fun textBytes(text: String): Int {
        var size = 2
        var previous = 0.toChar()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            size += when {
                c == '\\' || c == '"' || c == '\b' || c == '\t' || c == '\n' || c == '\u000c' || c == '\r' -> 2
                c == '/' -> if (previous == '<') 2 else 1
                c < ' ' || (c >= '\u0080' && c < ' ') || (c >= ' ' && c < '℀') -> 6
                c < '\u0080' -> 1
                c < 'ࠀ' -> 2
                c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate() -> {
                    previous = text[i + 1]
                    i += 2
                    size += 4
                    continue
                }
                // Java encodes an unpaired surrogate as '?'.
                c.isSurrogate() -> 1
                else -> 3
            }
            previous = c
            i++
        }
        return size
    }

    /** Return [id] if it is a UUID in canonical form, and otherwise throw JsonFormatException. */
    fun id(id: String): String {
        if (isCanonicalId(id)) return id
        throw JsonFormatException("Expected a canonical UUID.")
    }

    /** Encode the graph under a published root. */
    fun snapshot(snapshot: Snapshot): JsonObject {
        val reachable = snapshot.items[snapshot.root]?.reachableItems() ?: emptySet()
        return records(snapshot, snapshot.items.values.filter { reachable.contains(it) })
    }

    /** Encode the records of [items] from [snapshot], with its retirement notices, for a rooted download. */
    fun records(snapshot: Snapshot, items: Iterable<Item>): JsonObject {
        val result = graphJson(snapshot, items)
        if (snapshot.retiredItems.isEmpty()) return result
        return JsonObject(result + ("retiredItems" to strings(snapshot.retiredItems)))
    }

    /** Encode the server's stored graph, including detached items. */
    fun storedGraph(graph: Snapshot): JsonObject = graphJson(graph, graph.items.values)

    /** Encode [records], the visible graph or all stored records of [snapshot]. */
    private fun graphJson(snapshot: Snapshot, records: Iterable<Item>): JsonObject {
        val items = buildJsonArray {
            for (item in records) add(record(item, snapshot.versions[item.id()]))
        }
        return buildJsonObject {
            put("root", snapshot.root)
            put("items", items)
            if (!snapshot.items.containsKey(snapshot.root)) put("removed", true)
        }
    }

    /** Encode [item], whose completion version is [version], as a record. */
    private fun record(item: Item, version: String?): JsonObject = buildJsonObject {
        put("id", item.id())
        put("name", item.name())
        put("note", item.note())
        put("due", item.dueDate()?.getTimeMillis())
        put("oneShot", item.removeWhenComplete())
        put("completed", item.isComplete())
        version?.let { put("version", it) }
        put("completionIds", strings(item.completionIds(version)))
        put("children", links(item))
    }

    /** Encode the child links of [item] in display order. */
    internal fun links(item: Item): JsonArray = buildJsonArray {
        for (child in item.orderedKids()) {
            for (link in item.linkIds(child)) {
                add(
                    buildJsonObject {
                        put("itemId", child.id())
                        put("id", link)
                    },
                )
            }
        }
    }

    /** Decode a rooted graph and reconstruct parent links from its validated child links. */
    fun snapshot(json: JsonObject): Snapshot = decodeGraph(json, false)

    /**
     * Decode the sync download [reply], which holds either a full snapshot or a delta relative to
     * [baseline], the confirmed snapshot the request was made from.
     */
    fun download(reply: JsonObject, baseline: Snapshot?): Snapshot {
        if (reply.containsKey("snapshot") == reply.containsKey("delta")) throw JsonFormatException("Expected one sync download.")
        if (reply.containsKey("snapshot")) return snapshot(reply.obj("snapshot"))

        val delta = reply.obj("delta")
        val root = id(delta.str("root"))
        if (baseline == null || root != baseline.root || !baseline.items.containsKey(root)) {
            throw JsonFormatException("Missing confirmed checklist for incremental sync.")
        }
        val updates = delta.arr("items")
        val removed = delta.optBool("removed")
        if (!removed && updates.isEmpty() && !delta.containsKey("retiredItems")) return baseline
        val retired = LinkedHashSet(baseline.retiredItems)
        if (delta.containsKey("retiredItems")) retired.addAll(ids(delta.arr("retiredItems")))
        if (removed) {
            return snapshot(
                buildJsonObject {
                    put("root", root)
                    put("retiredItems", strings(retired))
                    put("removed", true)
                    put("items", updates)
                },
            )
        }

        val records = LinkedHashMap<String, JsonObject>()
        for (row in snapshot(baseline).arr("items")) {
            val record = row.asObject()
            records[record.str("id")] = record
        }
        val received = HashSet<String>()
        for (row in updates) {
            val record = row.asObject()
            val item = id(record.str("id"))
            if (!received.add(item)) throw JsonFormatException("Duplicate item.")
            records[item] = record
        }

        val visibleRecords = ArrayList<JsonElement>()
        val visible = HashSet<String>()
        val pending = ArrayDeque<String>()
        pending.add(root)
        while (!pending.isEmpty()) {
            val item = pending.removeFirst()
            if (!visible.add(item)) continue
            val row = records[item] ?: throw JsonFormatException("Missing child item.")
            visibleRecords.add(row)
            for (link in row.arr("children")) pending.add(link.asObject().str("itemId"))
        }
        if (!visible.containsAll(received)) throw JsonFormatException("Unreachable item in sync download.")
        return snapshot(
            buildJsonObject {
                put("root", root)
                put("retiredItems", strings(retired))
                put("items", JsonArray(visibleRecords))
            },
        )
    }

    /** Decode the server's stored graph, which can include detached items. */
    fun storedGraph(json: JsonObject): Snapshot = decodeGraph(json, true)

    /** Read item and link records, validating the complete graph before installing links. */
    private fun decodeGraph(json: JsonObject, stored: Boolean): Snapshot {
        val root = id(json.str("root"))
        val items = LinkedHashMap<String, Item>()
        val versions = LinkedHashMap<String, String>()
        val outgoing = readRecords(json.arr("items"), items, versions)
        val removed = json.optBool("removed")
        if (removed == items.containsKey(root) || (removed && !stored && !items.isEmpty())) {
            throw JsonFormatException("Invalid checklist root.")
        }
        validateGraph(root, outgoing, stored)
        link(items, outgoing)
        val retired: Set<String> = if (json.containsKey("retiredItems")) HashSet(ids(json.arr("retiredItems"))) else emptySet()
        if (retired.any { items.containsKey(it) }) throw JsonFormatException("A retired item is still live.")
        return Snapshot(root, items, versions, retired)
    }

    /**
     * Every item a server stores, with the version of each, linked into one acyclic graph that
     * may have any number of roots.
     */
    class ItemStore(
        @JvmField val items: LinkedHashMap<String, Item>,
        @JvmField val versions: LinkedHashMap<String, String>,
    )

    /** Encode every item of [store], with no root. */
    fun itemStore(store: ItemStore): JsonObject {
        val records = buildJsonArray {
            for (item in store.items.values) add(record(item, store.versions[item.id()]))
        }
        return buildJsonObject { put("items", records) }
    }

    /** Decode a store encoded by [itemStore], validating that its links form an acyclic graph. */
    fun itemStore(json: JsonObject): ItemStore {
        val items = LinkedHashMap<String, Item>()
        val versions = LinkedHashMap<String, String>()
        val outgoing = readRecords(json.arr("items"), items, versions)
        validateGraph(null, outgoing, true)
        link(items, outgoing)
        return ItemStore(items, versions)
    }

    /** Install the validated child links [outgoing], by parent ID, among [items]. */
    private fun link(items: Map<String, Item>, outgoing: Map<String, Map<String, String>>) {
        for ((parentId, links) in outgoing) {
            val parent = items[parentId]!!
            for ((link, child) in links) parent.addSharedKid(items[child]!!, link)
        }
    }

    /**
     * Read the item records [rows] into [items] and [versions], unlinked. Return each item's child
     * links, by item ID, as link ID to child ID.
     */
    private fun readRecords(
        rows: JsonArray, items: MutableMap<String, Item>, versions: MutableMap<String, String>,
    ): LinkedHashMap<String, Map<String, String>> {
        val outgoing = LinkedHashMap<String, Map<String, String>>()
        val linkIds = HashSet<String>()
        for (element in rows) {
            val row = element.asObject()
            val itemId = id(row.str("id"))
            val item = Item.sharedItem(itemId)
            item.setName(row.str("name"))
            item.setNote(row.str("note"))
            item.setDueDate(if (row.isNull("due")) null else MilliDate(row.long("due")))
            if (row.containsKey("oneShot")) item.setRemoveOnFulfill(row.bool("oneShot"))
            val version = id(row.str("version"))
            val completed = row.bool("completed")
            val completions: List<String> = when {
                row.containsKey("completionIds") -> ids(row.arr("completionIds"))
                completed -> listOf(version)
                else -> emptyList()
            }
            if (completed == completions.isEmpty()) throw JsonFormatException("Inconsistent completion state.")
            item.applyCompletionIds(completions)
            if (items.put(itemId, item) != null) throw JsonFormatException("Duplicate item.")
            versions[itemId] = version
            outgoing[itemId] = readLinks(row, linkIds)
        }
        return outgoing
    }

    /** Read the child links of the item record [row] as link ID to child ID, adding the link IDs to [linkIds], which must not have them. */
    internal fun readLinks(row: JsonObject, linkIds: MutableSet<String>): Map<String, String> {
        val links = LinkedHashMap<String, String>()
        for (element in row.arr("children")) {
            val edge = element.asObject()
            val child = id(edge.str("itemId"))
            val link = id(edge.str("id"))
            links[link] = child
            if (!linkIds.add(link)) throw JsonFormatException("Duplicate link ID.")
        }
        return links
    }

    /**
     * Require that [root], if not null, has no parent and that a topological traversal from the
     * parentless items visits every item: from [root] alone, unless the graph is [stored].
     */
    internal fun validateGraph(root: String?, outgoing: Map<String, Map<String, String>>, stored: Boolean) {
        val incoming = HashMap<String, Int>()
        for (item in outgoing.keys) incoming[item] = 0
        for (links in outgoing.values) {
            for (child in links.values) {
                val parents = incoming[child] ?: throw JsonFormatException("Missing child item.")
                incoming[child] = parents + 1
            }
        }
        if (root != null && incoming.containsKey(root) && incoming[root] != 0) {
            throw JsonFormatException("Checklist root has a parent.")
        }
        val ready = ArrayDeque<String>()
        if (stored) {
            for ((item, parents) in incoming) if (parents == 0) ready.add(item)
        } else if (root != null && incoming.containsKey(root)) {
            ready.add(root)
        }
        var visited = 0
        while (!ready.isEmpty()) {
            val parent = ready.removeFirst()
            visited++
            for (child in outgoing[parent]!!.values) {
                val remaining = incoming[child]!! - 1
                incoming[child] = remaining
                if (remaining == 0) ready.add(child)
            }
        }
        if (visited != outgoing.size) throw JsonFormatException("Checklist has a cycle or unreachable items.")
    }

    /** Encode an ordered batch of actions with their original operation IDs. */
    fun actions(operations: List<Action>): JsonArray = JsonArray(operations.map { operation(it) })

    /** Encode one action with its original operation ID. */
    fun operation(action: Action): JsonObject {
        if (action is SyncEdit) return edit(action)
        val op = action as Checkoff
        return buildJsonObject {
            put("opId", op.opId)
            put("itemId", op.itemId)
            put("type", if (op.completed) "completeItem" else "openItem")
            if (!op.completed) put("observedCompletionIds", strings(op.observedCompletionIds()))
        }
    }

    /** Decode a check-off or reopen action. */
    fun checkoff(json: JsonObject): Checkoff {
        val type = json.str("type")
        val opId = id(json.str("opId"))
        val itemId = id(json.str("itemId"))
        if (type == "completeItem" && json.size == 3) return Checkoff.complete(opId, itemId)
        if (type == "openItem" && json.size == 4) {
            return Checkoff.openItem(opId, itemId, ids(json.arr("observedCompletionIds")))
        }
        throw JsonFormatException("Invalid completion action.")
    }

    /** Encode an editing action with precisely the fields of its kind. */
    private fun edit(edit: SyncEdit): JsonObject = buildJsonObject {
        put("opId", edit.opId)
        when (edit.kind) {
            SyncEdit.Kind.CREATE -> {
                put("type", "createItem")
                put("itemId", edit.itemId)
                put("parentId", edit.parentId)
                put("linkId", edit.linkId)
                put(
                    "initialValues",
                    buildJsonObject {
                        put("name", edit.name)
                        put("note", edit.note)
                        put("due", edit.afterDue)
                        put("oneShot", edit.oneShot)
                    },
                )
            }
            SyncEdit.Kind.ADD -> {
                put("type", "addLink")
                put("parentId", edit.parentId)
                put("childId", edit.itemId)
                put("linkId", edit.linkId)
            }
            SyncEdit.Kind.REMOVE -> {
                put("type", "removeLink")
                put("parentId", edit.parentId)
                put("linkId", edit.linkId)
            }
            SyncEdit.Kind.CONTENT -> {
                put("type", "editContent")
                put("itemId", edit.itemId)
                put("field", edit.field)
                put("before", edit.before)
                put("after", edit.after)
            }
            SyncEdit.Kind.DUE -> {
                put("type", "setDueDate")
                put("itemId", edit.itemId)
                put("before", edit.beforeDue)
                put("after", edit.afterDue)
            }
        }
    }

    /** Decode one supported action, rejecting fields outside its kind. */
    fun action(json: JsonObject): Action {
        val type = json.str("type")
        val op = id(json.str("opId"))
        return when (type) {
            "completeItem", "openItem" -> checkoff(json)
            "createItem" -> {
                arity(json, 6)
                val values = json.obj("initialValues")
                arity(values, 4)
                SyncEdit.create(
                    op, id(json.str("itemId")), id(json.str("parentId")), id(json.str("linkId")),
                    values.str("name"), values.str("note"), due(values, "due"), values.bool("oneShot"),
                )
            }
            "addLink" -> {
                arity(json, 5)
                SyncEdit.add(op, id(json.str("parentId")), id(json.str("childId")), id(json.str("linkId")))
            }
            "removeLink" -> {
                arity(json, 4)
                SyncEdit.remove(op, id(json.str("parentId")), id(json.str("linkId")))
            }
            "editContent" -> {
                arity(json, 6)
                val field = json.str("field")
                if (field != "name" && field != "note") throw JsonFormatException("Invalid item field.")
                SyncEdit.content(op, id(json.str("itemId")), field, json.str("before"), json.str("after"))
            }
            "setDueDate" -> {
                arity(json, 5)
                SyncEdit.due(op, id(json.str("itemId")), due(json, "before"), due(json, "after"))
            }
            else -> throw JsonFormatException("Unknown sync action.")
        }
    }

    /** Read the required field [field], a null or an integral number of milliseconds. */
    private fun due(json: JsonObject, field: String): Long? {
        val value = json[field] ?: throw JsonFormatException("Missing field $field.")
        if (value is JsonNull) return null
        return integer(value) ?: throw JsonFormatException("Invalid due date.")
    }

    /** Throw JsonFormatException unless [json] has exactly [fields] fields. */
    private fun arity(json: JsonObject, fields: Int) {
        if (json.size != fields) throw JsonFormatException("Invalid action fields.")
    }

    /** Read a list of distinct canonical UUIDs, in order. */
    internal fun ids(json: JsonArray): List<String> {
        val ids = ArrayList<String>()
        val seen = HashSet<String>()
        for (element in json) {
            val value = id(element.asString())
            if (!seen.add(value)) throw JsonFormatException("Duplicate completion ID.")
            ids.add(value)
        }
        return ids
    }

    /** Encode [values] as an array of strings. */
    internal fun strings(values: Iterable<String>): JsonArray = JsonArray(values.map { JsonPrimitive(it) })
}

private val integerLiteral = Regex("-?(0|[1-9][0-9]*)")

/** Return the value of the JSON integer [element], or null if it is not one that fits in a Long. */
private fun integer(element: JsonElement): Long? {
    if (element !is JsonPrimitive || element.isString || !integerLiteral.matches(element.content)) return null
    return element.content.toLongOrNull()
}

/** Return [element] as an object, or throw JsonFormatException. */
internal fun JsonElement.asObject(): JsonObject = this as? JsonObject ?: throw JsonFormatException("Expected an object.")

/** Return [element] as a string, or throw JsonFormatException. */
internal fun JsonElement.asString(): String {
    if (this is JsonPrimitive && isString) return content
    throw JsonFormatException("Expected a string.")
}

private fun JsonObject.field(key: String): JsonElement = this[key] ?: throw JsonFormatException("Missing field $key.")

/** Return the object field [key], or throw JsonFormatException. */
internal fun JsonObject.obj(key: String): JsonObject = field(key) as? JsonObject ?: throw JsonFormatException("Expected an object for $key.")

/** Return the array field [key], or throw JsonFormatException. */
internal fun JsonObject.arr(key: String): JsonArray = field(key) as? JsonArray ?: throw JsonFormatException("Expected an array for $key.")

/** Return the string field [key], or throw JsonFormatException. */
internal fun JsonObject.str(key: String): String {
    val value = field(key)
    if (value is JsonPrimitive && value.isString) return value.content
    throw JsonFormatException("Expected a string for $key.")
}

/** Return the Boolean field [key], or throw JsonFormatException. */
internal fun JsonObject.bool(key: String): Boolean {
    val value = field(key)
    if (value is JsonPrimitive && !value.isString) value.booleanOrNull?.let { return it }
    throw JsonFormatException("Expected true or false for $key.")
}

/** Return the Boolean field [key], or false if it is absent. */
internal fun JsonObject.optBool(key: String): Boolean = containsKey(key) && bool(key)

/** Return the integer field [key], or throw JsonFormatException. */
internal fun JsonObject.long(key: String): Long = integer(field(key)) ?: throw JsonFormatException("Expected an integer for $key.")

/** Return whether the field [key] is absent or null. */
internal fun JsonObject.isNull(key: String): Boolean = this[key] == null || this[key] is JsonNull
