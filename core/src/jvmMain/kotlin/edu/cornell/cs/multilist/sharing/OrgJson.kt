package edu.cornell.cs.multilist.sharing

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

// Conversions between org.json values, which the server and the Android app use, and the
// kotlinx.serialization values of the common code. They go through JSON text, which is simple
// and keeps the two libraries' number and string handling from mixing.

internal fun JSONObject.toKotlin(): JsonObject = Json.parseToJsonElement(toString()).jsonObject

internal fun JsonObject.toOrg(): JSONObject = JSONObject(toString())

internal fun JsonArray.toOrg(): JSONArray = JSONArray(toString())

/** Run [decode], reporting a JSON value without the required form as a JSONException. */
@Throws(JSONException::class)
internal inline fun <T> decoding(decode: () -> T): T {
    try {
        return decode()
    } catch (e: JsonFormatException) {
        throw JSONException(e.message)
    } catch (e: kotlinx.serialization.SerializationException) {
        throw JSONException(e.message)
    }
}
