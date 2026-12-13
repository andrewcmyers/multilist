package edu.cornell.cs.multilist.sharing

import edu.cornell.cs.multilist.model.Item
import edu.cornell.cs.multilist.model.MilliDate
import edu.cornell.cs.multilist.model.Sharing.Action
import edu.cornell.cs.multilist.model.Sharing.Checkoff
import edu.cornell.cs.multilist.model.Sharing.Snapshot
import edu.cornell.cs.multilist.model.SyncEdit
import java.util.ArrayDeque
import java.util.Collections
import java.util.UUID
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * JSON encoding for published snapshots and pending actions. Decoding methods throw
 * JSONException if the JSON does not have the required form.
 */
object Wire {
    /** Return the size in UTF-8 of [text] as a quoted JSON string. */
    @JvmStatic
    fun textBytes(text: String): Int = JSONObject.quote(text).toByteArray(Charsets.UTF_8).size

    /** Return [id] if it is a UUID in canonical form, and otherwise throw JSONException. */
    @JvmStatic
    @Throws(JSONException::class)
    fun id(id: String): String {
        try {
            if (UUID.fromString(id).toString() == id) return id
        } catch (ignored: IllegalArgumentException) {
            // Reported below.
        }
        throw JSONException("Expected a canonical UUID.")
    }

    /** Encode the graph under a published root. */
    @JvmStatic
    @Throws(JSONException::class)
    fun snapshot(snapshot: Snapshot): JSONObject {
        val reachable = snapshot.items[snapshot.root]?.reachableItems() ?: Collections.emptySet()
        return records(snapshot, snapshot.items.values.filter { reachable.contains(it) })
    }

    /** Encode the records of [items] from [snapshot], with its retirement notices, for a rooted download. */
    @JvmStatic
    @Throws(JSONException::class)
    fun records(snapshot: Snapshot, items: Iterable<Item>): JSONObject {
        val result = graphJson(snapshot, items)
        if (!snapshot.retiredItems.isEmpty()) result.put("retiredItems", JSONArray(snapshot.retiredItems))
        return result
    }

    /** Encode the server's stored graph, including detached items. */
    @JvmStatic
    @Throws(JSONException::class)
    fun storedGraph(graph: Snapshot): JSONObject = graphJson(graph, graph.items.values)

    /** Encode [records], the visible graph or all stored records of [snapshot]. */
    private fun graphJson(snapshot: Snapshot, records: Iterable<Item>): JSONObject {
        val items = JSONArray()
        for (item in records) {
            val links = JSONArray()
            for (child in item.orderedKids()) {
                for (id in item.linkIds(child)) links.put(JSONObject().put("itemId", child.id()).put("id", id))
            }
            val due = item.dueDate()
            items.put(
                JSONObject()
                    .put("id", item.id()).put("name", item.name()).put("note", item.note())
                    .put("due", if (due == null) JSONObject.NULL else due.getTimeMillis())
                    .put("oneShot", item.removeWhenComplete())
                    .put("completed", item.isComplete()).put("version", snapshot.versions[item.id()])
                    .put("completionIds", JSONArray(item.completionIds(snapshot.versions[item.id()])))
                    .put("children", links),
            )
        }
        val json = JSONObject().put("root", snapshot.root).put("items", items)
        if (!snapshot.items.containsKey(snapshot.root)) json.put("removed", true)
        return json
    }

    /** Decode a rooted graph and reconstruct parent links from its validated child links. */
    @JvmStatic
    @Throws(JSONException::class)
    fun snapshot(json: JSONObject): Snapshot = decodeGraph(json, false)

    /**
     * Decode the sync download [reply], which holds either a full snapshot or a delta relative to
     * [baseline], the confirmed snapshot the request was made from.
     */
    @JvmStatic
    @Throws(JSONException::class)
    fun download(reply: JSONObject, baseline: Snapshot?): Snapshot {
        if (reply.has("snapshot") == reply.has("delta")) throw JSONException("Expected one sync download.")
        if (reply.has("snapshot")) return snapshot(reply.getJSONObject("snapshot"))

        val delta = reply.getJSONObject("delta")
        val root = id(delta.getString("root"))
        if (baseline == null || root != baseline.root || !baseline.items.containsKey(root)) {
            throw JSONException("Missing confirmed checklist for incremental sync.")
        }
        val updates = delta.getJSONArray("items")
        val removed = delta.optBoolean("removed")
        if (!removed && updates.length() == 0 && !delta.has("retiredItems")) return baseline
        val retired = LinkedHashSet(baseline.retiredItems)
        if (delta.has("retiredItems")) retired.addAll(ids(delta.getJSONArray("retiredItems")))
        val merged = JSONObject().put("root", root).put("retiredItems", JSONArray(retired))
        if (removed) return snapshot(merged.put("removed", true).put("items", updates))

        val records = LinkedHashMap<String, JSONObject>()
        val cached = snapshot(baseline).getJSONArray("items")
        for (i in 0 until cached.length()) {
            val row = cached.getJSONObject(i)
            records[row.getString("id")] = row
        }
        val received = HashSet<String>()
        for (i in 0 until updates.length()) {
            val row = updates.getJSONObject(i)
            val item = id(row.getString("id"))
            if (!received.add(item)) throw JSONException("Duplicate item.")
            records[item] = row
        }

        val visibleRecords = JSONArray()
        val visible = HashSet<String>()
        val pending = ArrayDeque<String>()
        pending.add(root)
        while (!pending.isEmpty()) {
            val item = pending.remove()
            if (!visible.add(item)) continue
            val row = records[item] ?: throw JSONException("Missing child item.")
            visibleRecords.put(row)
            val links = row.getJSONArray("children")
            for (i in 0 until links.length()) pending.add(links.getJSONObject(i).getString("itemId"))
        }
        if (!visible.containsAll(received)) throw JSONException("Unreachable item in sync download.")
        return snapshot(merged.put("items", visibleRecords))
    }

    /** Decode the server's stored graph, which can include detached items. */
    @JvmStatic
    @Throws(JSONException::class)
    fun storedGraph(json: JSONObject): Snapshot = decodeGraph(json, true)

    /** Read item and link records, validating the complete graph before installing links. */
    private fun decodeGraph(json: JSONObject, stored: Boolean): Snapshot {
        val root = id(json.getString("root"))
        val items = LinkedHashMap<String, Item>()
        val versions = LinkedHashMap<String, String>()
        val outgoing = LinkedHashMap<String, Map<String, String>>()
        val linkIds = HashSet<String>()
        val rows = json.getJSONArray("items")
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val itemId = id(row.getString("id"))
            val item = Item.sharedItem(itemId)
            item.setName(row.getString("name"))
            item.setNote(row.getString("note"))
            item.setDueDate(if (row.isNull("due")) null else MilliDate(row.getLong("due")))
            if (row.has("oneShot")) item.setRemoveOnFulfill(row.getBoolean("oneShot"))
            val version = id(row.getString("version"))
            val completed = row.getBoolean("completed")
            val completions: List<String> = when {
                row.has("completionIds") -> ids(row.getJSONArray("completionIds"))
                completed -> Collections.singletonList(version)
                else -> Collections.emptyList()
            }
            if (completed == completions.isEmpty()) throw JSONException("Inconsistent completion state.")
            item.applyCompletionIds(completions)
            if (items.put(itemId, item) != null) throw JSONException("Duplicate item.")
            versions[itemId] = version

            val links = LinkedHashMap<String, String>()
            val edges = row.getJSONArray("children")
            for (j in 0 until edges.length()) {
                val edge = edges.getJSONObject(j)
                val child = id(edge.getString("itemId"))
                val link = id(edge.getString("id"))
                links[link] = child
                if (!linkIds.add(link)) throw JSONException("Duplicate link ID.")
            }
            outgoing[itemId] = links
        }
        val removed = json.optBoolean("removed")
        if (removed == items.containsKey(root) || (removed && !stored && !items.isEmpty())) {
            throw JSONException("Invalid checklist root.")
        }
        validateGraph(root, outgoing, stored)
        for ((parentId, links) in outgoing) {
            val parent = items[parentId]!!
            for ((link, child) in links) parent.addSharedKid(items[child]!!, link)
        }
        val retired: Set<String> =
            if (json.has("retiredItems")) HashSet(ids(json.getJSONArray("retiredItems"))) else Collections.emptySet()
        if (!Collections.disjoint(retired, items.keys)) throw JSONException("A retired item is still live.")
        return Snapshot(root, items, versions, retired)
    }

    /**
     * Require that [root] has no parent and that a topological traversal from the parentless items
     * visits every item: from [root] alone, unless the graph is [stored].
     */
    internal fun validateGraph(root: String, outgoing: Map<String, Map<String, String>>, stored: Boolean) {
        val incoming = HashMap<String, Int>()
        for (item in outgoing.keys) incoming[item] = 0
        for (links in outgoing.values) {
            for (child in links.values) {
                val parents = incoming[child] ?: throw JSONException("Missing child item.")
                incoming[child] = parents + 1
            }
        }
        if (incoming.containsKey(root) && incoming[root] != 0) throw JSONException("Checklist root has a parent.")
        val ready = ArrayDeque<String>()
        if (stored) {
            for ((item, parents) in incoming) if (parents == 0) ready.add(item)
        } else if (incoming.containsKey(root)) {
            ready.add(root)
        }
        var visited = 0
        while (!ready.isEmpty()) {
            val parent = ready.remove()
            visited++
            for (child in outgoing[parent]!!.values) {
                val remaining = incoming[child]!! - 1
                incoming[child] = remaining
                if (remaining == 0) ready.add(child)
            }
        }
        if (visited != outgoing.size) throw JSONException("Checklist has a cycle or unreachable items.")
    }

    /** Encode an ordered batch of actions with their original operation IDs. */
    @JvmStatic
    @Throws(JSONException::class)
    fun actions(operations: List<Action>): JSONArray {
        val batch = JSONArray()
        for (op in operations) batch.put(operation(op))
        return batch
    }

    /** Encode one action with its original operation ID. */
    @JvmStatic
    @Throws(JSONException::class)
    fun operation(action: Action): JSONObject {
        if (action is SyncEdit) return edit(action)
        val op = action as Checkoff
        val json = JSONObject().put("opId", op.opId).put("itemId", op.itemId)
            .put("type", if (op.completed) "completeItem" else "openItem")
        if (!op.completed) json.put("observedCompletionIds", JSONArray(op.observedCompletionIds()))
        return json
    }

    /** Decode a check-off or reopen action. */
    @JvmStatic
    @Throws(JSONException::class)
    fun checkoff(json: JSONObject): Checkoff {
        val type = json.getString("type")
        val opId = id(json.getString("opId"))
        val itemId = id(json.getString("itemId"))
        if (type == "completeItem" && json.length() == 3) return Checkoff.complete(opId, itemId)
        if (type == "openItem" && json.length() == 4) {
            return Checkoff.openItem(opId, itemId, ids(json.getJSONArray("observedCompletionIds")))
        }
        throw JSONException("Invalid completion action.")
    }

    /** Encode an editing action with precisely the fields of its kind. */
    private fun edit(edit: SyncEdit): JSONObject {
        val json = JSONObject().put("opId", edit.opId)
        return when (edit.kind) {
            SyncEdit.Kind.CREATE -> json.put("type", "createItem").put("itemId", edit.itemId).put("parentId", edit.parentId)
                .put("linkId", edit.linkId).put(
                    "initialValues",
                    JSONObject().put("name", edit.name).put("note", edit.note)
                        .put("due", nullable(edit.afterDue)).put("oneShot", edit.oneShot),
                )
            SyncEdit.Kind.ADD -> json.put("type", "addLink").put("parentId", edit.parentId).put("childId", edit.itemId)
                .put("linkId", edit.linkId)
            SyncEdit.Kind.REMOVE -> json.put("type", "removeLink").put("parentId", edit.parentId).put("linkId", edit.linkId)
            SyncEdit.Kind.CONTENT -> json.put("type", "editContent").put("itemId", edit.itemId).put("field", edit.field)
                .put("before", edit.before).put("after", edit.after)
            SyncEdit.Kind.DUE -> json.put("type", "setDueDate").put("itemId", edit.itemId)
                .put("before", nullable(edit.beforeDue)).put("after", nullable(edit.afterDue))
        }
    }

    /** Decode one supported action, rejecting fields outside its kind. */
    @JvmStatic
    @Throws(JSONException::class)
    fun action(json: JSONObject): Action {
        val type = json.getString("type")
        val op = id(json.getString("opId"))
        return when (type) {
            "completeItem", "openItem" -> checkoff(json)
            "createItem" -> {
                arity(json, 6)
                val values = json.getJSONObject("initialValues")
                arity(values, 4)
                SyncEdit.create(
                    op, id(json.getString("itemId")), id(json.getString("parentId")), id(json.getString("linkId")),
                    values.getString("name"), values.getString("note"), due(values, "due"), values.getBoolean("oneShot"),
                )
            }
            "addLink" -> {
                arity(json, 5)
                SyncEdit.add(op, id(json.getString("parentId")), id(json.getString("childId")), id(json.getString("linkId")))
            }
            "removeLink" -> {
                arity(json, 4)
                SyncEdit.remove(op, id(json.getString("parentId")), id(json.getString("linkId")))
            }
            "editContent" -> {
                arity(json, 6)
                val field = json.getString("field")
                if (field != "name" && field != "note") throw JSONException("Invalid item field.")
                SyncEdit.content(op, id(json.getString("itemId")), field, json.getString("before"), json.getString("after"))
            }
            "setDueDate" -> {
                arity(json, 5)
                SyncEdit.due(op, id(json.getString("itemId")), due(json, "before"), due(json, "after"))
            }
            else -> throw JSONException("Unknown sync action.")
        }
    }

    /** Return [value] for a required JSON field, using JSON null if it is null. */
    private fun nullable(value: Long?): Any = value ?: JSONObject.NULL

    /** Read the required field [field], a null or an integral number of milliseconds. */
    private fun due(json: JSONObject, field: String): Long? {
        val value = json.get(field)
        if (value === JSONObject.NULL) return null
        if (value is Int || value is Long) return (value as Number).toLong()
        throw JSONException("Invalid due date.")
    }

    /** Throw JSONException unless [json] has exactly [fields] fields. */
    private fun arity(json: JSONObject, fields: Int) {
        if (json.length() != fields) throw JSONException("Invalid action fields.")
    }

    /** Read a list of distinct canonical UUIDs, in order. */
    internal fun ids(json: JSONArray): List<String> {
        val ids = ArrayList<String>()
        val seen = HashSet<String>()
        for (i in 0 until json.length()) {
            val value = id(json.getString(i))
            if (!seen.add(value)) throw JSONException("Duplicate completion ID.")
            ids.add(value)
        }
        return ids
    }
}
