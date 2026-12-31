@file:OptIn(ExperimentalJsExport::class)

/*
 * The app's interface to the core, for clients whose user interface is written in another
 * language: the web page in TypeScript and the iPhone app in Swift. Each client draws the views,
 * turns input into these actions, keeps the state on its device, and sends the HTTP requests
 * that the core asks for.
 *
 * In Swift, a Kotlin exception that a function does not declare with @Throws ends the app, so
 * every function that can throw declares it.
 */
package edu.cornell.cs.multilist.client

import edu.cornell.cs.multilist.app.SessionStore
import edu.cornell.cs.multilist.app.SignInRequired
import edu.cornell.cs.multilist.app.Workspace
import edu.cornell.cs.multilist.model.Id
import edu.cornell.cs.multilist.model.Item
import edu.cornell.cs.multilist.model.MilliDate
import edu.cornell.cs.multilist.model.Model
import edu.cornell.cs.multilist.model.Position
import edu.cornell.cs.multilist.model.SortOrder
import edu.cornell.cs.multilist.model.currentTimeMillis
import edu.cornell.cs.multilist.sharing.HttpRequest
import edu.cornell.cs.multilist.sharing.JsonFormatException
import edu.cornell.cs.multilist.sharing.SharingException
import edu.cornell.cs.multilist.sharing.SyncRun
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport

/** An HTTP request for the page to send. A [body] is JSON; an [authorization] is a bearer token. */
@JsExport
class Request internal constructor(request: HttpRequest) {
    val method: String = request.method
    val url: String = request.url
    val authorization: String? = request.authorization
    val body: String? = request.body
}

/**
 * The result of an action. If [warning] is not null, the action did not happen, and [warning]
 * says why. [signInRequired] means the user must sign in to the server at [signInOrigin] and
 * try again. [confirm], if not null, asks the user to confirm the action, which then succeeds if
 * repeated with confirmation.
 */
@JsExport
class Outcome internal constructor(
    val warning: String?,
    val signInRequired: Boolean,
    val signInOrigin: String?,
    val confirm: String?,
) {
    /** Whether the action happened. */
    val ok: Boolean get() = warning == null && confirm == null
}

/**
 * One row of the current item's list: a child, or, when the current item shows subitems, a
 * descendant indented under its list. Actions name a row by its [key].
 */
@JsExport
class Row internal constructor(
    /**
     * The row's name for opening, editing, selecting, and removing its first item: the IDs of the
     * items from a child of the current item to that one, joined by "/". A child's key is its ID.
     */
    val key: String,
    /** The row's name for its check box, which acts on its last item, as [key] names the first. */
    val tapKey: String,
    /** The ID of the row's first item. */
    val id: String,
    /** The name of the row's first item. */
    val name: String,
    /**
     * The names of the row's items: its first item and, when the current item shows subitems,
     * each only child shown after it, which share the row. They are shown joined by " : ".
     */
    val names: Array<String>,
    val completed: Boolean,
    /** Whether some descendant of the last item is incomplete, so tapping the row's check box opens it. */
    val hasIncompleteKids: Boolean,
    /** Whether some descendant of the first item is incomplete, so the row's arrow, which opens it, stands out. */
    val opensIncomplete: Boolean,
    val selected: Boolean,
    /** Whether the name is being edited in place. */
    val editing: Boolean,
    /** Whether the last item is removed when complete. */
    val oneShot: Boolean,
    /** Whether this is the Shared item, which shows the lists the user has shared or added to it and has no check box. */
    val folder: Boolean,
    /** Whether the item is incomplete and it or an incomplete descendant is past due, so its box is red. */
    val late: Boolean,
    /** Whether a search found this item and showed its list, so it is highlighted and scrolled into view. */
    val found: Boolean,
    /** How far the row is indented: 0 for a child of the current item. */
    val depth: Int,
    /** Whether the last item has children that an earlier row shows, so they are not shown again here. */
    val repeated: Boolean,
)

/**
 * An annotation of the current item, shown under its note: [key] names it for actions, as a
 * row's key does, and [note] is its note.
 */
@JsExport
class Annotation internal constructor(val key: String, val name: String, val note: String)

/** A due date of a descendant, shown under the current item's own. [late] means it is past or after the item's due date. */
@JsExport
class DueNote internal constructor(val label: String, val name: String, val date: String, val late: Boolean)

/** What to show for the current item. */
@JsExport
class View internal constructor(
    /** The current item's ID, which is that of one of the rows after going up from it. */
    val id: String,
    val isRoot: Boolean,
    /** The current item's name and its other parents, or "" at the root. */
    val title: String,
    /** Whether the current item is shared, so its name and note change through dialogs. */
    val shared: Boolean,
    /** The share link if the current item is published itself, and otherwise null. */
    val publishedLink: String?,
    /**
     * Whether the current item is the Shared item, which shows the lists the user has shared or
     * added to it: it cannot be shared, and only shared items are added to it.
     */
    val folder: Boolean,
    val selected: Boolean,
    val showCompleted: Boolean,
    /** Whether the rows include the descendants of the current item's children, indented. */
    val showSubitems: Boolean,
    /** How the rows are sorted: "name", "date", or null for the order they were added. */
    val sort: String?,
    val note: String,
    /** Whether to show the due date controls. */
    val showDue: Boolean,
    /** The due date in milliseconds since the Unix epoch, or null if there is none. */
    val due: Double?,
    val dueText: String?,
    val firstDue: DueNote?,
    val lastDue: DueNote?,
    /** The visible children in display order, leaving out annotations. */
    val rows: Array<Row>,
    /** The current item's annotations, in display order. */
    val annotations: Array<Annotation>,
    /** A description of the selection, such as "2 items", or null if nothing is selected. */
    val selection: String?,
)

/** A request to the server in progress. Send [request], then call [finish] with the response, or [abandon]. */
@JsExport
class Pending internal constructor(private val exchange: Workspace.Exchange, private val app: MultiListApp) {
    val request: Request = Request(exchange.request)

    /** Apply the response with HTTP status [status] and body [body]. */
    @Throws(Exception::class)
    fun finish(status: Int, body: String): Outcome = app.act { exchange.finish(status, body) }

    /** Give up on the request, for example because it could not be sent. */
    fun abandon() {
        exchange.abandon()
    }
}

/**
 * What an account request found: a [warning] if it failed, and otherwise the account's [email],
 * [quota], and the space [used], in bytes, when it signed in or asked for them; the
 * confirmation [code] that a sign-up returned; or a pairing [code], which works for [minutes].
 */
@JsExport
class AccountResult internal constructor(
    val warning: String?,
    val email: String?,
    val quota: Double?,
    val used: Double?,
    val code: String?,
    val minutes: Int? = null,
)

/** An account request in progress. Send [request], then call [finish] with the response, or [abandon]. */
@JsExport
class AccountPending internal constructor(private val exchange: Workspace.Exchange) {
    val request: Request = Request(exchange.request)

    /** Apply the response with HTTP status [status] and body [body]. */
    @Throws(Exception::class)
    fun finish(status: Int, body: String): AccountResult {
        try {
            exchange.finish(status, body)
        } catch (e: SharingException) {
            return AccountResult(e.message, null, null, null, null)
        } catch (e: Item.Warning) {
            return AccountResult(e.message, null, null, null, null)
        }
        val account = when (exchange) {
            is Workspace.SignIn -> exchange.account
            is Workspace.AccountCheck -> exchange.account
            else -> null
        }
        val pairing = (exchange as? Workspace.Pair)?.pairing
        return AccountResult(
            null, account?.email, account?.quota?.toDouble(), account?.used?.toDouble(),
            (exchange as? Workspace.SignUp)?.code ?: pairing?.code, pairing?.minutes,
        )
    }

    /** Give up on the request, for example because it could not be sent. */
    fun abandon() {
        exchange.abandon()
    }
}

/** A started account request, or the [warning] that says why it could not start; [pending] is null if there is nothing to send. */
@JsExport
class AccountStart internal constructor(val warning: String?, val pending: AccountPending?)

/** A started request, or the reason it could not start. */
@JsExport
class Started internal constructor(val outcome: Outcome, val pending: Pending?, val link: String?)

/** A sync in progress. Send each [next] request in order and report its response, then call [finish]. */
@JsExport
class Sync internal constructor(private val run: SyncRun, private val workspace: Workspace) {
    /** Return the next request to send, or null when there are no more. */
    fun next(): Request? = run.next()?.let { Request(it) }

    /** Report the response to the last request. */
    @Throws(Exception::class)
    fun receive(status: Int, body: String) {
        run.receive(status, body)
    }

    /** Report that the last request could not be sent or answered. */
    fun fail() {
        run.fail()
    }

    /** Apply the results. [manual] is whether the user asked for the sync. */
    @Throws(Exception::class)
    fun finish(manual: Boolean): SyncResult {
        val report = workspace.finishSync(run)
        return SyncResult(report.changed, report.warning(manual), report.notice(manual), report.signInNeeded)
    }
}

/**
 * What a sync did: whether the checklists [changed], a [warning] or [notice] to show, if any, and
 * whether the server rejected edits because the user must [signIn].
 */
@JsExport
class SyncResult internal constructor(val changed: Boolean, val warning: String?, val notice: String?, val signIn: Boolean)

/** A started sync, or the reason it did not start: [sync] is null if there is nothing to do or the outcome is a warning. */
@JsExport
class SyncStart internal constructor(val outcome: Outcome, val sync: Sync?)

/** A file read for import: a full backup, or a single checklist. Apply it with one of the methods, once. */
@JsExport
class ImportFile internal constructor(private val value: Any, private val app: MultiListApp) {
    /** Whether the file is a full backup, which can be added or restored. */
    val isBackup: Boolean = value is Model

    /** Add the file's checklists to the current item. */
    @Throws(Exception::class)
    fun add() {
        if (value is Model) app.workspace.addBackup(value) else app.workspace.addChecklist(value as Item)
    }

    /** Replace all checklists with the backup. Requires [isBackup]. */
    @Throws(Exception::class)
    fun restore() {
        app.workspace.restore(value as Model)
    }
}

/** A file read for import, or the reason it could not be read. */
@JsExport
class ImportResult internal constructor(val outcome: Outcome, val file: ImportFile?)

/** An exported file: a suggested [name] and its [text]. */
@JsExport
class ExportFile internal constructor(val name: String, val text: String)

/**
 * The MultiList app for a web page. It starts from [saved], the text of [save] from an earlier
 * visit, or with no checklists if [saved] is null. [getToken], [getEmail], [saveSession], and
 * [removeSession] keep the sessions on this device by server origin, as SessionStore describes.
 * The page shows [view] and calls the actions,
 * which name items by ID; it should save the state after each action that succeeds. Throws an
 * Error if [saved] is not valid saved state.
 */
@JsExport
class MultiListApp @Throws(IllegalArgumentException::class) constructor(
    saved: String?,
    getToken: (origin: String) -> String?,
    getEmail: (origin: String) -> String?,
    saveSession: (origin: String, token: String, email: String) -> Unit,
    removeSession: (origin: String) -> Unit,
) {
    internal val workspace: Workspace = try {
        Workspace.load(
            saved,
            object : SessionStore {
                override fun token(origin: String): String? = getToken(origin)
                override fun email(origin: String): String? = getEmail(origin)
                override fun saveSession(origin: String, token: String, email: String) = saveSession(origin, token, email)
                override fun removeSession(origin: String) = removeSession(origin)
            },
        )
    } catch (e: JsonFormatException) {
        throw IllegalArgumentException("The saved lists could not be read: " + e.message)
    } catch (e: kotlinx.serialization.SerializationException) {
        throw IllegalArgumentException("The saved lists could not be read.")
    }

    private val position: Position get() = workspace.position

    /** Return the state to save on this device. */
    @Throws(Exception::class)
    fun save(): String = workspace.save()

    /** Return where the current item is, as display positions from the root, to restore after a reload. */
    fun location(): IntArray = position.location()

    /** Show the item at [location], from [location], or as far toward it as the checklists still go. */
    fun restoreLocation(location: IntArray) {
        workspace.finishEditing()
        position.restoreLocation(location)
    }

    /** Return what to show for the current item. */
    fun view(): View {
        val current = position.current()
        val rows = ArrayList<Row>()
        val editing = workspace.editedItem()
        val now = MilliDate(currentTimeMillis())
        val dates = HashMap<Item, Position.DateAnalysis>()
        val found = position.found()
        for (row in position.outline()) {
            val item = row.item
            val last = row.last()
            val folder = workspace.isFolder(item)
            rows.add(
                Row(
                    row.route.joinToString("/") { it.id().toString() }, row.lastRoute().joinToString("/") { it.id().toString() },
                    item.id().toString(), item.name(), row.items().map { it.name() }.toTypedArray(), last.isComplete(),
                    last.hasIncompleteKids(), item.hasIncompleteKids(), workspace.isSelected(item), item === editing && row.depth() == 0,
                    last.removeWhenComplete(), folder, !folder && position.isLate(dates, item, now), item === found,
                    row.depth(), row.repeated && last.hasTasks(),
                ),
            )
        }
        val due = current.dueDate()
        var firstDue: DueNote? = null
        var lastDue: DueNote? = null
        if (current.numKids() > 0) {
            val dates = position.analyzeDates()
            val first = dates.first
            val firstItem = dates.first_k
            if (first != null && firstItem != null) {
                val now = MilliDate(currentTimeMillis())
                firstDue = DueNote("First due", firstItem.name(), first.toString(), first.isBefore(now) || (due != null && first.isAfter(due)))
                val last = dates.last
                val lastItem = dates.last_k
                if (due != null && last != null && lastItem != null && lastItem !== firstItem) {
                    lastDue = DueNote("Last due", lastItem.name(), last.toString(), last.isAfter(due))
                }
            }
        }
        val shared = workspace.isShared(current)
        val folder = workspace.isFolder(current)
        return View(
            current.id().toString(), current.isRoot(), if (current.isRoot()) "" else position.topline(current), shared, workspace.publishedLink(), folder,
            workspace.isSelected(current), current.showComplete(), current.showsSubitems(),
            when (current.sortOrder()) {
                SortOrder.ALPHABETIC -> "name"
                SortOrder.DUE_DATE -> "date"
                null -> null
            },
            current.note(),
            !folder && (current.isRoot() || !current.isComplete() || shared),
            due?.getTimeMillis()?.toDouble(), due?.toString(), firstDue, lastDue, rows.toTypedArray(),
            position.annotations().map { Annotation(it.id().toString(), it.name(), it.note()) }.toTypedArray(),
            if (workspace.selectionSize() == 0) null else position.copybufferDesc(),
        )
    }

    /**
     * Return the items of the row with [key]: a child of the current item, then each item under
     * the one before it, to the row's item. Throws Item.Warning if the row is no longer there.
     */
    private fun route(key: String): List<Item> {
        val route = ArrayList<Item>()
        var parent = position.current()
        for (part in key.split('/')) {
            val id = Id.parseOrNull(part)
            val child = id?.let { wanted -> parent.firstOrNull { it.id() == wanted } } ?: throw Item.Warning("That item is no longer here.")
            route.add(child)
            parent = child
        }
        return route
    }

    /** Run [action] and describe its outcome. */
    internal fun act(action: () -> Unit): Outcome = try {
        action()
        Outcome(null, false, null, null)
    } catch (e: SignInRequired) {
        Outcome(e.message, true, e.origin, null)
    } catch (e: Position.SharedRemovalWarning) {
        Outcome(null, false, null, e.message)
    } catch (e: Item.Warning) {
        Outcome(e.message, false, null, null)
    } catch (e: SharingException) {
        Outcome(e.message, false, null, null)
    }

    /** Show the item that [key], a row's key, names. */
    fun open(key: String): Outcome = act { workspace.openAt(route(key)) }

    /** Show the parent of the current item. Requires that the current item is not the root. */
    fun up(): Outcome = act { workspace.up() }

    /**
     * Respond to a tap on the check box of the item that [key], a row's key or tap key, names: open
     * it if it has incomplete descendants, and otherwise toggle its completion.
     */
    fun tap(key: String): Outcome = act { workspace.tapAt(route(key)) }

    /**
     * Add a child to the current item, removed when complete if [oneShot]. In a shared checklist,
     * [name] is required. Elsewhere, a null [name] leaves the new child being edited in place.
     */
    fun newItem(oneShot: Boolean, name: String?): Outcome = act { workspace.newItem(oneShot, name) }

    /** Add an annotation named [name], which must not be blank, to the current item. */
    fun newAnnotation(name: String): Outcome = act { workspace.newAnnotation(name) }

    /** Start editing the name of the private item of the row with [key] in place, showing its list first if it is indented. */
    fun startEditing(key: String): Outcome = act { workspace.startEditingAt(route(key)) }

    /** Finish editing in place, naming the item [name]. */
    fun finishEditing(name: String): Outcome = act { workspace.finishEditing(name) }

    /** Rename the item of the row with [key]. */
    fun rename(key: String, name: String): Outcome = act { workspace.rename(route(key).last(), name) }

    /** Set the current item's note. */
    fun setNote(note: String): Outcome = act { workspace.setNote(note) }

    /** Set the current item's due date to [after], or clear it if null. [before] is the due date shown to the user. */
    fun setDueDate(before: Double?, after: Double?): Outcome =
        act { workspace.setDueDate(before?.toLong(), after?.toLong()) }

    /** Select or deselect the item of the row with [key]. */
    fun toggleSelected(key: String): Outcome = act { workspace.toggleSelected(route(key).last()) }

    /** Return the number of items on this device whose names contain [text], ignoring case. */
    fun searchCount(text: String): Int = workspace.search(text).size

    /**
     * Return which match for [text] is shown as the found item, counting from 1 in outline order,
     * or 0 if none is.
     */
    fun shownMatch(text: String): Int = position.foundIndex(text) + 1

    /**
     * Show the list that contains the next item whose name contains [text], with that item found:
     * the match after the one shown, or the first after the last, if one is shown, and otherwise
     * the first, in outline order.
     */
    fun goToMatch(text: String): Outcome = act { workspace.goToMatch(text) }

    /** Select exactly the items whose names contain [text], ignoring case. */
    fun selectMatches(text: String): Outcome = act { workspace.selectMatches(text) }

    /** Select every child of the current item. */
    fun selectAll(): Outcome = act { workspace.selectAll() }

    /** Deselect everything. */
    fun clearSelection(): Outcome = act { workspace.clearSelection() }

    /** Add the selected items as children of the current item. */
    fun paste(): Outcome = act { workspace.paste() }

    /** Set whether each selected item is complete. */
    fun setSelectedCompleted(completed: Boolean): Outcome = act { workspace.setSelectedCompleted(completed) }

    /** Remove the item of the row with [key] from the list it is shown in. */
    fun remove(key: String, confirmed: Boolean): Outcome = act { workspace.removeAt(route(key), confirmed) }

    /** Remove the selected items from the current item. */
    fun removeSelected(confirmed: Boolean): Outcome = act { workspace.removeSelected(confirmed) }

    /** Show the current item's children sorted by name, or in the order added if they already are. */
    fun sortByName(): Outcome = act { workspace.sort(SortOrder.ALPHABETIC) }

    /** Show the current item's children sorted by due date, or in the order added if they already are. */
    fun sortByDate(): Outcome = act { workspace.sort(SortOrder.DUE_DATE) }

    /** Show or hide the descendants of the current item's children, indented under them, on this device. */
    fun toggleShowSubitems(): Outcome = act { workspace.toggleShowSubitems() }

    /** Show or hide the current item's completed children. */
    fun toggleShowCompleted(): Outcome = act { workspace.toggleShowCompleted() }

    /** Return an export of the current item: a full backup from the root, and otherwise one checklist. */
    @Throws(Exception::class)
    fun export(): ExportFile {
        val current = position.current()
        val name = if (current.isRoot()) "multilist" else current.name().replace('/', '_').replace('\\', '_')
        return ExportFile("$name.mlist", workspace.export())
    }

    /** Read the exported file [text] for import into the current item. */
    fun readImport(text: String): ImportResult {
        var file: ImportFile? = null
        val outcome = act { file = ImportFile(workspace.readImport(text), this) }
        return ImportResult(outcome, file)
    }

    /** Return the server address to suggest for publishing, given [last], the last one used, if any. */
    fun publishingServer(last: String?): String = workspace.publishingServer(last)

    /** Return the origin of the server this device shares lists with, or null if it has none yet. */
    fun server(): String? = workspace.server()

    /**
     * Stop following every shared list and forget the server, keeping the lists here as private
     * lists, so that lists can be shared with another server.
     */
    fun disconnect(): Outcome = act { workspace.disconnect() }

    /** Return the email address of the account signed in to on the server at [server], or null if none is. */
    fun signedIn(server: String): String? = workspace.signedIn(server)

    /** Start signing in to the server at [server]. */
    fun signIn(server: String, email: String, password: String): AccountStart =
        startAccount { workspace.signIn(server, email, password) }

    /** Start signing up on the server at [server]; the result's [AccountResult.code] confirms it with [confirm]. */
    fun signUp(server: String, email: String, password: String): AccountStart =
        startAccount { workspace.signUp(server, email, password) }

    /** Start confirming the sign-up of [email] on the server at [server] with [code], which signs in. */
    fun confirm(server: String, email: String, code: String): AccountStart =
        startAccount { workspace.confirm(server, email, code) }

    /** Start signing in to the server at [server] with a pairing [code] from a device that is signed in. */
    fun signInWithCode(server: String, code: String): AccountStart =
        startAccount { workspace.signInWithCode(server, code) }

    /** Start asking the server at [server] to email a password reset code to [email], for [resetPassword]. */
    fun forgotPassword(server: String, email: String): AccountStart =
        startAccount { workspace.forgotPassword(server, email) }

    /**
     * Start setting the password of the account of [email] on the server at [server] to [password]
     * with the reset [code] that it emailed, which signs out the account's other devices and signs in.
     */
    fun resetPassword(server: String, email: String, code: String, password: String): AccountStart =
        startAccount { workspace.resetPassword(server, email, code, password) }

    /** Start changing the password of the account signed in to on the server at [server]; nothing is sent if none is signed in. */
    fun changePassword(server: String, current: String, password: String): AccountStart =
        startAccount { workspace.changePassword(server, current, password) }

    /** Start asking for a pairing code that signs another device in to this account; nothing is sent if none is signed in. */
    fun pair(server: String): AccountStart = startAccount { workspace.pair(server) }

    /** Start asking for the account signed in to on the server at [server]; nothing is sent if none is. */
    fun account(server: String): AccountStart = startAccount { workspace.account(server) }

    /** Sign out of the server at [server] here, and start ending the session there; nothing is sent if there was none. */
    fun signOut(server: String): AccountStart = startAccount { workspace.signOut(server) }

    private fun startAccount(start: () -> Workspace.Exchange?): AccountStart = try {
        AccountStart(null, start()?.let { AccountPending(it) })
    } catch (e: SharingException) {
        AccountStart(e.message, null)
    } catch (e: Item.Warning) {
        AccountStart(e.message, null)
    }

    /**
     * Publish the current item at [server], or give a shared item its own link. If it is already
     * published, the result has its [Started.link] and no request.
     */
    fun publish(server: String): Started {
        workspace.publishedLink()?.let { return Started(act {}, null, it) }
        var exchange: Workspace.Publish? = null
        val outcome = act { exchange = workspace.publish(server) }
        return Started(outcome, exchange?.let { Pending(it, this) }, exchange?.link)
    }

    /** Attach the shared checklist at the share link [link] under the current item and show it. */
    fun attach(link: String): Started {
        var exchange: Workspace.Attach? = null
        val outcome = act { exchange = workspace.attach(link) }
        return Started(outcome, exchange?.let { Pending(it, this) }, null)
    }

    /** Note a user interaction at [now], in milliseconds on a monotonic clock such as performance.now(). */
    fun interacted(now: Double) {
        workspace.interacted(now.toLong())
    }

    /** Return the delay in milliseconds from [now] until the next automatic sync, or null if none is due. */
    fun automaticSyncDelay(now: Double): Double? = workspace.automaticSyncDelay(now.toLong())?.toDouble()

    /** Start a sync at [now]: of everything if [manual], and otherwise of what is in view, if it is due. */
    fun startSync(manual: Boolean, now: Double): SyncStart {
        var run: SyncRun? = null
        val outcome = act { run = workspace.startSync(manual, now.toLong()) }
        return SyncStart(outcome, run?.let { Sync(it, workspace) })
    }

    /** Return descriptions of the shared edits the server rejected. */
    fun drafts(): Array<String> = workspace.drafts().toTypedArray()

    /** Discard the rejected shared edits. */
    fun clearDrafts() {
        workspace.clearDrafts()
    }
}
