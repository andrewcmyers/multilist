package edu.cornell.cs.multilist.sharing

import edu.cornell.cs.multilist.model.Item
import edu.cornell.cs.multilist.model.Sharing.Action
import edu.cornell.cs.multilist.model.Sharing.Checkoff
import edu.cornell.cs.multilist.model.Sharing.Snapshot
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * The org.json interface to [WireJson], the JSON encoding for published snapshots and pending
 * actions. Decoding methods throw JSONException if the JSON does not have the required form.
 */
object Wire {
    /** Return the size in UTF-8 of [text] as a quoted JSON string. */
    @JvmStatic
    fun textBytes(text: String): Int = WireJson.textBytes(text)

    /** Return [id] if it is a UUID in canonical form, and otherwise throw JSONException. */
    @JvmStatic
    @Throws(JSONException::class)
    fun id(id: String): String = decoding { WireJson.id(id) }

    /** Encode the graph under a published root. */
    @JvmStatic
    @Throws(JSONException::class)
    fun snapshot(snapshot: Snapshot): JSONObject = WireJson.snapshot(snapshot).toOrg()

    /** Encode the records of [items] from [snapshot], with its retirement notices, for a rooted download. */
    @JvmStatic
    @Throws(JSONException::class)
    fun records(snapshot: Snapshot, items: Iterable<Item>): JSONObject = WireJson.records(snapshot, items).toOrg()

    /** Encode the server's stored graph, including detached items. */
    @JvmStatic
    @Throws(JSONException::class)
    fun storedGraph(graph: Snapshot): JSONObject = WireJson.storedGraph(graph).toOrg()

    /** Decode a rooted graph and reconstruct parent links from its validated child links. */
    @JvmStatic
    @Throws(JSONException::class)
    fun snapshot(json: JSONObject): Snapshot = decoding { WireJson.snapshot(json.toKotlin()) }

    /**
     * Decode the sync download [reply], which holds either a full snapshot or a delta relative to
     * [baseline], the confirmed snapshot the request was made from.
     */
    @JvmStatic
    @Throws(JSONException::class)
    fun download(reply: JSONObject, baseline: Snapshot?): Snapshot = decoding { WireJson.download(reply.toKotlin(), baseline) }

    /** Decode the server's stored graph, which can include detached items. */
    @JvmStatic
    @Throws(JSONException::class)
    fun storedGraph(json: JSONObject): Snapshot = decoding { WireJson.storedGraph(json.toKotlin()) }

    /** Encode every item of [store], with no root, as a server stores them. */
    @JvmStatic
    @Throws(JSONException::class)
    fun itemStore(store: WireJson.ItemStore): JSONObject = WireJson.itemStore(store).toOrg()

    /** Decode a store encoded by [itemStore]. */
    @JvmStatic
    @Throws(JSONException::class)
    fun itemStore(json: JSONObject): WireJson.ItemStore = decoding { WireJson.itemStore(json.toKotlin()) }

    /** Encode an ordered batch of actions with their original operation IDs. */
    @JvmStatic
    @Throws(JSONException::class)
    fun actions(operations: List<Action>): JSONArray = WireJson.actions(operations).toOrg()

    /** Encode one action with its original operation ID. */
    @JvmStatic
    @Throws(JSONException::class)
    fun operation(action: Action): JSONObject = WireJson.operation(action).toOrg()

    /** Decode a check-off or reopen action. */
    @JvmStatic
    @Throws(JSONException::class)
    fun checkoff(json: JSONObject): Checkoff = decoding { WireJson.checkoff(json.toKotlin()) }

    /** Decode one supported action, rejecting fields outside its kind. */
    @JvmStatic
    @Throws(JSONException::class)
    fun action(json: JSONObject): Action = decoding { WireJson.action(json.toKotlin()) }
}
