package edu.cornell.cs.multilist.sharing

import edu.cornell.cs.multilist.model.Id
import edu.cornell.cs.multilist.model.Sharing.Action
import edu.cornell.cs.multilist.model.Sharing.Snapshot
import edu.cornell.cs.multilist.model.isCanonicalId
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A sharing request that failed, with a message for the user. */
open class SharingException(message: String) : Exception(message)

/** The server says an established checklist no longer exists. */
class ChecklistUnavailable : SharingException("This shared list is unavailable.")

/** The server did not accept the request's session: the user must sign in again. */
class NotSignedIn(message: String) : SharingException(message)

/** A user's account on a server: their email address, and their quota and the space they use, in bytes. */
class Account(
    @JvmField val email: String,
    @JvmField val quota: Long,
    @JvmField val used: Long,
)

/** A pairing code, which signs another device in to an account once, within [minutes]. */
class Pairing(
    @JvmField val code: String,
    @JvmField val minutes: Int,
)

/** A session on a server: the [token] to send as a bearer token, and the [account] it belongs to. */
class Session(
    @JvmField val token: String,
    @JvmField val account: Account,
)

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

    /** The path of a server's accounts, which is never an item's. */
    const val ACCOUNT_PATH = ROOT_PATH + "account"

    /** The path of a server's web app, where people sign up. */
    const val APP_PATH = ROOT_PATH + "app/"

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
        return link(originOfLink(trimmed), Id.parse(trimmed.substring(trimmed.lastIndexOf('/') + 1)))
    }

    /** Return the share link of the item [id] on the server with the canonical origin [origin]. */
    @JvmStatic
    fun link(origin: String, id: Id): String = origin + ROOT_PATH + id

    /** Return a request that publishes [graph] at [link] in the session [token]. */
    @JvmStatic
    fun publish(link: String, token: String?, graph: Snapshot): HttpRequest =
        HttpRequest("PUT", link, token, WireJson.snapshot(graph).toString())

    /** Return a request that gives an already-shared item its own link, [link], in the session [token]. */
    @JvmStatic
    fun publishExisting(link: String, token: String?): HttpRequest = HttpRequest("PUT", link, token, "{}")

    /** Return the address of the web page where people sign up for an account on the server at [origin]. */
    @JvmStatic
    fun signUpPage(origin: String): String = origin + APP_PATH + "#signup"

    /**
     * Return a request that starts signing up for an account on the server at [origin], to be
     * finished with [confirm] and the code that [confirmationCode] reads from the response.
     */
    @JvmStatic
    fun signUp(origin: String, email: String, password: String): HttpRequest = accountRequest(origin, "/signup",
        buildJsonObject {
            put("email", email)
            put("password", password)
        })

    /** Return a request that confirms the sign-up for [email] on the server at [origin] with [code], and signs in. */
    @JvmStatic
    fun confirm(origin: String, email: String, code: String): HttpRequest = accountRequest(origin, "/verify",
        buildJsonObject {
            put("email", email)
            put("code", code)
        })

    /** Return a request that signs in to the server at [origin]. */
    @JvmStatic
    fun signIn(origin: String, email: String, password: String): HttpRequest = accountRequest(origin, "/signin",
        buildJsonObject {
            put("email", email)
            put("password", password)
        })

    /**
     * Return a request that asks the server at [origin] to email a password reset code to [email],
     * for [resetPassword]. [acknowledged] reads the response.
     */
    @JvmStatic
    fun forgotPassword(origin: String, email: String): HttpRequest = accountRequest(origin, "/forgot",
        buildJsonObject { put("email", email) })

    /**
     * Return a request that sets the password of the account of [email] on the server at [origin]
     * to [password] with the reset [code] that the server emailed, which signs out every session
     * of the account and signs in. [session] reads the response.
     */
    @JvmStatic
    fun resetPassword(origin: String, email: String, code: String, password: String): HttpRequest =
        accountRequest(origin, "/reset", buildJsonObject {
            put("email", email)
            put("code", code)
            put("password", password)
        })

    /**
     * Return a request that changes the password of the account of the session [token] on the
     * server at [origin] from [current] to [password]. [acknowledged] reads the response.
     */
    @JvmStatic
    fun changePassword(origin: String, token: String, current: String, password: String): HttpRequest =
        HttpRequest("POST", origin + ACCOUNT_PATH + "/password", token, buildJsonObject {
            put("password", current)
            put("newPassword", password)
        }.toString())

    /**
     * Check the response to a request that returns nothing when it succeeds. Throws NotSignedIn
     * if the session has ended, and SharingException with the server's explanation if it failed.
     */
    @JvmStatic
    @Throws(SharingException::class)
    fun acknowledged(status: Int, body: String) {
        parsing { accountResponse(status, body) }
    }

    /** Return a request that ends the session [token] on the server at [origin]. */
    @JvmStatic
    fun signOut(origin: String, token: String): HttpRequest =
        HttpRequest("POST", origin + ACCOUNT_PATH + "/signout", token, "{}")

    /** Return a request for a pairing code for the account of the session [token] on the server at [origin]. */
    @JvmStatic
    fun pair(origin: String, token: String): HttpRequest =
        HttpRequest("POST", origin + ACCOUNT_PATH + "/pair", token, "{}")

    /** Return a request that signs in to the server at [origin] with the pairing [code] that another device got. */
    @JvmStatic
    fun redeem(origin: String, code: String): HttpRequest = accountRequest(origin, "/redeem",
        buildJsonObject { put("code", code) })

    /** Return the pairing code in the response to a request for one. */
    @JvmStatic
    @Throws(SharingException::class)
    fun pairing(status: Int, body: String): Pairing = parsing {
        val response = accountResponse(status, body)
        Pairing(response.str("code"), response.long("minutes").toInt())
    }

    /** Return a request for the account of the session [token] on the server at [origin]. */
    @JvmStatic
    fun account(origin: String, token: String): HttpRequest = HttpRequest("GET", origin + ACCOUNT_PATH, token, null)

    /**
     * Return a request for the lists that the account of the session [token] on the server at
     * [origin] has shared, which first forgets the lists [remove], records the lists [add], and
     * records those of the lists [claim] that the account created. [sharedLists] reads the response.
     */
    @JvmStatic
    fun sharedLists(origin: String, token: String, remove: Collection<Id>, add: Collection<Id>, claim: Collection<Id>): HttpRequest {
        val body = buildJsonObject {
            put("remove", JsonArray(remove.map { JsonPrimitive(it.toString()) }))
            put("add", JsonArray(add.map { JsonPrimitive(it.toString()) }))
            put("claim", JsonArray(claim.map { JsonPrimitive(it.toString()) }))
        }
        return HttpRequest("POST", origin + ACCOUNT_PATH + "/shared", token, body.toString())
    }

    /** Return the IDs of the shared lists in the response to [sharedLists], in the order they were shared. */
    @JvmStatic
    @Throws(SharingException::class)
    fun sharedLists(status: Int, body: String): List<Id> = parsing {
        accountResponse(status, body).arr("lists").map { WireJson.id(it.asString()) }
    }

    private fun accountRequest(origin: String, path: String, body: JsonObject): HttpRequest =
        HttpRequest("POST", origin + ACCOUNT_PATH + path, null, body.toString())

    /**
     * Return the confirmation code in the response to a sign-up, or null if the server sent it
     * by email instead. Throws SharingException with the server's explanation if sign-up failed.
     */
    @JvmStatic
    @Throws(SharingException::class)
    fun confirmationCode(status: Int, body: String): String? = parsing {
        val code = accountResponse(status, body)["code"]
        if (code is JsonPrimitive && code.isString) code.content else null
    }

    /** Return the session in the response to signing in or confirming a sign-up. */
    @JvmStatic
    @Throws(SharingException::class)
    fun session(status: Int, body: String): Session = parsing {
        val response = accountResponse(status, body)
        Session(response.str("token"), account(response.obj("account")))
    }

    /** Return the account in the response to a request for it. */
    @JvmStatic
    @Throws(SharingException::class)
    fun account(status: Int, body: String): Account = parsing { account(accountResponse(status, body).obj("account")) }

    private fun account(json: JsonObject): Account = Account(json.str("email"), json.long("quota"), json.long("used"))

    /** Return the JSON object in a successful response to an account request, or throw with the server's explanation. */
    private fun accountResponse(status: Int, body: String): JsonObject {
        if (status == 401 || asksToSignIn(status, body)) throw NotSignedIn(serverMessage(body, "Sign in again."))
        if (status == 429) throw SharingException(serverMessage(body, "Too many attempts. Try again in a few minutes."))
        if (status < 200 || status >= 300) throw SharingException(serverMessage(body, "The server rejected the request ($status)."))
        return Json.parseToJsonElement(body) as? JsonObject ?: throw JsonFormatException("Expected a JSON object.")
    }

    /** Return a request that fetches the checklist published at [link]. */
    @JvmStatic
    fun fetch(link: String): HttpRequest = HttpRequest("GET", link, null, null)

    /**
     * Return a request that submits [operations] to the checklist published at [link] and downloads
     * its current state, as a delta since [cursor] if that is not null, in the session [token] if
     * that is not null.
     */
    @JvmStatic
    @JvmOverloads
    fun sync(link: String, operations: List<Action>, token: String?, cursor: String? = null): HttpRequest {
        val body = buildJsonObject {
            put("operations", WireJson.actions(operations))
            if (cursor != null) put("cursor", cursor)
        }
        return HttpRequest("POST", "$link/sync", token, body.toString())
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
            status == 401 || asksToSignIn(status, body) -> throw NotSignedIn(serverMessage(body, "Sign in again."))
            status == 403 -> throw SharingException(serverMessage(body, "The server did not allow this."))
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

    /** Return whether the error response with [status] and [body] says that the user must sign in again. */
    private fun asksToSignIn(status: Int, body: String): Boolean {
        if (status != 403) return false
        return try {
            val signIn = (Json.parseToJsonElement(body) as? JsonObject)?.get("signIn")
            signIn is JsonPrimitive && !signIn.isString && signIn.content == "true"
        } catch (e: kotlinx.serialization.SerializationException) {
            false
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
