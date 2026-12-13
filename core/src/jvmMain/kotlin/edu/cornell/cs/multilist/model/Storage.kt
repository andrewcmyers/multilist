package edu.cornell.cs.multilist.model

import edu.cornell.cs.multilist.sharing.JsonFormatException
import edu.cornell.cs.multilist.sharing.decoding
import edu.cornell.cs.multilist.sharing.toKotlin
import edu.cornell.cs.multilist.sharing.toOrg
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.json.JSONException
import org.json.JSONObject

/**
 * The Java interface to [StorageJson], the JSON format for saved device state and exported
 * checklists, with JSON as text or as org.json values. Text keeps the order of object fields, which
 * org.json does not on every platform. Decoding methods throw JSONException if the JSON does not
 * have the required form.
 */
object Storage {
    /** The format version this code writes. */
    const val VERSION = StorageJson.VERSION

    /** Encode [model], including its sharing state, as JSON text. */
    @JvmStatic
    fun modelText(model: Model): String = StorageJson.model(model).toString()

    /** Encode [checklist] and its descendants as the indented JSON text of an exported checklist. */
    @JvmStatic
    fun checklistText(checklist: Item): String = pretty.encodeToString(JsonElement.serializer(), StorageJson.checklist(checklist))

    /** Encode [model] as the indented JSON text of a full backup. */
    @JvmStatic
    fun backupText(model: Model): String = pretty.encodeToString(JsonElement.serializer(), StorageJson.model(model))

    /** Decode the JSON text of a model document. */
    @JvmStatic
    @Throws(JSONException::class)
    fun model(text: String): Model = decoding { StorageJson.model(parse(text)) }

    /** Decode the JSON text of a document: a Model, or for an exported checklist, its root Item. */
    @JvmStatic
    @Throws(JSONException::class)
    fun document(text: String): Any = decoding {
        val json = parse(text)
        if (StorageJson.isModel(json)) StorageJson.model(json) else StorageJson.checklist(json)
    }

    private val pretty = Json { prettyPrint = true }

    private fun parse(text: String): JsonObject =
        Json.parseToJsonElement(text) as? JsonObject ?: throw JsonFormatException("Expected a JSON object.")

    /** Encode [model], including its sharing state. */
    @JvmStatic
    @Throws(JSONException::class)
    fun model(model: Model): JSONObject = StorageJson.model(model).toOrg()

    /** Encode [checklist] and its descendants as an exported checklist. */
    @JvmStatic
    @Throws(JSONException::class)
    fun checklist(checklist: Item): JSONObject = StorageJson.checklist(checklist).toOrg()

    /** Return whether [json] is a model document, rather than a checklist. */
    @JvmStatic
    @Throws(JSONException::class)
    fun isModel(json: JSONObject): Boolean = decoding { StorageJson.isModel(json.toKotlin()) }

    /** Decode a model document, including its sharing state. */
    @JvmStatic
    @Throws(JSONException::class)
    fun model(json: JSONObject): Model = decoding { StorageJson.model(json.toKotlin()) }

    /** Decode a checklist document, returning its root. */
    @JvmStatic
    @Throws(JSONException::class)
    fun checklist(json: JSONObject): Item = decoding { StorageJson.checklist(json.toKotlin()) }
}
