package edu.cornell.cs.multilist.app

import edu.cornell.cs.multilist.model.Item
import edu.cornell.cs.multilist.model.MilliDate
import edu.cornell.cs.multilist.model.Model
import edu.cornell.cs.multilist.model.Position
import edu.cornell.cs.multilist.model.Sharing
import edu.cornell.cs.multilist.model.Sharing.Subscription
import edu.cornell.cs.multilist.model.SortOrder
import edu.cornell.cs.multilist.model.StorageJson
import edu.cornell.cs.multilist.model.SyncEdit
import edu.cornell.cs.multilist.model.currentTimeMillis
import edu.cornell.cs.multilist.model.randomId
import edu.cornell.cs.multilist.sharing.Account
import edu.cornell.cs.multilist.sharing.HttpRequest
import edu.cornell.cs.multilist.sharing.JsonFormatException
import edu.cornell.cs.multilist.sharing.NotSignedIn
import edu.cornell.cs.multilist.sharing.Pairing
import edu.cornell.cs.multilist.sharing.SharingException
import edu.cornell.cs.multilist.sharing.SharedLists
import edu.cornell.cs.multilist.sharing.SharingProtocol
import edu.cornell.cs.multilist.sharing.SyncCadence
import edu.cornell.cs.multilist.sharing.SyncReport
import edu.cornell.cs.multilist.sharing.SyncRun
import edu.cornell.cs.multilist.sharing.WireJson
import kotlin.jvm.JvmField
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** The sessions saved on this device, by the canonical origin of their server. */
interface SessionStore {
    /** Return the token of the session saved for [origin], or null if there is none. */
    fun token(origin: String): String?

    /** Return the email address of the account of the session saved for [origin], or null if there is none. */
    fun email(origin: String): String?

    /** Save the session [token] of the account [email] for [origin], replacing any other. */
    fun saveSession(origin: String, token: String, email: String)

    /** Forget the session saved for [origin], if there is one. */
    fun removeSession(origin: String)
}

/** An action needs the user to sign in to the server at [origin]. */
class SignInRequired(val origin: String) : Item.Warning("Sign in to add to shared lists.")

/**
 * What the user can do with their checklists, independent of how they are shown: the editing
 * operations, which apply locally or are queued for the server depending on whether the items
 * are shared, and the operations that talk to the server. The server operations return
 * [Exchange]s, whose requests the caller sends.
 *
 * Operations that the user cannot perform in the current state throw Item.Warning with a message
 * for the user; SignInRequired, a kind of Warning, means the user must sign in to the server and
 * try again. Operations that find the server address or response invalid throw SharingException.
 * Changes to the checklists are not saved: call [save] to get the state to store.
 */
class Workspace(model: Model, private val sessions: SessionStore) {
    /** The checklists. */
    var model: Model = model
        private set

    /** The current view of [model]. */
    var position: Position = Position(model)
        private set

    private val cadence = SyncCadence()
    private var busy = false

    /** Whether the next sync should update the Shared item, and when it last did, in monotonic milliseconds. */
    private var sharedDue = true
    private var lastShared: Long? = null

    /**
     * A request to the server and what to do with its response. Only one request that changes the
     * checklists, an [exclusive] one, can be in progress at a time.
     */
    abstract inner class Exchange internal constructor(
        /** The request to send. */
        @JvmField val request: HttpRequest,
        private val exclusive: Boolean = true,
    ) {
        init {
            if (exclusive) {
                checkIdle()
                busy = true
            }
        }

        /**
         * Apply the response, with HTTP status [status] and body [body], to the request. Throws
         * SharingException if the request failed and Item.Warning if its result no longer applies.
         */
        @Throws(Item.Warning::class, SharingException::class)
    fun finish(status: Int, body: String) {
            try {
                apply(status, body)
            } finally {
                if (exclusive) busy = false
            }
        }

        /** Give up on the request, for example because it could not be sent. */
        fun abandon() {
            if (exclusive) busy = false
        }

        protected abstract fun apply(status: Int, body: String)
    }

    /** Publication of the current checklist at [link], on the server at [origin], completed by [finish]. */
    inner class Publish internal constructor(
        /** The share link of the checklist. */
        @JvmField val link: String,
        private val origin: String,
        request: HttpRequest,
        private val complete: (Sharing.Snapshot) -> Unit,
    ) : Exchange(request) {
        override fun apply(status: Int, body: String) {
            val snapshot = try {
                SharingProtocol.snapshot(status, body)
            } catch (e: NotSignedIn) {
                sessions.removeSession(origin)
                throw SignInRequired(origin)
            }
            complete(snapshot)
        }
    }

    /** Signing in to the server at [origin], or confirming a sign-up, which signs in; completed by [finish]. */
    inner class SignIn internal constructor(private val origin: String, request: HttpRequest) : Exchange(request, false) {
        /** The account signed in to, once finished. */
        var account: Account? = null
            private set

        override fun apply(status: Int, body: String) {
            val session = SharingProtocol.session(status, body)
            sessions.saveSession(origin, session.token, session.account.email)
            account = session.account
            if (sharing().createFolder(model.root, origin)) sharedDue = true
        }
    }

    /** Signing up on a server, completed by [finish] and then by confirming with [confirm]. */
    inner class SignUp internal constructor(request: HttpRequest) : Exchange(request, false) {
        /** The confirmation code, once finished, if the server did not email it instead. */
        var code: String? = null
            private set

        override fun apply(status: Int, body: String) {
            code = SharingProtocol.confirmationCode(status, body)
        }
    }

    /** A request for the account of the session with the server at [origin], completed by [finish]. */
    inner class AccountCheck internal constructor(private val origin: String, request: HttpRequest) : Exchange(request, false) {
        /** The account, once finished. */
        var account: Account? = null
            private set

        override fun apply(status: Int, body: String) {
            account = try {
                SharingProtocol.account(status, body)
            } catch (e: NotSignedIn) {
                sessions.removeSession(origin)
                throw e
            }
        }
    }

    /** A request for a pairing code for the session with the server at [origin], completed by [finish]. */
    inner class Pair internal constructor(private val origin: String, request: HttpRequest) : Exchange(request, false) {
        /** The pairing code, once finished. */
        var pairing: Pairing? = null
            private set

        override fun apply(status: Int, body: String) {
            pairing = try {
                SharingProtocol.pairing(status, body)
            } catch (e: NotSignedIn) {
                sessions.removeSession(origin)
                throw e
            }
        }
    }

    /**
     * A request to the server at [origin] that returns nothing when it succeeds, such as asking
     * for a password reset code or changing the password, completed by [finish]. If the session
     * it uses has ended, this device forgets it.
     */
    inner class Acknowledged internal constructor(private val origin: String, request: HttpRequest) : Exchange(request, false) {
        override fun apply(status: Int, body: String) {
            try {
                SharingProtocol.acknowledged(status, body)
            } catch (e: NotSignedIn) {
                sessions.removeSession(origin)
                throw e
            }
        }
    }

    /** Ending a session on a server, which this device has already forgotten. Its response does not matter. */
    inner class SignOut internal constructor(request: HttpRequest) : Exchange(request, false) {
        override fun apply(status: Int, body: String) {}
    }

    /** Attachment of a shared checklist under the current checklist, completed by [finish]. */
    inner class Attach internal constructor(
        private val link: String,
        private val parent: Item,
        private val view: Subscription?,
        request: HttpRequest,
    ) : Exchange(request) {
        override fun apply(status: Int, body: String) {
            val snapshot = SharingProtocol.snapshot(status, body)
            val root = sharing().open(model.root, link, snapshot)!!
            if (view == null) {
                sharing().attach(parent, root)
            } else if (!parent.hasKid(root)) {
                if (!sharing().canLink(view, parent, root)) throw Item.Warning(CANNOT_LINK)
                sharing().queueEdit(view, SyncEdit.add(randomId(), parent.id(), root.id(), randomId()))
            }
            if (position.current() === parent) position.moveDownTo(root)
        }
    }

    private fun sharing(): Sharing = model.sharing()

    /** Throw Item.Warning if a request to the server is in progress. */
    private fun checkIdle() {
        if (busy) throw Item.Warning("Sharing is busy. Try again shortly.")
    }

    /** Return whether [item] is the Shared item, which shows the lists the user has shared or added to it. */
    fun isFolder(item: Item): Boolean = sharing().isFolder(item)

    /** Stop showing the Shared item, keeping the view on an item that still exists. Return whether it was removed. */
    private fun dissolveFolder(): Boolean {
        val removed = sharing().dissolveFolder(model.root)
        if (removed) position.reconcileSharedChanges()
        return removed
    }

    /** Return whether [item] is part of a shared checklist. */
    fun isShared(item: Item): Boolean = sharing().subscription(item) != null

    /** Return the subscription through which the user reached [item], which must be shared. */
    private fun view(item: Item): Subscription =
        position.sharingView(item) ?: throw Item.Warning("The shared item is no longer available.")

    /** Return the token of the session with the server of the shared checklists, or null if there is none. */
    fun sessionToken(): String? = sharing().home()?.let { sessions.token(it) }

    /** Return the token of the session with the server of the shared checklists, or throw SignInRequired. */
    private fun requireSession(): String {
        val home = sharing().home() ?: throw Item.Warning("Open or share a list first.")
        return sessions.token(home) ?: throw SignInRequired(home)
    }

    /**
     * Return the email address of the account signed in to on the server at the address
     * [server], or null if there is none or the address is invalid.
     */
    fun signedIn(server: String): String? = try {
        val origin = SharingProtocol.origin(server)
        if (sessions.token(origin) == null) null else sessions.email(origin)
    } catch (e: SharingException) {
        null
    }

    /** Sign in to the server at the address [server] with [email] and [password]. */
    @Throws(SharingException::class)
    fun signIn(server: String, email: String, password: String): SignIn {
        val origin = SharingProtocol.origin(server)
        return SignIn(origin, SharingProtocol.signIn(origin, email.trim(), password))
    }

    /** Start signing up on the server at the address [server]; then confirm with [confirm]. */
    @Throws(SharingException::class)
    fun signUp(server: String, email: String, password: String): SignUp =
        SignUp(SharingProtocol.signUp(SharingProtocol.origin(server), email.trim(), password))

    /** Confirm the sign-up of [email] on the server at the address [server] with [code], and sign in. */
    @Throws(SharingException::class)
    fun confirm(server: String, email: String, code: String): SignIn {
        val origin = SharingProtocol.origin(server)
        return SignIn(origin, SharingProtocol.confirm(origin, email.trim(), code.trim()))
    }

    /** Ask the server at the address [server] to email a password reset code to [email], for [resetPassword]. */
    @Throws(SharingException::class)
    fun forgotPassword(server: String, email: String): Acknowledged {
        val origin = SharingProtocol.origin(server)
        return Acknowledged(origin, SharingProtocol.forgotPassword(origin, email.trim()))
    }

    /**
     * Set the password of the account of [email] on the server at the address [server] to
     * [password] with the reset [code] that the server emailed, which signs out its other devices
     * and signs in here.
     */
    @Throws(SharingException::class)
    fun resetPassword(server: String, email: String, code: String, password: String): SignIn {
        val origin = SharingProtocol.origin(server)
        return SignIn(origin, SharingProtocol.resetPassword(origin, email.trim(), code.trim(), password))
    }

    /**
     * Return a request that changes the password of the account signed in to on the server at the
     * address [server] from [current] to [password], or null if none is signed in.
     */
    @Throws(SharingException::class)
    fun changePassword(server: String, current: String, password: String): Acknowledged? {
        val origin = SharingProtocol.origin(server)
        val token = sessions.token(origin) ?: return null
        return Acknowledged(origin, SharingProtocol.changePassword(origin, token, current, password))
    }

    /** Sign in to the server at the address [server] with a pairing [code] from a device that is signed in. */
    @Throws(SharingException::class)
    fun signInWithCode(server: String, code: String): SignIn {
        val origin = SharingProtocol.origin(server)
        return SignIn(origin, SharingProtocol.redeem(origin, code.trim()))
    }

    /**
     * Return a request for a pairing code, with which another device signs in to the account
     * signed in to on the server at the address [server], or null if none is.
     */
    @Throws(SharingException::class)
    fun pair(server: String): Pair? {
        val origin = SharingProtocol.origin(server)
        val token = sessions.token(origin) ?: return null
        return Pair(origin, SharingProtocol.pair(origin, token))
    }

    /** Return a request for the account signed in to on the server at the address [server], or null if there is none. */
    @Throws(SharingException::class)
    fun account(server: String): AccountCheck? {
        val origin = SharingProtocol.origin(server)
        val token = sessions.token(origin) ?: return null
        return AccountCheck(origin, SharingProtocol.account(origin, token))
    }

    /**
     * Sign out of the server at the address [server]: forget the session here, and return a
     * request that ends it on the server, or null if there was none.
     */
    @Throws(SharingException::class)
    fun signOut(server: String): SignOut? {
        val origin = SharingProtocol.origin(server)
        val token = sessions.token(origin) ?: return null
        sessions.removeSession(origin)
        if (sharing().folder?.origin == origin) dissolveFolder()
        return SignOut(SharingProtocol.signOut(origin, token))
    }

    // Navigation

    /** Show [item], a child of the current item, finishing any edit. */
    fun open(item: Item) {
        finishEditing()
        position.moveDownTo(item)
    }

    /** Show the parent through which the current item was reached. Requires that the current item is not the root. */
    fun up() {
        finishEditing()
        position.moveUp()
    }

    // Completion

    /**
     * Respond to a tap on the check box of [item], a child of the current item: show it if it has
     * incomplete descendants, and otherwise toggle whether it is complete. A completed shared item
     * that is removed when complete asks again for its removal. Return whether the view moved to [item].
     */
    fun tap(item: Item): Boolean {
        if (item.hasIncompleteKids() || isFolder(item)) {
            open(item)
            return true
        }
        val completed = (isShared(item) && item.removeWhenComplete() && item.isComplete()) || !item.isComplete()
        setCompleted(item, completed)
        return false
    }

    /** Set whether [item] is complete: locally, or through the shared action queue if it is shared. Shared and annotations have no completion. */
    fun setCompleted(item: Item, completed: Boolean) {
        if (isFolder(item) || item.isAnnotation()) return
        if (isShared(item)) sharing().checkOff(position.sharingView(item), item, completed)
        else position.setCompleted(item, completed, MilliDate(currentTimeMillis()))
    }

    // Editing

    /**
     * Add a new child to the current item, removed when complete if [oneShot]. A shared item needs
     * [name], which must not be blank, and a signed-in user. A private item is named [name], or if
     * [name] is null, is left unnamed with an edit started on it.
     */
    @Throws(Item.Warning::class)
    fun newItem(oneShot: Boolean, name: String?) {
        finishEditing()
        val parent = position.current()
        if (isFolder(parent)) throw Item.Warning(FOLDER_ONLY_SHARED)
        if (isShared(parent)) {
            val trimmed = name?.trim() ?: ""
            if (trimmed.isEmpty()) throw Item.Warning("Enter a name for the new item.")
            requireSession()
            sharing().queueEdit(
                view(parent), SyncEdit.create(randomId(), randomId(), parent.id(), randomId(), trimmed, "", null, oneShot),
            )
            return
        }
        val item = position.createKid()
        if (oneShot) item.setRemoveOnFulfill(true)
        position.setCompleted(item, false, MilliDate(currentTimeMillis()))
        if (name == null) position.startEditing(item) else position.setName(item, name)
    }

    /**
     * Add an annotation named [name], which must not be blank, to the current item: through the
     * shared queue, with a signed-in user, if the current item is shared.
     */
    @Throws(Item.Warning::class)
    fun newAnnotation(name: String) {
        finishEditing()
        val parent = position.current()
        if (isFolder(parent)) throw Item.Warning(FOLDER_ONLY_SHARED)
        val trimmed = name.trim()
        if (trimmed.isEmpty()) throw Item.Warning("Enter a name for the annotation.")
        if (isShared(parent)) {
            requireSession()
            sharing().queueEdit(
                view(parent), SyncEdit.create(randomId(), randomId(), parent.id(), randomId(), trimmed, "", null, false, true),
            )
            return
        }
        position.setName(position.createKid(true), trimmed)
    }

    /** Start editing the name of [item], a private child of the current item, in place. */
    @Throws(Item.Warning::class)
    fun startEditing(item: Item) {
        finishEditing()
        if (isShared(item)) throw Item.Warning("Rename shared items with a name change.")
        position.startEditing(item)
    }

    /** Return the item whose name is being edited in place, or null if none is. */
    fun editedItem(): Item? = if (position.isEditing()) position.editItem() else null

    /** Finish the edit in place, if any, naming the item [name], or keeping its name if [name] is null. */
    fun finishEditing(name: String? = null) {
        val item = editedItem() ?: return
        position.finishEditing(name ?: item.name())
    }

    /** Rename [item]: locally, or through the shared queue, which needs a signed-in user if the name grows. */
    @Throws(Item.Warning::class)
    fun rename(item: Item, name: String) {
        editText(item, "name", item.name(), name)
    }

    /** Set the note of the current item, as [rename] does for names. */
    @Throws(Item.Warning::class)
    fun setNote(note: String) {
        val item = position.current()
        editText(item, "note", item.note(), note)
    }

    private fun editText(item: Item, field: String, before: String, after: String) {
        if (after == before) return
        if (!isShared(item)) {
            if (field == "name") position.setName(item, after) else position.setNote(after)
            return
        }
        if (WireJson.textBytes(after) > WireJson.textBytes(before)) requireSession()
        sharing().queueEdit(view(item), SyncEdit.content(randomId(), item.id(), field, before, after))
    }

    /**
     * Set the due date of the current item to [after], in milliseconds since the Unix epoch, or clear
     * it if [after] is null. [before] is the due date the user saw, which a shared change records.
     */
    @Throws(Item.Warning::class)
    fun setDueDate(before: Long?, after: Long?) {
        val item = position.current()
        if (SyncEdit.sameDue(before, after)) return
        if (isShared(item)) sharing().queueEdit(view(item), SyncEdit.due(randomId(), item.id(), before, after))
        else position.setDate(after?.let { MilliDate(it) })
    }

    // Selection

    /** Return whether [item] is selected. */
    fun isSelected(item: Item): Boolean = position.copyBuffer().contains(item)

    /** Return the number of selected items. */
    fun selectionSize(): Int = position.copyBuffer().size

    /** Select [item] if it is not selected, and otherwise deselect it. */
    fun toggleSelected(item: Item) {
        finishEditing()
        if (!position.copyBuffer().remove(item)) position.extendCopy(item)
    }

    /** Select every child of the current item that is not an annotation. */
    fun selectAll() {
        finishEditing()
        for (item in position.current()) if (!item.isAnnotation()) position.extendCopy(item)
    }

    /** Return the items whose names contain [text], ignoring case, in outline order, as Position.search finds them. */
    fun search(text: String): List<Item> = position.search(text)

    /**
     * Show the list that contains the next item whose name contains [text], as Position.nextMatch
     * chooses it, marking it as found. Throws Item.Warning if none does.
     */
    @Throws(Item.Warning::class)
    fun goToMatch(text: String) {
        finishEditing()
        val next = position.nextMatch(text) ?: throw Item.Warning("No item's name contains \"${text.trim()}\".")
        position.showFound(next)
    }

    /** Select exactly the items whose names contain [text], ignoring case. Throws Item.Warning if none does. */
    @Throws(Item.Warning::class)
    fun selectMatches(text: String) {
        finishEditing()
        val matches = search(text)
        if (matches.isEmpty()) throw Item.Warning("No item's name contains \"${text.trim()}\".")
        position.select(matches)
    }

    /** Deselect everything. */
    fun clearSelection() {
        finishEditing()
        position.stopCopying()
    }

    /**
     * Add the selected items as children of the current item, as shared links if it is shared. In
     * Shared, they must be shared items, which then appear there on every device the user signs in to.
     */
    @Throws(Item.Warning::class)
    fun paste() {
        finishEditing()
        val parent = position.current()
        if (position.copyBuffer().any { isFolder(it) }) throw Item.Warning("Shared can't be added to other lists.")
        if (isFolder(parent)) {
            sharing().addToFolder(ArrayList(position.copyBuffer()))
            sharedDue = true
            return
        }
        if (!isShared(parent)) {
            position.doCopy()
            return
        }
        val subscription = view(parent)
        val children = ArrayList(position.copyBuffer())
        for (child in children) {
            if (!sharing().canLink(subscription, parent, child)) throw Item.Warning(CANNOT_LINK)
        }
        requireSession()
        for (child in children) {
            if (!parent.hasKid(child)) {
                sharing().queueEdit(subscription, SyncEdit.add(randomId(), parent.id(), child.id(), randomId()))
            }
        }
    }

    /** Set whether each selected item is complete. */
    fun setSelectedCompleted(completed: Boolean) {
        finishEditing()
        for (item in ArrayList(position.copyBuffer())) setCompleted(item, completed)
    }

    /**
     * Remove [children] from the current item: through the shared queue if it is shared, and
     * otherwise locally. Unless [confirmed], a local removal that would lose shared children or
     * pending shared edits throws Position.SharedRemovalWarning instead.
     */
    @Throws(Item.Warning::class)
    fun remove(children: Collection<Item>, confirmed: Boolean) {
        finishEditing()
        val parent = position.current()
        val subscription = position.sharingView(parent)
        if (children.any { isFolder(it) }) throw Item.Warning("Shared can't be removed. Sign out to remove it.")
        if (subscription == null) {
            val lists = if (isFolder(parent)) sharing().folderLists(children) else emptyList()
            position.removeKids(children, confirmed)
            if (lists.isNotEmpty()) {
                sharing().noteRemovedFromFolder(lists)
                sharedDue = true
            }
            return
        }
        for (child in children) {
            if (!parent.hasKid(child)) continue
            for (link in parent.linkIds(child)) sharing().queueEdit(subscription, SyncEdit.remove(randomId(), parent.id(), link))
        }
    }

    /** Remove the selected items from the current item, as [remove] does. */
    @Throws(Item.Warning::class)
    fun removeSelected(confirmed: Boolean) {
        remove(ArrayList(position.copyBuffer()), confirmed)
    }

    /** Show the current item's children sorted by [order] on this device, or in the order added if already sorted so. */
    fun sort(order: SortOrder) {
        finishEditing()
        position.setSortOrder(if (position.current().sortOrder() == order) null else order)
    }

    /** Toggle whether the current item shows its completed children. */
    fun toggleShowCompleted() {
        finishEditing()
        position.toggleShowCompleted()
    }

    /** Toggle whether the current item shows its children's descendants indented under them, on this device. */
    fun toggleShowSubitems() {
        finishEditing()
        position.toggleShowSubitems()
    }

    /** Show the last item of [route], an outline row's route from the current item. */
    fun openAt(route: List<Item>) {
        finishEditing()
        position.moveDownAlong(route)
    }

    /**
     * Respond to a tap on the check box of the last item of [route], an outline row's route from
     * the current item, as [tap] does for a child: show it if it has incomplete descendants, and
     * otherwise toggle whether it is complete. Return whether the view moved to it.
     */
    fun tapAt(route: List<Item>): Boolean {
        val item = route.last()
        if (item.hasIncompleteKids() || isFolder(item)) {
            openAt(route)
            return true
        }
        return tap(item)
    }

    /**
     * Start editing the name of the last item of [route], an outline row's route from the current
     * item, in place, showing its list first if that is not the current item.
     */
    @Throws(Item.Warning::class)
    fun startEditingAt(route: List<Item>) {
        finishEditing()
        val item = route.last()
        if (isShared(item)) throw Item.Warning("Rename shared items with a name change.")
        position.moveDownAlong(route.dropLast(1))
        position.startEditing(item)
    }

    /**
     * Remove the last item of [route], an outline row's route from the current item, from the list
     * it is shown in, as [remove] does for children of the current item.
     */
    @Throws(Item.Warning::class)
    fun removeAt(route: List<Item>, confirmed: Boolean) {
        finishEditing()
        position.within(route.dropLast(1)) { remove(listOf(route.last()), confirmed) }
    }

    // Files

    /** Return the state to save on this device, as JSON text. */
    fun save(): String = StorageJson.model(model).toString()

    /** Return an export of the current item as the indented JSON text of a file: a full backup from the root, and otherwise a checklist. */
    fun export(): String {
        finishEditing()
        val item = position.current()
        val copy = item.copyChecklist()
        val json = if (item.isRoot()) StorageJson.model(Model(copy)) else StorageJson.checklist(copy)
        return pretty.encodeToString(JsonElement.serializer(), json)
    }

    /**
     * Read the exported file [text] for import into the current item, which must be private.
     * Return a full backup as a Model, and otherwise the checklist's root Item. The result has new
     * item IDs and no sharing state.
     */
    @Throws(Item.Warning::class)
    fun readImport(text: String): Any {
        if (isShared(position.current()) || isFolder(position.current())) throw Item.Warning("Open a private list to import a file.")
        finishEditing()
        try {
            val json = Json.parseToJsonElement(text) as? JsonObject ?: throw JsonFormatException("Expected a JSON object.")
            return if (StorageJson.isModel(json)) Model(StorageJson.model(json).root.copyChecklistForImport())
            else StorageJson.checklist(json).copyChecklistForImport()
        } catch (e: JsonFormatException) {
            throw Item.Warning("This is not a MultiList file. " + (e.message ?: ""))
        } catch (e: kotlinx.serialization.SerializationException) {
            throw Item.Warning("This is not a MultiList file.")
        }
    }

    /** Add the top-level checklists of [backup], from [readImport], to the current item. */
    fun addBackup(backup: Model) {
        position.importChecklists(backup)
    }

    /** Add [checklist], from [readImport], as a child of the current item. */
    fun addChecklist(checklist: Item) {
        position.addKid(checklist)
    }

    /** Replace the checklists with [backup], from [readImport], showing its root. */
    fun restore(backup: Model) {
        model = backup
        position = Position(backup)
    }

    // Sharing

    /** Return the server address to suggest for publishing: the established server, or else [last], the last one used. */
    fun publishingServer(last: String?): String = sharing().home() ?: last ?: ""

    /** Return the origin of the server this device shares with, or null if it has none yet. */
    fun server(): String? = sharing().home()

    /**
     * Stop following every shared list and forget the server, so that lists can be shared with
     * another. The lists stay here as private lists. Return the server forgotten, or null if there
     * was none. Throws Item.Warning if a request is in progress or edits are waiting to be sent.
     */
    @Throws(Item.Warning::class)
    fun disconnect(): String? {
        checkIdle()
        finishEditing()
        val server = sharing().disconnect()
        dissolveFolder()
        return server
    }

    /** Return the share link of the current item if it is published, and otherwise null. */
    fun publishedLink(): String? = sharing().publishedRoot(position.current())?.url

    /**
     * Publish the current item, which must not already be published. A shared item gets its own
     * link on its server; a private one is published on the server at [server]. Either needs a
     * signed-in user, or throws SignInRequired.
     */
    @Throws(Item.Warning::class, SharingException::class)
    fun publish(server: String): Publish {
        checkIdle()
        finishEditing()
        val item = position.current()
        if (publishedLink() != null) throw Item.Warning("This list is already shared.")
        if (isFolder(item)) throw Item.Warning(FOLDER_NOT_SHARED)
        if (isShared(item)) {
            val home = sharing().home()!!
            val link = SharingProtocol.link(home, item.id())
            return Publish(link, home, SharingProtocol.publishExisting(link, requireSession())) { snapshot ->
                sharing().open(model.root, link, snapshot)?.let { sharing().noteShared(it) }
            }
        }
        if (item === model.root) throw Item.Warning("Open the list you want to share.")
        val site = SharingProtocol.origin(server)
        sharing().checkServer(site)
        val token = sessions.token(site) ?: throw SignInRequired(site)
        val local = sharing().preparePublish(item)
        val link = SharingProtocol.link(site, item.id())
        return Publish(link, site, SharingProtocol.publish(link, token, local.snapshot)) { snapshot ->
            sharing().acceptPublication(link, local, snapshot)
            sharing().noteShared(item)
        }
    }

    /**
     * Attach the shared list at the share link [input] under the current item, and show it. Under a
     * shared item, the link is queued for the server, so everyone who shares that item sees it.
     */
    @Throws(Item.Warning::class, SharingException::class)
    fun attach(input: String): Attach {
        checkIdle()
        finishEditing()
        val parent = position.current()
        if (isFolder(parent)) throw Item.Warning(FOLDER_ONLY_SHARED)
        val view = if (isShared(parent)) view(parent) else null
        val link = SharingProtocol.canonicalLink(input)
        sharing().checkServer(SharingProtocol.originOfLink(link))
        if (view != null) requireSession()
        return Attach(link, parent, view, SharingProtocol.fetch(link))
    }

    /** Note that the user interacted with the app at [now], a monotonic time in milliseconds, so that syncing resumes promptly. */
    fun interacted(now: Long) {
        cadence.interacted(now)
    }

    /**
     * Return the delay in milliseconds, as of [now], a monotonic time, until the next automatic
     * sync, or null if none is due because nothing shared is in view.
     */
    fun automaticSyncDelay(now: Long): Long? =
        if (sharing().subscriptionsInView(position.current()).isEmpty() && !folderInView()) null else cadence.delay(now)

    /** Return whether the Shared item, if there is one, is the current item or one of its children. */
    private fun folderInView(): Boolean {
        val folder = sharing().folder?.item ?: return false
        return position.current() === folder || position.current().hasKid(folder)
    }

    /**
     * Start syncing at [now], a monotonic time in milliseconds: every shared checklist if [manual],
     * since the user asked, and otherwise those in view, if an automatic sync is due. Return the
     * run, or null if there is nothing to sync now. Pending edits should be saved before the run's
     * requests are sent.
     */
    @Throws(Item.Warning::class)
    fun startSync(manual: Boolean, now: Long): SyncRun? {
        if (busy) {
            if (manual) throw Item.Warning("Sync is already in progress.")
            return null
        }
        if (!manual && cadence.delay(now) > 0) return null
        val eligible = if (manual) sharing().subscriptions() else sharing().subscriptionsInView(position.current())
        val requests = sharing().syncPlan(eligible, SYNC_LIMIT)
        // Signed in before Shared existed, or Shared was lost with a restored backup: add it.
        val home = sharing().home()
        if (home != null && sessions.token(home) != null && sharing().createFolder(model.root, home)) sharedDue = true
        val folderDue = manual || sharedDue || (folderInView() && (lastShared == null || now - lastShared!! >= SHARED_INTERVAL))
        val shared = SharedLists.plan(sharing(), sessionToken(), folderDue)
        if (requests.isEmpty() && shared == null) {
            if (manual) throw Item.Warning("No shared lists yet.")
            return null
        }
        cadence.attempted(now)
        if (shared != null) {
            lastShared = now
            sharedDue = false
        }
        busy = true
        return SyncRun(requests, sessionToken(), shared)
    }

    /**
     * Apply the results of [run], from [startSync], and keep the view on an item that still exists.
     * If the server did not accept the session, forget it, so that later syncs go without one.
     */
    fun finishSync(run: SyncRun): SyncReport {
        busy = false
        if (run.signedOut) sharing().home()?.let {
            sessions.removeSession(it)
            if (dissolveFolder()) position.reconcileSharedChanges()
        }
        val report = run.finish(sharing(), model.root)
        if (report.changed) position.reconcileSharedChanges()
        return report
    }

    /** Return a description of each edit the server rejected, kept for review. */
    fun drafts(): List<String> {
        val items = model.root.reachableItems().associateBy { it.id() }
        val result = ArrayList<String>()
        for (subscription in sharing().subscriptions()) {
            for (draft in subscription.drafts()) {
                val label = items[draft.target()]?.name() ?: "Unavailable item"
                result.add(
                    when (draft.kind) {
                        SyncEdit.Kind.CREATE -> "New item: " + draft.name
                        SyncEdit.Kind.CONTENT -> label + " — " + draft.field + ": " + draft.after
                        SyncEdit.Kind.DUE -> label + " — due: " + (draft.afterDue?.let { MilliDate(it).toString() } ?: "none")
                        SyncEdit.Kind.ADD -> "Link under $label"
                        SyncEdit.Kind.REMOVE -> "Unlink from $label"
                    },
                )
            }
        }
        return result
    }

    /** Discard the edits kept for review. */
    fun clearDrafts() {
        for (subscription in sharing().subscriptions()) subscription.clearDrafts()
    }

    companion object {
        /** The most pending actions sent in one sync. */
        private const val SYNC_LIMIT = 64

        /** How often an automatic sync updates the Shared item while it is in view, in milliseconds. */
        private const val SHARED_INTERVAL = 60_000L

        private const val FOLDER_NOT_SHARED = "Shared can't be shared itself."
        private const val FOLDER_ONLY_SHARED = "Shared holds only shared items. Share a list, or select shared items and add them here."

        private const val CANNOT_LINK =
            "Only shared items can be added to a shared list, and not inside themselves."

        private val pretty = Json { prettyPrint = true }

        /** Return a workspace for the state saved by [save], or for a new, empty model if [saved] is null. */
        @Throws(JsonFormatException::class)
        fun load(saved: String?, sessions: SessionStore): Workspace {
            if (saved == null) return Workspace(Model(Item()), sessions)
            val json = Json.parseToJsonElement(saved) as? JsonObject ?: throw JsonFormatException("Expected a JSON object.")
            return Workspace(StorageJson.model(json), sessions)
        }
    }
}
