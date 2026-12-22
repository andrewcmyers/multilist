package edu.cornell.cs.multilist.sharing

import edu.cornell.cs.multilist.model.Id
import edu.cornell.cs.multilist.model.Item
import edu.cornell.cs.multilist.model.Sharing
import edu.cornell.cs.multilist.model.Sharing.Snapshot
import edu.cornell.cs.multilist.model.Sharing.Subscription
import edu.cornell.cs.multilist.model.Sharing.SyncBatch
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlinx.serialization.json.JsonObject

/**
 * One round of syncing: the requests for planned sync batches, sent one at a time in order, then
 * any for the Shared item, and the results, applied together at the end. The caller sends each request from [next] and reports
 * the outcome with [receive] or [fail], then calls [finish]. Sending stops after a batch with
 * pending actions fails, so that later actions are not sent before earlier ones. The requests
 * can be sent on another thread, but [finish] must run where the model is used.
 */
class SyncRun @JvmOverloads constructor(
    batches: List<SyncBatch>,
    private val token: String?,
    /** The update of the Shared item to make first, or null for none: see [SharedLists.plan]. */
    private val shared: SharedLists? = null,
) {
    private val batches = ArrayList(batches)
    private val updates = ArrayList<Update>()
    private var stopped = false

    /** What the request from [next] was for: the Shared lists, a list to show under Shared, or a sync batch. */
    private var sending: Any? = null

    /** Whether the server did not accept the session that the requests were sent in, which has ended. */
    var signedOut = false
        private set

    /** The result of one batch: the server's snapshot and receipts, or how it failed. */
    private class Update(val subscription: Subscription) {
        val outcomes = LinkedHashMap<Id, String>()
        var snapshot: Snapshot? = null
        var cursor: String? = null
        var unavailable = false
        var conflict = false
        var failed = false
        /** Why the server forbade actions, as it said. */
        val reasons = LinkedHashSet<String>()
    }

    /** Return the next request to send, or null if the run is complete. */
    fun next(): HttpRequest? {
        sending = null
        if (stopped) return null
        if (updates.size < batches.size) {
            val batch = batches[updates.size]
            return SharingProtocol.sync(batch.subscription.url, batch.actions(), token, batch.cursor)
        }
        // Then the Shared item, once the edits are sent.
        val (request, what) = shared?.next() ?: return null
        sending = what
        return request
    }

    /** Record the response, with HTTP status [status] and body [body], to the request from [next]. */
    fun receive(status: Int, body: String) {
        if (sending != null) {
            if (shared!!.receive(sending!!, status, body)) signedOut = true
            return
        }
        val batch = batches[updates.size]
        val update = Update(batch.subscription)
        updates.add(update)
        try {
            read(batch, update, SharingProtocol.response(status, body))
        } catch (e: ChecklistUnavailable) {
            update.unavailable = true
        } catch (e: NotSignedIn) {
            signedOut = true
            failed(batch, update)
        } catch (e: SharingException) {
            failed(batch, update)
        } catch (e: JsonFormatException) {
            failed(batch, update)
        }
    }

    /** Record that the request from [next] could not be sent or its response could not be read. */
    fun fail() {
        if (sending != null) {
            shared!!.fail(sending!!)
            return
        }
        val batch = batches[updates.size]
        val update = Update(batch.subscription)
        updates.add(update)
        failed(batch, update)
    }

    private fun failed(batch: SyncBatch, update: Update) {
        update.failed = true
        update.outcomes.clear()
        update.reasons.clear()
        update.snapshot = null
        if (batch.actions().isNotEmpty()) stopped = true
    }

    /** Read the snapshot, cursor, and one receipt for each action of [batch] from [response]. */
    private fun read(batch: SyncBatch, update: Update, response: JsonObject) {
        update.snapshot = WireJson.download(response, batch.baseline)
        update.cursor = WireJson.id(response.str("cursor")).toString()
        val expected = HashSet<Id>()
        for (operation in batch.actions()) expected.add(operation.opId())
        for (element in response.arr("outcomes")) {
            val outcome = element.asObject()
            val id = WireJson.id(outcome.str("opId"))
            val status = outcome.str("status")
            if (!expected.remove(id)) throw JsonFormatException("Invalid sync receipt.")
            when (status) {
                "accepted" -> {}
                "removed", "conflict" -> update.conflict = true
                "forbidden" -> {
                    update.conflict = true
                    // Older servers give no reason.
                    if (!outcome.isNull("reason")) update.reasons.add(outcome.str("reason"))
                }
                else -> throw JsonFormatException("Invalid sync status.")
            }
            update.outcomes[id] = status
        }
        if (expected.isNotEmpty()) throw JsonFormatException("Missing sync receipts.")
    }

    /**
     * Apply the results to [sharing], whose subscriptions are attached under [localRoot]: install
     * the snapshots and receipts, stop following checklists the server no longer has, and drop
     * subscriptions that are no longer reachable. Return what happened.
     */
    fun finish(sharing: Sharing, localRoot: Item): SyncReport {
        var changed = false
        var unavailable = false
        var conflict = false
        var error: String? = null
        val reasons = LinkedHashSet<String>()
        for (update in updates) {
            if (!sharing.isSubscribed(update.subscription)) continue
            if (update.unavailable) {
                unavailable = unavailable or sharing.forget(update.subscription)
                changed = true
            } else if (update.failed) {
                error = if (signedOut) SIGNED_OUT else "Could not sync. Pending edits are saved on this device."
            } else {
                try {
                    changed = changed or sharing.acceptSync(
                        localRoot, update.subscription, update.snapshot!!, update.outcomes, update.cursor,
                    )
                    conflict = conflict or update.conflict
                    reasons.addAll(update.reasons)
                } catch (e: Item.Warning) {
                    error = e.message
                }
            }
        }
        if (changed) sharing.pruneDetached(localRoot)
        if (shared != null) changed = changed or shared.apply(sharing, localRoot)
        return SyncReport(changed, conflict, unavailable, error, reasons)
    }
}

/** Why a sync failed when the server did not accept the session. */
private const val SIGNED_OUT = "Your sign-in has ended. Sign in again to add to shared lists."

/** What a [SyncRun] did. */
class SyncReport(
    /** Whether the local checklists changed. */
    @JvmField val changed: Boolean,
    /** Whether the server rejected some of the pending edits, which were kept as drafts. */
    @JvmField val conflict: Boolean,
    /** Whether a checklist the server no longer has was dropped. Its local copy remains. */
    @JvmField val unavailable: Boolean,
    /** A description of a failure, or null if there was none. */
    @JvmField val error: String?,
    /**
     * Why the server forbade edits, as the sync protocol names the reasons: signIn, quota,
     * listLimit, textLimit, serverFull, or oneShot. Reasons from newer servers are kept too.
     */
    @JvmField val reasons: Set<String> = emptySet(),
) {
    /** Whether the server rejected edits because they need a signed-in user, so the user should sign in. */
    val signInNeeded: Boolean get() = "signIn" in reasons

    /** Return a warning to show the user, or null if there is none. [manual] is whether the user asked for the sync. */
    fun warning(manual: Boolean): String? = when {
        conflict -> rejected()
        error == SIGNED_OUT -> error
        manual && error != null -> error
        manual && unavailable -> "A shared list is unavailable. Its local copy was kept."
        else -> null
    }

    /** Describe why edits were rejected, giving the most useful reason the server gave. */
    private fun rejected(): String {
        val why = when {
            "signIn" in reasons -> " because you are not signed in. Sign in, then add them again."
            "quota" in reasons -> " because the account's space on the server is used up. Ask the server's operator for more."
            "listLimit" in reasons -> " because the list has reached the server's size limit."
            "textLimit" in reasons -> " because a name or note is longer than the server allows."
            "serverFull" in reasons -> " because the server is full."
            "oneShot" in reasons -> " because a one-shot item cannot be reopened."
            else -> "."
        }
        return "Some shared edits were rejected$why Review saved edits from the menu."
    }

    /** Return a brief confirmation to show the user, or null if there is none. [manual] is whether the user asked for the sync. */
    fun notice(manual: Boolean): String? = if (manual && warning(manual) == null) "Shared lists synced." else null
}

/**
 * The update of the Shared item in a [SyncRun]: a request for the lists the account has shared,
 * which also sends the lists removed from and added to Shared here and, once, those to claim; then a request
 * for each listed checklist that this device does not follow yet, up to [MAX_FETCHES].
 */
class SharedLists private constructor(
    private val origin: String,
    token: String,
    private val removed: List<Id>,
    private val added: List<Id>,
    private val claim: List<Id>?,
    /** The IDs of the lists this device follows. */
    private val known: Set<Id>,
) {
    private val request = SharingProtocol.sharedLists(origin, token, removed, added, claim ?: emptyList())
    private var sent = false
    private var lists: List<Id>? = null
    private val toFetch = ArrayDeque<Id>()
    private val fetched = LinkedHashMap<Id, Sharing.Snapshot>()

    /** Return the next request and what it is for, or null if there is none. */
    internal fun next(): kotlin.Pair<HttpRequest, Any>? {
        if (!sent) {
            sent = true
            return kotlin.Pair(request, this)
        }
        val id = toFetch.removeFirstOrNull() ?: return null
        return kotlin.Pair(SharingProtocol.fetch(SharingProtocol.link(origin, id)), id)
    }

    /** Record the response to the request for [what]. Return whether the server did not accept the session. */
    internal fun receive(what: Any, status: Int, body: String): Boolean {
        try {
            if (what === this) {
                val ids = SharingProtocol.sharedLists(status, body)
                lists = ids
                for (id in ids) if (id !in known && toFetch.size < MAX_FETCHES) toFetch.add(id)
            } else {
                fetched[what as Id] = SharingProtocol.snapshot(status, body)
            }
        } catch (e: NotSignedIn) {
            return true
        } catch (e: SharingException) {
            // An older server has no Shared lists; a list may have just been removed.
        }
        return false
    }

    /** Record that the request for [what] could not be sent or its response could not be read. */
    internal fun fail(what: Any) {
        if (what === this) toFetch.clear()
    }

    /** Apply what the server said to [sharing], whose subscriptions are attached under [localRoot]. Return whether the checklists changed. */
    internal fun apply(sharing: Sharing, localRoot: Item): Boolean {
        val ids = lists ?: return false
        if (sharing.folder?.origin != origin) return false
        return sharing.applySharedLists(localRoot, ids, fetched, removed, added, claim != null)
    }

    companion object {
        /** The most lists to fetch in one run; the rest come in later runs. */
        private const val MAX_FETCHES = 20

        /**
         * Return the update of the Shared item of [sharing] in the session [token], or null if it
         * has none or there is no session. Unless [due], return null when there is nothing to send.
         */
        @JvmStatic
        fun plan(sharing: Sharing, token: String?, due: Boolean): SharedLists? {
            val folder = sharing.folder ?: return null
            if (token == null) return null
            if (!due && !folder.claim && folder.removals.isEmpty() && folder.additions.isEmpty()) return null
            val known = sharing.subscriptions().filter { it.url.startsWith(folder.origin + "/") }.map { it.rootId() }.toSet()
            return SharedLists(
                folder.origin, token, ArrayList(folder.removals), ArrayList(folder.additions),
                if (folder.claim) known.toList() else null, known,
            )
        }
    }
}
