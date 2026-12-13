package edu.cornell.cs.multilist.model

import edu.cornell.cs.multilist.model.Sharing.Subscription
import edu.cornell.cs.multilist.sharing.Wire
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * The JSON format for saved device state and exported checklists. A document is one of two kinds:
 * a model, which is the device's saved state or a full backup, or a checklist exported from
 * inside one. Both hold a root and a flat list of item records, each with its child links. A model
 * can also hold the device's sharing state, whose confirmed snapshots and pending actions are in
 * the formats of [Wire]. Decoding methods throw JSONException if the JSON does not have the
 * required form.
 */
object Storage {
    /** The format version this code writes. */
    const val VERSION = 1

    private const val FORMAT = "multilist"

    /** Encode [model], including its sharing state. */
    @JvmStatic
    @Throws(JSONException::class)
    fun model(model: Model): JSONObject {
        val sharing = model.sharingIfPresent()
        val extra = ArrayList<Item>()
        if (sharing != null) for (subscription in sharing.subscriptions()) extra.addAll(subscription.items.values)
        val json = document("model", model.root, extra)
        if (sharing != null) json.put("sharing", sharing(sharing))
        return json
    }

    /** Encode [checklist] and its descendants as an exported checklist. */
    @JvmStatic
    @Throws(JSONException::class)
    fun checklist(checklist: Item): JSONObject = document("checklist", checklist, Collections.emptyList())

    /** Return whether [json] is a model document, rather than a checklist. */
    @JvmStatic
    @Throws(JSONException::class)
    fun isModel(json: JSONObject): Boolean {
        checkHeader(json)
        return json.getString("kind") == "model"
    }

    /** Decode a model document, including its sharing state. */
    @JvmStatic
    @Throws(JSONException::class)
    fun model(json: JSONObject): Model {
        if (!isModel(json)) throw JSONException("Expected a model.")
        val items = decodeItems(json)
        val model = Model(items[json.getString("root")]!!)
        if (json.has("sharing")) model.restoreSharing(decodeSharing(json.getJSONObject("sharing"), items))
        return model
    }

    /** Decode a checklist document, returning its root. */
    @JvmStatic
    @Throws(JSONException::class)
    fun checklist(json: JSONObject): Item {
        if (isModel(json)) throw JSONException("Expected a checklist.")
        if (json.has("sharing")) throw JSONException("An exported checklist has no sharing state.")
        return decodeItems(json)[json.getString("root")]!!
    }

    private fun checkHeader(json: JSONObject) {
        if (json.optString("format") != FORMAT) throw JSONException("Not a MultiLists document.")
        val version = json.getInt("version")
        if (version > VERSION) throw JSONException("This document uses a newer format, version $version.")
        if (version < 1) throw JSONException("Invalid format version.")
        val kind = json.getString("kind")
        if (kind != "model" && kind != "checklist") throw JSONException("Unknown document kind.")
    }

    /**
     * Encode the items reachable from [root] or from any of [extra], in breadth-first display order
     * from [root] and then from each of [extra]. Throws IllegalStateException if two of the items
     * have the same ID.
     */
    private fun document(kind: String, root: Item, extra: Collection<Item>): JSONObject {
        val order = ArrayList<Item>()
        val seen = Collections.newSetFromMap(IdentityHashMap<Item, Boolean>())
        val pending = ArrayDeque<Item>()
        pending.add(root)
        pending.addAll(extra)
        while (!pending.isEmpty()) {
            val item = pending.remove()
            if (!seen.add(item)) continue
            order.add(item)
            pending.addAll(item.orderedKids())
        }
        val byId = HashMap<String, Item>()
        val items = JSONArray()
        for (item in order) {
            val other = byId.put(item.id(), item)
            check(other == null) { "Two items have the ID ${item.id()}." }
            items.put(item(item))
        }
        return JSONObject().put("format", FORMAT).put("version", VERSION).put("kind", kind)
            .put("root", root.id()).put("items", items)
    }

    private fun item(item: Item): JSONObject {
        val children = JSONArray()
        for (child in item.orderedKids()) {
            for (link in item.linkIds(child)) children.put(JSONObject().put("itemId", child.id()).put("id", link))
        }
        val json = JSONObject().put("id", item.id()).put("name", item.name()).put("note", item.note())
            .put("due", item.dueDate()?.getTimeMillis() ?: JSONObject.NULL)
            .put("oneShot", item.removeWhenComplete()).put("completed", item.isComplete())
            .put("showCompleted", item.showComplete()).put("children", children)
        item.storedCompletionIds()?.let { json.put("completionIds", JSONArray(it)) }
        return json
    }

    /** Read the item records and install their links, validating the graph first. Return the items by ID. */
    private fun decodeItems(json: JSONObject): Map<String, Item> {
        val root = Wire.id(json.getString("root"))
        val items = LinkedHashMap<String, Item>()
        val outgoing = LinkedHashMap<String, Map<String, String>>()
        val linkIds = HashSet<String>()
        val rows = json.getJSONArray("items")
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val id = Wire.id(row.getString("id"))
            val item = Item.sharedItem(id)
            item.setName(row.getString("name"))
            item.setNote(row.getString("note"))
            item.setDueDate(if (row.isNull("due")) null else MilliDate(row.getLong("due")))
            item.setRemoveOnFulfill(row.getBoolean("oneShot"))
            item.setShowComplete(row.getBoolean("showCompleted"))
            val completionIds = if (row.has("completionIds")) Wire.ids(row.getJSONArray("completionIds")) else null
            val completed = row.getBoolean("completed")
            if (completionIds != null && completed == completionIds.isEmpty()) {
                throw JSONException("Inconsistent completion state.")
            }
            item.restoreCompletion(completed, completionIds)
            if (items.put(id, item) != null) throw JSONException("Duplicate item.")

            val links = LinkedHashMap<String, String>()
            val edges = row.getJSONArray("children")
            for (j in 0 until edges.length()) {
                val edge = edges.getJSONObject(j)
                val link = Wire.id(edge.getString("id"))
                links[link] = Wire.id(edge.getString("itemId"))
                if (!linkIds.add(link)) throw JSONException("Duplicate link ID.")
            }
            outgoing[id] = links
        }
        if (!items.containsKey(root)) throw JSONException("Missing root item.")
        Wire.validateGraph(root, outgoing, true)
        for ((parentId, links) in outgoing) {
            val parent = items[parentId]!!
            for ((link, child) in links) parent.addSharedKid(items[child]!!, link)
        }
        return items
    }

    private fun sharing(sharing: Sharing): JSONObject {
        val subscriptions = JSONArray()
        for (subscription in sharing.subscriptions()) {
            val versions = JSONObject()
            for ((item, version) in subscription.versions) versions.put(item, version)
            val confirmed = subscription.confirmed
            subscriptions.put(
                JSONObject().put("url", subscription.url)
                    .put("items", JSONArray(subscription.items.keys))
                    .put("versions", versions)
                    .put("cursor", subscription.cursor ?: JSONObject.NULL)
                    .put("confirmed", if (confirmed == null) JSONObject.NULL else Wire.records(confirmed, confirmed.items.values))
                    .put("pending", Wire.actions(subscription.pending))
                    .put("drafts", Wire.actions(subscription.drafts))
                    .put("refreshRequired", subscription.refreshRequired),
            )
        }
        return JSONObject().put("home", sharing.confirmedHome() ?: JSONObject.NULL)
            .put("outbox", JSONArray(sharing.outbox())).put("subscriptions", subscriptions)
    }

    /** Decode sharing state whose subscriptions refer to [items], the decoded items by ID. */
    private fun decodeSharing(json: JSONObject, items: Map<String, Item>): Sharing {
        val subscriptions = ArrayList<Subscription>()
        val urls = HashSet<String>()
        val opIds = HashSet<String>()
        val rows = json.getJSONArray("subscriptions")
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val url = row.getString("url")
            if (!urls.add(url)) throw JSONException("Duplicate subscription.")
            val known = LinkedHashMap<String, Item>()
            val ids = row.getJSONArray("items")
            for (j in 0 until ids.length()) {
                val id = Wire.id(ids.getString(j))
                known[id] = items[id] ?: throw JSONException("Missing subscribed item.")
            }
            val subscription = Subscription(url, known)
            val versions = row.getJSONObject("versions")
            for (item in versions.keySet().sorted()) subscription.versions[Wire.id(item)] = Wire.id(versions.getString(item))
            subscription.cursor = if (row.isNull("cursor")) null else row.getString("cursor")
            subscription.confirmed = if (row.isNull("confirmed")) null else Wire.storedGraph(row.getJSONObject("confirmed"))
            val pending = row.getJSONArray("pending")
            for (j in 0 until pending.length()) {
                val action = Wire.action(pending.getJSONObject(j))
                if (!opIds.add(action.opId())) throw JSONException("Duplicate pending action.")
                subscription.pending.add(action)
            }
            val drafts = row.getJSONArray("drafts")
            for (j in 0 until drafts.length()) {
                subscription.drafts.add(Wire.action(drafts.getJSONObject(j)) as? SyncEdit ?: throw JSONException("Invalid draft."))
            }
            subscription.refreshRequired = row.getBoolean("refreshRequired")
            subscriptions.add(subscription)
        }
        val outbox = Wire.ids(json.getJSONArray("outbox"))
        if (HashSet(outbox) != opIds) throw JSONException("The outbox does not match the pending actions.")
        return Sharing().also { it.restore(if (json.isNull("home")) null else json.getString("home"), outbox, subscriptions) }
    }
}
