package edu.cornell.cs.multilist.model

import edu.cornell.cs.multilist.model.Sharing.Subscription
import edu.cornell.cs.multilist.sharing.JsonFormatException
import edu.cornell.cs.multilist.sharing.WireJson
import edu.cornell.cs.multilist.sharing.arr
import edu.cornell.cs.multilist.sharing.asObject
import edu.cornell.cs.multilist.sharing.asString
import edu.cornell.cs.multilist.sharing.bool
import edu.cornell.cs.multilist.sharing.isNull
import edu.cornell.cs.multilist.sharing.long
import edu.cornell.cs.multilist.sharing.obj
import edu.cornell.cs.multilist.sharing.optBool
import edu.cornell.cs.multilist.sharing.put
import edu.cornell.cs.multilist.sharing.str
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The JSON format for saved device state and exported checklists. A document is one of two kinds:
 * a model, which is the device's saved state or a full backup, or a checklist exported from
 * inside one. Both hold a root and a flat list of item records, each with its child links. A model
 * can also hold the device's sharing state, whose confirmed snapshots and pending actions are in
 * the formats of [WireJson]. Decoding methods throw JsonFormatException if the JSON does not have
 * the required form.
 */
object StorageJson {
    /** The format version this code writes. */
    const val VERSION = 1

    private const val FORMAT = "multilist"

    /** Encode [model], including its sharing state. */
    fun model(model: Model): JsonObject {
        val sharing = model.sharingIfPresent()
        val extra = ArrayList<Item>()
        if (sharing != null) for (subscription in sharing.subscriptions()) extra.addAll(subscription.items.values)
        return document("model", model.root, extra, sharing?.let { sharing(it) })
    }

    /** Encode [checklist] and its descendants as an exported checklist. */
    fun checklist(checklist: Item): JsonObject = document("checklist", checklist, emptyList(), null)

    /** Return whether [json] is a model document, rather than a checklist. */
    fun isModel(json: JsonObject): Boolean {
        checkHeader(json)
        return json.str("kind") == "model"
    }

    /** Decode a model document, including its sharing state. */
    fun model(json: JsonObject): Model {
        if (!isModel(json)) throw JsonFormatException("Expected a model.")
        val ids = FileIds()
        val items = decodeItems(json, ids)
        val model = Model(items[ids.of(json.str("root"))]!!)
        if (json.containsKey("sharing")) model.restoreSharing(decodeSharing(json.obj("sharing"), items, ids))
        return model
    }

    /** Decode a checklist document, returning its root. */
    fun checklist(json: JsonObject): Item {
        if (isModel(json)) throw JsonFormatException("Expected a list.")
        if (json.containsKey("sharing")) throw JsonFormatException("An exported list has no sharing state.")
        val ids = FileIds()
        return decodeItems(json, ids)[ids.of(json.str("root"))]!!
    }

    /**
     * The IDs of one document. A canonical UUID is that ID; any other string stands for a new
     * random ID, the same one wherever the string appears in the document.
     */
    private class FileIds {
        private val assigned = HashMap<String, Id>()

        /** Return the ID that [text] stands for. */
        fun of(text: String): Id = Id.parseOrNull(text) ?: assigned.getOrPut(text) { randomId() }
    }

    private fun checkHeader(json: JsonObject) {
        val format = json["format"]
        if (format !is JsonPrimitive || !format.isString || format.content != FORMAT) {
            throw JsonFormatException("Not a MultiList document.")
        }
        val version = json.long("version")
        if (version > VERSION) throw JsonFormatException("This document uses a newer format, version $version.")
        if (version < 1) throw JsonFormatException("Invalid format version.")
        val kind = json.str("kind")
        if (kind != "model" && kind != "checklist") throw JsonFormatException("Unknown document kind.")
    }

    /**
     * Encode the items reachable from [root] or from any of [extra], in breadth-first display order
     * from [root] and then from each of [extra]. Throws IllegalStateException if two of the items
     * have the same ID.
     */
    private fun document(kind: String, root: Item, extra: Collection<Item>, sharing: JsonObject?): JsonObject {
        val order = ArrayList<Item>()
        val seen = HashSet<Item>()
        val pending = ArrayDeque<Item>()
        pending.add(root)
        pending.addAll(extra)
        while (!pending.isEmpty()) {
            val item = pending.removeFirst()
            if (!seen.add(item)) continue
            order.add(item)
            pending.addAll(item.orderedKids())
        }
        val byId = HashMap<Id, Item>()
        for (item in order) {
            val other = byId.put(item.id(), item)
            check(other == null) { "Two items have the ID ${item.id()}." }
        }
        return buildJsonObject {
            put("format", FORMAT)
            put("version", VERSION)
            put("kind", kind)
            put("root", root.id())
            put("items", buildJsonArray { for (item in order) add(item(item)) })
            if (sharing != null) put("sharing", sharing)
        }
    }

    private fun item(item: Item): JsonObject = buildJsonObject {
        put("id", item.id())
        put("name", item.name())
        put("note", item.note())
        put("due", item.dueDate()?.getTimeMillis())
        put("oneShot", item.removeWhenComplete())
        if (item.isAnnotation()) put("annotation", true)
        put("completed", item.isComplete())
        put("showCompleted", item.showComplete())
        item.sortOrder()?.let { put("sort", if (it == SortOrder.ALPHABETIC) "name" else "date") }
        if (item.showsSubitems()) put("showSubitems", true)
        put("children", WireJson.links(item))
        item.storedCompletionIds()?.let { put("completionIds", WireJson.strings(it)) }
    }

    /**
     * Read the item records and install their links, validating the graph first, converting the
     * item and link IDs of the document with [ids]. Return the items by ID. An item record may
     * leave out its ID, which is then its name, and its note (empty), due date (none), oneShot
     * (false), annotation (false), showCompleted (true), children (none), and completed: then an
     * item is complete if it has children that are not annotations and all of those are, as when
     * written by another program. A link may leave out its ID, and then gets a new one.
     */
    private fun decodeItems(json: JsonObject, ids: FileIds): Map<Id, Item> {
        val root = ids.of(json.str("root"))
        val items = LinkedHashMap<Id, Item>()
        val outgoing = LinkedHashMap<Id, Map<Id, Id>>()
        val linkIds = HashSet<Id>()
        val unstated = ArrayList<Item>()
        for (element in json.arr("items")) {
            val row = element.asObject()
            val name = row.str("name")
            val text = if (row.containsKey("id")) row.str("id") else name
            val id = ids.of(text)
            val item = Item.sharedItem(id)
            item.setName(name)
            item.setNote(if (row.containsKey("note")) row.str("note") else "")
            item.setDueDate(if (row.isNull("due")) null else MilliDate(row.long("due")))
            item.setRemoveOnFulfill(row.optBool("oneShot"))
            item.setAnnotation(row.optBool("annotation"))
            item.setShowComplete(!row.containsKey("showCompleted") || row.bool("showCompleted"))
            item.showSubitems = row.optBool("showSubitems")
            if (row.containsKey("sort")) {
                item.setSortOrder(
                    when (row.str("sort")) {
                        "name" -> SortOrder.ALPHABETIC
                        "date" -> SortOrder.DUE_DATE
                        else -> throw JsonFormatException("Unknown sort order.")
                    },
                )
            }
            val completionIds = if (row.containsKey("completionIds")) WireJson.ids(row.arr("completionIds")) else null
            if (row.containsKey("completed")) {
                val completed = row.bool("completed")
                if (completionIds != null && completed == completionIds.isEmpty()) {
                    throw JsonFormatException("Inconsistent completion state.")
                }
                item.restoreCompletion(completed, completionIds)
            } else if (completionIds != null) {
                item.restoreCompletion(completionIds.isNotEmpty(), completionIds)
            } else {
                unstated.add(item)
            }
            if (items.put(id, item) != null) throw JsonFormatException("Two items have the ID \"$text\".")
            outgoing[id] = if (row.containsKey("children")) WireJson.readLinks(row, linkIds, ids::of, ::randomId) else emptyMap()
        }
        if (!items.containsKey(root)) throw JsonFormatException("Missing root item.")
        WireJson.validateGraph(root, outgoing, true)
        for ((parentId, links) in outgoing) {
            val parent = items[parentId]!!
            for ((link, child) in links) parent.addSharedKid(items[child]!!, link)
        }
        val decided = HashSet<Item>()
        val unstatedSet = unstated.toSet()
        for (item in unstated) deriveCompletion(item, unstatedSet, decided)
        return items
    }

    /**
     * Set the completion of [item], one of [unstated], whose records did not say whether they are
     * complete: complete if it has children that are not annotations and all of those are complete,
     * deriving theirs first if they are also unstated. [decided] holds the unstated items already set, and gains [item]. The graph
     * must be acyclic.
     */
    private fun deriveCompletion(item: Item, unstated: Set<Item>, decided: MutableSet<Item>) {
        if (!decided.add(item)) return
        for (child in item.orderedKids()) if (child in unstated) deriveCompletion(child, unstated, decided)
        item.restoreCompletion(item.hasTasks() && item.childrenComplete(), null)
    }

    private fun sharing(sharing: Sharing): JsonObject = buildJsonObject {
        put("home", sharing.confirmedHome())
        sharing.folder?.let { folder ->
            put(
                "shared",
                buildJsonObject {
                    put("item", folder.item.id())
                    put("origin", folder.origin)
                    put("claim", folder.claim)
                    put("remove", WireJson.strings(folder.removals))
                    put("add", WireJson.strings(folder.additions))
                },
            )
        }
        put("outbox", WireJson.strings(sharing.outbox()))
        put(
            "subscriptions",
            buildJsonArray {
                for (subscription in sharing.subscriptions()) {
                    val confirmed = subscription.confirmed
                    add(
                        buildJsonObject {
                            put("url", subscription.url)
                            put("items", WireJson.strings(subscription.items.keys))
                            put("versions", buildJsonObject { for ((item, version) in subscription.versions) put(item.toString(), version) })
                            put("cursor", subscription.cursor)
                            put("confirmed", if (confirmed == null) JsonNull else WireJson.records(confirmed, confirmed.items.values))
                            put("pending", WireJson.actions(subscription.pending))
                            put("drafts", WireJson.actions(subscription.drafts))
                            put("refreshRequired", subscription.refreshRequired)
                        },
                    )
                }
            },
        )
    }

    /** Decode sharing state whose subscriptions refer to [items], the decoded items by ID, with item IDs converted by [ids]. */
    private fun decodeSharing(json: JsonObject, items: Map<Id, Item>, ids: FileIds): Sharing {
        val subscriptions = ArrayList<Subscription>()
        val urls = HashSet<String>()
        val opIds = HashSet<Id>()
        for (element in json.arr("subscriptions")) {
            val row = element.asObject()
            val url = row.str("url")
            if (!urls.add(url)) throw JsonFormatException("Duplicate subscription.")
            val known = LinkedHashMap<Id, Item>()
            for (id in row.arr("items")) {
                val itemId = ids.of(id.asString())
                known[itemId] = items[itemId] ?: throw JsonFormatException("Missing subscribed item.")
            }
            val subscription = Subscription(url, known)
            for ((item, version) in row.obj("versions")) subscription.versions[ids.of(item)] = WireJson.id(version.asString())
            subscription.cursor = optionalString(row, "cursor")
            subscription.confirmed = if (row.isNull("confirmed")) null else WireJson.storedGraph(row.obj("confirmed"))
            for (action in row.arr("pending")) {
                val pending = WireJson.action(action.asObject())
                if (!opIds.add(pending.opId())) throw JsonFormatException("Duplicate pending action.")
                subscription.pending.add(pending)
            }
            for (draft in row.arr("drafts")) {
                subscription.drafts.add(WireJson.action(draft.asObject()) as? SyncEdit ?: throw JsonFormatException("Invalid draft."))
            }
            subscription.refreshRequired = row.bool("refreshRequired")
            subscriptions.add(subscription)
        }
        val outbox = WireJson.ids(json.arr("outbox"))
        if (HashSet(outbox) != opIds) throw JsonFormatException("The outbox does not match the pending actions.")
        val sharing = Sharing().also { it.restore(optionalString(json, "home"), outbox, subscriptions) }
        // State saved before Shared has none.
        if (json.containsKey("shared")) {
            val row = json.obj("shared")
            val item = items[ids.of(row.str("item"))] ?: throw JsonFormatException("Missing Shared item.")
            sharing.folder = Sharing.SharedFolder(item, row.str("origin")).also {
                it.claim = row.bool("claim")
                it.removals.addAll(WireJson.ids(row.arr("remove")))
                // State saved before lists could be added to Shared has none.
                if (row.containsKey("add")) it.additions.addAll(WireJson.ids(row.arr("add")))
            }
        }
        return sharing
    }

    /** Return the field [key], which must be present and a string or null. */
    private fun optionalString(json: JsonObject, key: String): String? {
        val value: JsonElement = json[key] ?: throw JsonFormatException("Missing field $key.")
        return if (value is JsonNull) null else value.asString()
    }
}
