package edu.cornell.cs.multilist.sharing

import edu.cornell.cs.multilist.model.Sharing.Action
import edu.cornell.cs.multilist.model.Sharing.Snapshot
import edu.cornell.cs.multilist.model.isCanonicalId
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A sharing request that failed, with a message for the user. */
open class SharingException(message: String) : Exception(message)

/** The server says an established checklist no longer exists. */
class ChecklistUnavailable : SharingException("This shared list is unavailable.")

/**
 * An HTTP request to a checklist server. The request asks for a JSON response. A [body], if
 * present, is JSON in UTF-8, and an [authorization], if present, is sent as a bearer token.
 */
class HttpRequest(
    @JvmField val method: String,
    @JvmField val url: String,
    @JvmField val authorization: String?,
    @JvmField val body: String?,
)

/**
 * The requests that a client sends to a checklist server and the interpretation of the server's
 * responses. Sending the requests is up to the caller. Methods that read a response take its HTTP
 * status and its body, which must have been read within [MAX_RESPONSE] bytes ([MAX_ERROR_RESPONSE]
 * for a status other than 2xx). They throw ChecklistUnavailable if the server no longer has the
 * checklist and SharingException for any other failure.
 */
object SharingProtocol {
    /** The path under which a server's checklists are published. */
    const val ROOT_PATH = "/multilist/"

    /** The largest successful response body a client reads, in bytes: above a server's largest list. */
    const val MAX_RESPONSE = 32 * 1024 * 1024

    /** The largest error response body a client reads, in bytes. */
    const val MAX_ERROR_RESPONSE = 2048

    /** Validate the server address [input] and return its canonical origin. */
    @JvmStatic
    @Throws(SharingException::class)
    fun origin(input: String): String {
        val address = Address.parse(input)
        val path = address.path
        if (path != null && path.isNotEmpty() && path != "/") {
            throw SharingException("Enter a server address, without an item link.")
        }
        return address.origin()
    }

    /** Validate the share link [input] and return the origin of the server that owns it. */
    @JvmStatic
    @Throws(SharingException::class)
    fun originOfLink(input: String): String {
        val address = Address.parse(input)
        val path = address.path
        if (path == null || !path.startsWith(ROOT_PATH) || !isCanonicalId(path.substring(ROOT_PATH.length))) {
            throw SharingException("Enter a MultiList share link.")
        }
        return address.origin()
    }

    /** Validate the share link [input] and return it in canonical form. */
    @JvmStatic
    @Throws(SharingException::class)
    fun canonicalLink(input: String): String {
        val trimmed = input.trim()
        return link(originOfLink(trimmed), trimmed.substring(trimmed.lastIndexOf('/') + 1))
    }

    /** Return the share link of the item [id] on the server with the canonical origin [origin]. */
    @JvmStatic
    fun link(origin: String, id: String): String = origin + ROOT_PATH + id

    /** Return a request that publishes [graph] at [link] with the publishing key [key]. */
    @JvmStatic
    fun publish(link: String, key: String?, graph: Snapshot): HttpRequest =
        HttpRequest("PUT", link, key, WireJson.snapshot(graph).toString())

    /** Return a request that gives an already-shared item its own link, [link], with the publishing key [key]. */
    @JvmStatic
    fun publishExisting(link: String, key: String?): HttpRequest = HttpRequest("PUT", link, key, "{}")

    /** Return a request that fetches the checklist published at [link]. */
    @JvmStatic
    fun fetch(link: String): HttpRequest = HttpRequest("GET", link, null, null)

    /**
     * Return a request that submits [operations] to the checklist published at [link] and downloads
     * its current state, as a delta since [cursor] if that is not null. [key], if not null, is the
     * publishing key.
     */
    @JvmStatic
    @JvmOverloads
    fun sync(link: String, operations: List<Action>, key: String?, cursor: String? = null): HttpRequest {
        val body = buildJsonObject {
            put("operations", WireJson.actions(operations))
            if (cursor != null) put("cursor", cursor)
        }
        return HttpRequest("POST", "$link/sync", key, body.toString())
    }

    /** Return the checklist in the response to a publish or fetch request. */
    @JvmStatic
    @Throws(SharingException::class)
    fun snapshot(status: Int, body: String): Snapshot = parsing { WireJson.snapshot(response(status, body)) }

    /** Return the JSON object in a successful response. */
    @JvmStatic
    @Throws(SharingException::class)
    fun response(status: Int, body: String): JsonObject {
        when {
            status == 401 || status == 403 -> throw SharingException("The server did not authorize this action.")
            status == 404 || status == 410 -> throw ChecklistUnavailable()
            status == 409 -> throw SharingException(serverMessage(body, "The server's copy of this list has changed. Sync and try again."))
            status == 413 -> throw SharingException(serverMessage(body, "The request exceeds the server's size limits."))
            status == 429 -> throw SharingException("The server is busy. Try syncing again shortly.")
            status < 200 || status >= 300 -> throw SharingException("The server rejected the request ($status).")
        }
        return parsing {
            Json.parseToJsonElement(body) as? JsonObject ?: throw JsonFormatException("Expected a JSON object.")
        }
    }

    /** Return the explanation the server gave in the error response [body], or [fallback] if it gave none. */
    private fun serverMessage(body: String, fallback: String): String {
        return try {
            val message = (Json.parseToJsonElement(body) as? JsonObject)?.get("message")
            if (message is JsonPrimitive && message.isString) message.content else fallback
        } catch (e: kotlinx.serialization.SerializationException) {
            // Older servers and HTTP proxies may return a different error format.
            fallback
        }
    }

    /** Run [read], reporting a malformed response as a SharingException. */
    private inline fun <T> parsing(read: () -> T): T {
        try {
            return read()
        } catch (e: JsonFormatException) {
            throw SharingException("The server sent an invalid response.")
        } catch (e: kotlinx.serialization.SerializationException) {
            throw SharingException("The server sent an invalid response.")
        }
    }

    /**
     * A URI reference split into its parts. [path] is null for a URI with a scheme whose remaining
     * part does not start with "/", such as "mailto:someone".
     */
    private class Address(
        val scheme: String?,
        val authority: String?,
        val path: String?,
        val query: String?,
        val fragment: String?,
    ) {
        /** Return the canonical origin of the server this address names, requiring HTTPS except for this device. */
        fun origin(): String {
            val server = authority?.let { Companion.server.matchEntire(it) }
            val digits = server?.groupValues?.get(2) ?: ""
            val port = if (digits.isEmpty()) -1 else digits.toIntOrNull() ?: 0
            if (server == null || query != null || fragment != null || port == 0 || port > 65535) {
                throw SharingException("Enter an HTTPS server address.")
            }
            val host = server.groupValues[1].lowercase()
            val https = scheme.equals("https", ignoreCase = true)
            val local = scheme.equals("http", ignoreCase = true) &&
                (host == "10.0.2.2" || host == "127.0.0.1" || host == "localhost")
            if (!https && !local) throw SharingException("Use HTTPS for a remote sharing server.")
            val defaultPort = if (https) 443 else 80
            return (if (https) "https://" else "http://") + host + if (port == -1 || port == defaultPort) "" else ":$port"
        }

        companion object {
            /** The parts of any URI reference (RFC 3986, appendix B). */
            private val reference = Regex("(([^:/?#]+):)?(//([^/?#]*))?([^?#]*)(\\?([^#]*))?(#(.*))?")
            private val scheme = Regex("[A-Za-z][A-Za-z0-9+.-]*")
            private val characters = Regex("[A-Za-z0-9\\-._~:/?#\\[\\]@!$&'()*+,;=%]*")

            /** A host name, IPv4 address, or bracketed IPv6 address, and an optional port, with no user name. */
            val server = Regex(
                "(\\[[0-9A-Fa-f:.]+\\]|[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?)*\\.?)(?::([0-9]*))?",
            )

            /** Parse [input], ignoring surrounding white space, as a URI reference. */
            fun parse(input: String): Address {
                val text = input.trim()
                val parts = reference.matchEntire(text)!!.groups
                val schemeName = parts[2]?.value
                val authority = parts[4]?.value
                val rest = parts[5]!!.value
                val invalid = !characters.matches(text) || (schemeName != null && !scheme.matches(schemeName)) ||
                    (schemeName != null && authority == null && rest.isEmpty()) ||
                    (authority != null && authority.isEmpty() && rest.isEmpty() && schemeName != null)
                if (invalid) throw SharingException("Enter a valid MultiList address.")
                val opaque = schemeName != null && authority == null && !rest.startsWith("/")
                return Address(schemeName, authority, if (opaque) null else rest, parts[7]?.value, parts[9]?.value)
            }
        }
    }
}
