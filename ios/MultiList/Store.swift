// The app's state and actions. The shared core (MultiListCore)
// closely follows what the Android app and the web page do.

import Foundation
import MultiListCore
import Observation
import SwiftUI

/// A message shown over the list: a warning stays until dismissed; a notice goes away by itself.
struct Message: Identifiable, Equatable {
    let id = UUID()
    let text: String
    let warning: Bool
}

/// A text field in a dialog.
struct Field {
    enum Kind { case text, email, password, newPassword, code, url }

    let name: String
    let label: String
    var value = ""
    var kind = Kind.text
}

/// A button that answers a dialog.
struct Choice {
    let value: String
    let label: String
    var primary = false
    var destructive = false
}

/// Dialog answers: the chosen button's value and the fields' values by name.
struct Answer {
    let choice: String
    let values: [String: String]

    func value(_ name: String) -> String { values[name] ?? "" }
}

/// A dialog waiting for an answer. It is answered once: by a choice or with nil if canceled.
@MainActor
final class Dialog: Identifiable {
    let title: String
    let message: String
    let fields: [Field]
    let choices: [Choice]
    let list: [String]
    /// Text for the user to copy or pass on, such as a share link, shown with a share button.
    let shared: String?
    /// If not nil, the message to show for the fields' values by name, which replaces [message] as they change.
    let live: (([String: String]) -> String)?
    private var resume: ((Answer?) -> Void)?

    init(title: String, message: String, fields: [Field], choices: [Choice], list: [String], shared: String?,
         live: (([String: String]) -> String)? = nil, resume: @escaping (Answer?) -> Void) {
        self.title = title
        self.message = message
        self.fields = fields
        self.choices = choices
        self.list = list
        self.shared = shared
        self.live = live
        self.resume = resume
    }

    func answer(_ answer: Answer?) {
        resume?(answer)
        resume = nil
    }
}

/// A file exported for the user to save or send.
struct ExportedFile: Identifiable {
    let id = UUID()
    let url: URL
}

@MainActor
@Observable
final class Store {
    /// How long to wait for the server to answer a request.
    private static let requestTimeout: TimeInterval = 30
    private static let locationKey = "location"
    private static let lastServerKey = "lastServer"

    private let stateFile = StateFile()
    private let sessions = SessionKeychain()
    private let network: URLSession = {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.timeoutIntervalForRequest = Store.requestTimeout
        configuration.requestCachePolicy = .reloadIgnoringLocalAndRemoteCacheData
        return URLSession(configuration: configuration)
    }()

    private var app: CoreApp
    /// What to show for the current item.
    private(set) var view: CoreView
    private(set) var rows: [CoreRow] = []
    /// The current item's annotations, shown under its note.
    private(set) var annotations: [CoreAnnotation] = []
    /// The shared edits that the server rejected.
    private(set) var drafts: [String] = []
    /// The server this iPhone shares lists with, if any.
    private(set) var server: String?
    var messages: [Message] = []
    /// The dialog being shown, if any.
    var dialog: Dialog?
    /// The ID of the row whose name is being edited, if any, and the name as edited so far.
    private(set) var editing: String?
    var nameDraft = ""
    /// The current item's note as edited so far, if it is being edited.
    var noteDraft: String?
    /// A file to offer for saving or sending.
    var exported: ExportedFile?
    /// Whether to show the file picker for importing.
    var importing = false
    private var syncing = false
    private var syncTimer: Task<Void, Never>?
    private var active = true

    init() {
        let sessions = self.sessions
        func newApp(_ saved: String?) throws -> CoreApp {
            try CoreApp(
                saved: saved,
                getToken: { sessions.token($0) },
                getEmail: { sessions.email($0) },
                saveSession: { sessions.save($0, token: $1, email: $2) },
                removeSession: { sessions.remove($0) })
        }
        var problem: String?
        var saved: String?
        do {
            saved = try stateFile.read()
        } catch {
            problem = "The saved lists could not be read: \(messageOf(error))"
        }
        var started: CoreApp
        do {
            started = try newApp(saved)
        } catch {
            // Keep a copy of state this version cannot read instead of discarding it.
            if let saved { stateFile.setAside(saved) }
            problem = "\(messageOf(error)) They were set aside, and MultiList started empty."
            started = try! newApp(nil)
        }
        app = started
        view = started.view()
        // Numbers, or strings of digits when given as a launch argument, such as -location '(0, 2)'.
        if let saved = UserDefaults.standard.array(forKey: Store.locationKey) {
            app.restoreLocation(location: kotlinIntArray(saved.compactMap { ($0 as? NSNumber)?.intValue ?? Int("\($0)") }))
        }
        render()
        if let problem { warn(problem) }
        app.interacted(now: Store.now())
        scheduleSync()
    }

    /// A monotonic time in milliseconds, for the core's sync timing.
    private static func now() -> Double { ProcessInfo.processInfo.systemUptime * 1000 }

    // MARK: Showing

    /// Update what the screens show from the core.
    func render() {
        view = app.view()
        rows = elements(view.rows)
        annotations = elements(view.annotations)
        drafts = elements(app.drafts()).map { $0 as String }
        server = app.server()
    }

    private func persist() {
        UserDefaults.standard.set(elements(app.location()), forKey: Store.locationKey)
        do {
            try stateFile.write(try app.save())
        } catch {
            warn("Could not save the lists on this iPhone: \(messageOf(error))")
        }
    }

    private func show(_ text: String, warning: Bool) {
        messages.removeAll { $0.text == text }
        let message = Message(text: text, warning: warning)
        withAnimation { messages.append(message) }
        if messages.count > 3 { messages.removeFirst(messages.count - 3) }
        if !warning {
            Task {
                try? await Task.sleep(for: .seconds(4))
                dismiss(message)
            }
        }
    }

    func warn(_ text: String) { show(text, warning: true) }
    func notify(_ text: String) { show(text, warning: false) }

    func dismiss(_ message: Message) {
        withAnimation { messages.removeAll { $0.id == message.id } }
    }

    // MARK: Dialogs

    /**
     * Show a dialog, and return the chosen action's value with the fields' values, or nil if it was
     * cancelled. If [live] is not nil, the message is what it returns for the fields' values as they change.
     */
    func ask(_ title: String, _ message: String, fields: [Field] = [], choices: [Choice], list: [String] = [],
             shared: String? = nil, live: (([String: String]) -> String)? = nil) async -> Answer? {
        dialog?.answer(nil)
        return await withCheckedContinuation { continuation in
            dialog = Dialog(title: title, message: message, fields: fields, choices: choices, list: list, shared: shared,
                            live: live) {
                continuation.resume(returning: $0)
            }
        }
    }

    /// Answer [dialog] and stop showing it.
    func close(_ dialog: Dialog, _ answer: Answer?) {
        dialog.answer(answer)
        if self.dialog === dialog { self.dialog = nil }
    }

    private func confirmed(_ message: String, _ action: String) async -> Bool {
        await ask("Are you sure?", message, choices: [Choice(value: "ok", label: action, primary: true, destructive: true)]) != nil
    }

    // MARK: Actions

    /**
     * Run [action], which is told whether the user confirmed it. Ask for confirmation, or for the
     * user to sign in, when the outcome calls for one and run it again; then save and redraw.
     * Return whether the action happened.
     */
    @discardableResult
    func perform(_ action: (Bool) -> CoreOutcome) async -> Bool {
        app.interacted(now: Store.now())
        saveEdits()
        var sure = false
        var outcome = action(sure)
        if let confirm = outcome.confirm {
            if !(await confirmed(confirm, "Remove")) { return false }
            sure = true
            outcome = action(sure)
        }
        if outcome.signInRequired, let origin = outcome.signInOrigin {
            if !(await signIn(origin, reason: outcome.warning)) { return false }
            outcome = action(sure)
        }
        if let warning = outcome.warning {
            warn(warning)
            render()
            return false
        }
        persist()
        render()
        scheduleSync()
        return true
    }

    /// Run an action that cannot need confirmation or a sign-in.
    func act(_ action: @escaping () -> CoreOutcome) {
        Task { await perform { _ in action() } }
    }

    /**
     * Apply the note or name being edited, if any, so that an action that changes what is shown
     * does not lose it or apply it to another item. Return whether it changed anything.
     */
    @discardableResult
    private func saveEdits() -> Bool {
        var changed = false
        if let draft = noteDraft {
            noteDraft = nil
            if draft != view.note {
                let outcome = app.setNote(note: draft)
                if let warning = outcome.warning { warn(warning) } else { changed = true }
            }
        }
        if let key = editing {
            editing = nil
            let name = nameDraft.trimmingCharacters(in: .whitespacesAndNewlines)
            if !name.isEmpty, name != rows.first(where: { $0.key == key })?.name {
                let outcome = app.rename(key: key, name: name)
                if let warning = outcome.warning { warn(warning) } else { changed = true }
            }
        }
        return changed
    }

    /// Apply the note or name being edited, if any.
    func commitEdits() {
        if saveEdits() {
            persist()
            scheduleSync()
        }
        render()
    }

    /// Start editing the name of [row] in place.
    func startEditing(_ row: CoreRow) {
        commitEdits()
        nameDraft = row.name
        editing = row.key
    }

    /// Stop editing a name in place without changing it.
    func cancelEditing() {
        editing = nil
    }

    func open(_ row: CoreRow) { act { self.app.open(key: row.key) } }
    func open(_ annotation: CoreAnnotation) { act { self.app.open(key: annotation.key) } }
    func up() { act { self.app.up() } }
    func tap(_ row: CoreRow) { act { self.app.tap(key: row.tapKey) } }
    func toggleSelected(_ row: CoreRow) { act { self.app.toggleSelected(key: row.key) } }
    func remove(_ row: CoreRow) { Task { await perform { self.app.remove(key: row.key, confirmed: $0) } } }
    func setDue(_ due: Date?) {
        let shown = view.due
        act { self.app.setDueDate(before: shown, after: kotlinMillis(due)) }
    }
    func sortByName() { act { self.app.sortByName() } }
    func sortByDate() { act { self.app.sortByDate() } }
    func toggleShowCompleted() { act { self.app.toggleShowCompleted() } }
    func toggleShowSubitems() { act { self.app.toggleShowSubitems() } }
    func selectAll() { act { self.app.selectAll() } }

    /// The text last searched for, offered again the next time.
    private var lastSearch = ""

    /// Describe how many items on this iPhone have names that contain [text], and which of them is shown.
    private func searchSummary(_ text: String) -> String {
        if text.trimmingCharacters(in: .whitespaces).isEmpty { return "Type part of an item's name." }
        let count = Int(app.searchCount(text: text))
        if count == 0 { return "No items match." }
        let shown = Int(app.shownMatch(text: text))
        if count == 1 { return shown > 0 ? "1 item matches. It is the one shown." : "1 item matches." }
        return shown > 0 ? "\(count) items match. Showing \(shown) of \(count); Go shows the next." : "\(count) items match."
    }

    /**
     * Ask for part of an item's name, showing how many items match as it is typed, and then show
     * the list of the next match, or select all the matches.
     */
    func search() async {
        guard let answer = await ask("Find items", searchSummary(lastSearch),
            fields: [Field(name: "text", label: "Name contains", value: lastSearch)],
            choices: [Choice(value: "select", label: "Select"), Choice(value: "go", label: "Go", primary: true)],
            live: { [weak self] values in self?.searchSummary(values["text"] ?? "") ?? "" }) else { return }
        lastSearch = answer.value("text")
        let text = lastSearch
        if answer.choice == "select" {
            _ = await perform { _ in self.app.selectMatches(text: text) }
        } else {
            _ = await perform { _ in self.app.goToMatch(text: text) }
        }
    }
    func clearSelection() { act { self.app.clearSelection() } }
    func paste() { act { self.app.paste() } }
    func setSelectedCompleted(_ completed: Bool) { act { self.app.setSelectedCompleted(completed: completed) } }
    func removeSelected() { Task { await perform { self.app.removeSelected(confirmed: $0) } } }

    /// Add an item named [name], removed when complete if [oneShot]. Return whether it was added.
    func newItem(_ name: String, oneShot: Bool) async -> Bool {
        await perform { _ in self.app.doNewItem(oneShot: oneShot, name: name) }
    }

    // MARK: Networking

    private struct Response {
        let status: Int
        let body: String
    }

    private struct SendError: LocalizedError {
        let errorDescription: String?
    }

    /// Send a request that the core asks for, and return the response. Throws if the server cannot be reached.
    private func send(_ request: CoreRequest) async throws -> Response {
        guard let url = URL(string: request.url), let scheme = url.scheme, let host = url.host else {
            throw SendError(errorDescription: "\(request.url) is not a server address.")
        }
        let origin = "\(scheme)://\(host)" + (url.port.map { ":\($0)" } ?? "")
        var message = URLRequest(url: url, timeoutInterval: Store.requestTimeout)
        message.httpMethod = request.method
        if let body = request.body {
            message.setValue("application/json", forHTTPHeaderField: "Content-Type")
            message.httpBody = Data(body.utf8)
        }
        if let token = request.authorization {
            message.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        }
        do {
            let (data, response) = try await network.data(for: message)
            return Response(status: (response as? HTTPURLResponse)?.statusCode ?? 0, body: String(decoding: data, as: UTF8.self))
        } catch let error as URLError where error.code == .timedOut {
            throw SendError(errorDescription: "\(origin) did not answer within \(Int(Store.requestTimeout)) seconds. Try again later.")
        } catch {
            throw SendError(errorDescription: "Could not reach \(origin). Check the connection and try again.")
        }
    }

    // MARK: Accounts

    /// Send a started account request, and return what it found, or nil after warning if it failed.
    private func account(_ started: CoreAccountStart) async -> CoreAccountResult? {
        if let warning = started.warning {
            warn(warning)
            return nil
        }
        guard let pending = started.pending else { return nil }
        let result: CoreAccountResult
        do {
            let response = try await send(pending.request)
            result = try pending.finish(status: Int32(response.status), body: response.body)
        } catch {
            pending.abandon()
            warn(messageOf(error))
            return nil
        }
        if let warning = result.warning {
            warn(warning)
            return nil
        }
        // Signing in adds Shared, which the next sync fills with the lists the account has shared.
        persist()
        render()
        scheduleSync()
        return result
    }

    /// Describe a number of bytes for the user.
    private func size(_ bytes: Double) -> String {
        ByteCountFormatter.string(fromByteCount: Int64(bytes), countStyle: .file)
    }

    /**
     * Ask the user to sign in to the server at [origin], or to sign up, explaining why with
     * [reason], and return whether they signed in.
     */
    func signIn(_ origin: String, reason: String? = nil, email: String? = nil) async -> Bool {
        let known = email ?? sessions.email(origin) ?? ""
        guard let answer = await ask("Sign in", reason ?? "Sign in to share lists and add to them.", fields: [
            Field(name: "email", label: "Email address", value: known, kind: .email),
            Field(name: "password", label: "Password", kind: .password),
        ], choices: [
            Choice(value: "signup", label: "Create an account"),
            Choice(value: "forgot", label: "Forgot password"),
            Choice(value: "code", label: "Use a code"),
            Choice(value: "signin", label: "Sign in", primary: true),
        ]) else { return false }
        switch answer.choice {
        case "signup": return await signUp(origin, email: answer.value("email"))
        case "forgot": return await resetPassword(origin, email: answer.value("email"))
        case "code": return await signInWithCode(origin)
        default: break
        }
        let email = answer.value("email").trimmingCharacters(in: .whitespaces)
        guard let result = await account(app.signIn(server: origin, email: email, password: answer.value("password"))) else {
            return await signIn(origin, reason: reason, email: email)
        }
        notify("Signed in as \(result.email ?? email).")
        return true
    }

    /// Ask for a pairing code from a device signed in to the server at [origin], and return whether it signed in.
    private func signInWithCode(_ origin: String) async -> Bool {
        while true {
            guard let answer = await ask("Sign in with a code", "On a device that is signed in, choose Account…, then "
                + "Sign in on another device, and enter the code it shows.",
                fields: [Field(name: "code", label: "Code", kind: .code)],
                choices: [Choice(value: "signin", label: "Sign in", primary: true)]) else { return false }
            if let result = await account(app.signInWithCode(server: origin, code: answer.value("code"))) {
                notify("Signed in as \(result.email ?? "").")
                return true
            }
        }
    }

    /**
     * Ask the server at [origin] to email a password reset code to an address, starting from
     * [email], then ask for the code and a new password, and return whether the user signed in with it.
     */
    private func resetPassword(_ origin: String, email: String = "") async -> Bool {
        guard let answer = await ask("Reset password", "Enter the email address of your account, and you will be emailed "
            + "a code for choosing a new password.",
            fields: [Field(name: "email", label: "Email address", value: email, kind: .email)],
            choices: [Choice(value: "send", label: "Send code", primary: true)]) else { return false }
        let address = answer.value("email").trimmingCharacters(in: .whitespaces)
        guard await account(app.forgotPassword(server: origin, email: address)) != nil else { return false }
        while true {
            guard let reset = await ask("Choose a new password", "If an account uses \(address), a code is on its way to it. "
                + "It can take a minute to arrive; check any spam folder too. Resetting your password signs you out on "
                + "your other devices.", fields: [
                Field(name: "code", label: "Code", kind: .code),
                Field(name: "password", label: "New password, at least 8 characters", kind: .newPassword),
            ], choices: [Choice(value: "reset", label: "Reset password", primary: true)]) else { return false }
            if let result = await account(app.resetPassword(server: origin, email: address, code: reset.value("code"),
                password: reset.value("password"))) {
                notify("Your password is reset. You are signed in as \(result.email ?? address).")
                return true
            }
        }
    }

    /// Ask for the current password and a new one for the account signed in to on the server at [origin], and change it.
    private func changePassword(_ origin: String) async {
        while true {
            guard let answer = await ask("Change password", "Your other devices stay signed in.", fields: [
                Field(name: "current", label: "Current password", kind: .password),
                Field(name: "password", label: "New password, at least 8 characters", kind: .newPassword),
            ], choices: [Choice(value: "change", label: "Change password", primary: true)]) else { return }
            if await account(app.changePassword(server: origin, current: answer.value("current"),
                password: answer.value("password"))) != nil {
                notify("Your password is changed.")
                return
            }
            if app.signedIn(server: origin) == nil { return }
        }
    }

    /// Show a pairing code that signs another device in to the account signed in to on the server at [origin].
    private func pairDevice(_ origin: String) async {
        guard let result = await account(app.pair(server: origin)) else { return }
        let minutes = result.minutes?.intValue ?? 10
        _ = await ask("Sign in on another device", "On the other device, choose Sign in, then Use a code, and enter "
            + "this code within \(minutes) minutes. It works once.\n\n\(result.code ?? "")",
            choices: [Choice(value: "done", label: "Done", primary: true)])
    }

    /// Ask for an email address and password for a new account on the server at [origin], and return whether they signed in.
    private func signUp(_ origin: String, email: String = "") async -> Bool {
        guard let answer = await ask("Create an account", "Create an account on \(origin) to share lists.", fields: [
            Field(name: "email", label: "Email address", value: email, kind: .email),
            Field(name: "password", label: "Password, at least 8 characters", kind: .newPassword),
        ], choices: [Choice(value: "signup", label: "Create account", primary: true)]) else { return false }
        let address = answer.value("email").trimmingCharacters(in: .whitespaces)
        guard let started = await account(app.signUp(server: origin, email: address, password: answer.value("password"))) else {
            return await signUp(origin, email: address)
        }
        // A server that is not set up to send email returns the confirmation code to the app.
        let shown = started.code.map { "This server is not set up to send email, so here is your confirmation code: \($0)" }
            ?? "Enter the code emailed to \(address). It can take a minute to arrive; check any spam folder too."
        while true {
            guard let confirmation = await ask("Confirm your email address", shown,
                fields: [Field(name: "code", label: "Confirmation code", value: started.code ?? "", kind: .code)],
                choices: [Choice(value: "confirm", label: "Confirm", primary: true)]) else { return false }
            if let result = await account(app.confirm(server: origin, email: address, code: confirmation.value("code"))) {
                notify("Welcome! You are signed in as \(result.email ?? address).")
                return true
            }
        }
    }

    /// Return the origin of the server that lists from this iPhone are shared on: its server, or
    /// else one that the user enters, explaining why with [message]. Return nil if cancelled.
    private func chooseServer(_ title: String, _ message: String, action: String) async -> String? {
        if let server = app.server() { return server }
        let last = UserDefaults.standard.string(forKey: Store.lastServerKey) ?? ""
        guard let answer = await ask(title, message,
            fields: [Field(name: "server", label: "Server address", value: last, kind: .url)],
            choices: [Choice(value: "ok", label: action, primary: true)]) else { return nil }
        do {
            let origin = try SharingProtocol.shared.origin(input: answer.value("server"))
            UserDefaults.standard.set(origin, forKey: Store.lastServerKey)
            return origin
        } catch {
            warn(messageOf(error))
            return nil
        }
    }

    /// Show the account signed in to on this iPhone's server, offering to sign out; or offer to sign in.
    func showAccount() async {
        guard let origin = await chooseServer("Account", "Enter the address of the server where you share lists.", action: "Continue")
        else { return }
        if app.signedIn(server: origin) == nil {
            _ = await signIn(origin)
            return
        }
        guard let result = await account(app.account(server: origin)) else { return }
        let answer = await ask("Account", "Signed in to \(origin) as \(result.email ?? ""). Your shared items use "
            + "\(size(result.used?.doubleValue ?? 0)) of your \(size(result.quota?.doubleValue ?? 0)).", choices: [
            Choice(value: "signout", label: "Sign out", destructive: true),
            Choice(value: "password", label: "Change password"),
            Choice(value: "pair", label: "Sign in on another device", primary: true),
        ])
        if answer?.choice == "pair" {
            await pairDevice(origin)
            return
        }
        if answer?.choice == "password" {
            await changePassword(origin)
            return
        }
        guard answer?.choice == "signout" else { return }
        let ended = app.signOut(server: origin)
        if let pending = ended.pending {
            // The session is already forgotten here, so the server's answer does not matter.
            _ = try? await send(pending.request)
            pending.abandon()
        }
        // Signing out removes Shared.
        persist()
        render()
        notify("Signed out.")
    }

    // MARK: Sharing

    /// Finish a started publication or attachment, and return whether it succeeded.
    private func complete(_ started: CoreStarted) async -> Bool {
        if let warning = started.outcome.warning {
            warn(warning)
            return false
        }
        if let pending = started.pending {
            let outcome: CoreOutcome
            do {
                let response = try await send(pending.request)
                outcome = try pending.finish(status: Int32(response.status), body: response.body)
            } catch {
                pending.abandon()
                warn(messageOf(error))
                return false
            }
            if outcome.signInRequired, let origin = outcome.signInOrigin {
                // The server ended the session, which is forgotten here.
                if await signIn(origin, reason: "Your sign-in has ended. Sign in again, then try again.") { render() }
                return false
            }
            if let warning = outcome.warning {
                warn(warning)
                render()
                return false
            }
        }
        persist()
        render()
        scheduleSync()
        return true
    }

    func publish() async {
        if let existing = view.publishedLink {
            await showLink(existing, "This list is already shared.")
            return
        }
        if view.isRoot {
            warn("Open the list you want to share.")
            return
        }
        let server: String
        if let home = app.server() {
            guard await ask("Share list", "Anyone with the link can see and change this list.",
                choices: [Choice(value: "publish", label: "Share", primary: true)]) != nil else { return }
            server = home
        } else {
            guard let chosen = await chooseServer("Share list", "Anyone with the link can see and change this list. "
                + "Enter the address of the server to share it on.", action: "Share") else { return }
            server = chosen
        }
        var started = app.publish(server: server)
        if started.outcome.signInRequired, let origin = started.outcome.signInOrigin {
            if !(await signIn(origin, reason: "Sign in to share this list.")) { return }
            started = app.publish(server: server)
        }
        if await complete(started), let link = started.link { await showLink(link, "The list is shared.") }
    }

    private func showLink(_ link: String, _ message: String) async {
        let answer = await ask("Share link", "\(message)\n\n\(link)",
            choices: [Choice(value: "copy", label: "Copy link", primary: true)], shared: link)
        if answer?.choice == "copy" {
            UIPasteboard.general.string = link
            notify("Link copied.")
        }
    }

    /// Ask for the link of a shared list, and add the list under the current item.
    func attach() async {
        guard let answer = await ask("Open shared list", "Paste the link of a shared list to add it here.",
            fields: [Field(name: "link", label: "Link", kind: .url)],
            choices: [Choice(value: "open", label: "Open", primary: true)]) else { return }
        _ = await complete(app.attach(link: answer.value("link").trimmingCharacters(in: .whitespaces)))
    }

    /// Ask, then stop syncing with the sharing server, keeping the lists here as private lists.
    func disconnect() async {
        guard let server = app.server() else {
            warn("This iPhone is not sharing lists with a server.")
            return
        }
        guard await ask("Disconnect from server?", "This iPhone will stop syncing with \(server). Your lists stay "
            + "here as private lists, and you can share them with another server. To sync a list with this server "
            + "again, open its link.", choices: [Choice(value: "disconnect", label: "Disconnect", destructive: true)]) != nil
        else { return }
        if await perform({ _ in self.app.disconnect() }) { notify("Disconnected from \(server).") }
    }

    // MARK: Syncing

    /// Sync shared lists: all of them if [manual], and otherwise those in view, when due.
    func sync(manual: Bool) async {
        if syncing {
            if manual { notify("Already syncing.") }
            return
        }
        syncing = true
        defer {
            syncing = false
            scheduleSync()
        }
        let start = app.startSync(manual: manual, now: Store.now())
        if let warning = start.outcome.warning {
            if manual { warn(warning) }
            return
        }
        guard let run = start.sync else {
            if manual { notify("There are no shared lists to sync.") }
            return
        }
        while let request = run.next() {
            do {
                let response = try await send(request)
                try run.receive(status: Int32(response.status), body: response.body)
            } catch {
                run.fail()
            }
        }
        let result: SyncResult
        do {
            result = try run.finish(manual: manual)
        } catch {
            warn(messageOf(error))
            return
        }
        persist()
        if result.changed || manual { render() }
        if result.signIn && manual, let origin = app.server() {
            // Offer to sign in only when the user asked for the sync, not in the middle of something else.
            Task { _ = await signIn(origin, reason: result.warning) }
        } else if let warning = result.warning {
            warn(warning)
        }
        if let notice = result.notice { notify(notice) }
    }

    /// Schedule the next automatic sync while the app is in use.
    func scheduleSync() {
        syncTimer?.cancel()
        syncTimer = nil
        guard active, let delay = app.automaticSyncDelay(now: Store.now())?.doubleValue else { return }
        syncTimer = Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(max(0, delay)))
            guard !Task.isCancelled else { return }
            // In a task of its own, so that rescheduling during the sync does not cancel its requests.
            Task { await self?.sync(manual: false) }
        }
    }

    /// Note that the app came into use or went out of it.
    func scenePhaseChanged(_ phase: ScenePhase) {
        active = phase == .active
        if active {
            app.interacted(now: Store.now())
            render()
        } else {
            commitEdits()
            persist()
        }
        scheduleSync()
    }

    // MARK: Files

    /// Read the file at [url] for import into the current item.
    func importFile(_ url: URL) async {
        let text: String
        do {
            let accessing = url.startAccessingSecurityScopedResource()
            defer { if accessing { url.stopAccessingSecurityScopedResource() } }
            text = try String(contentsOf: url, encoding: .utf8)
        } catch {
            warn("Could not read \(url.lastPathComponent): \(error.localizedDescription)")
            return
        }
        let result = app.readImport(text: text)
        guard result.outcome.warning == nil, let imported = result.file else {
            warn(result.outcome.warning ?? "Could not read the file.")
            return
        }
        if imported.isBackup {
            guard let answer = await ask("Import backup", "\(url.lastPathComponent) is a backup of all lists.", choices: [
                Choice(value: "add", label: "Add its lists here", primary: true),
                Choice(value: "restore", label: "Replace all lists", destructive: true),
            ]) else { return }
            if answer.choice == "restore" {
                guard await confirmed("Replace all lists on this iPhone with the backup?", "Replace") else { return }
                applyImport { try imported.restore() }
            } else {
                applyImport { try imported.add() }
            }
        } else {
            applyImport { try imported.add() }
        }
    }

    private func applyImport(_ action: () throws -> Void) {
        do {
            try action()
        } catch {
            warn(messageOf(error))
            return
        }
        persist()
        render()
        scheduleSync()
    }

    /// Export the current item, a full backup from the root, as a file for the user to save or send.
    func exportFile() {
        commitEdits()
        do {
            let file = try app.export()
            // Only the latest export is kept, until the next one.
            let folder = FileManager.default.temporaryDirectory.appendingPathComponent("Export", isDirectory: true)
            try? FileManager.default.removeItem(at: folder)
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
            let url = folder.appendingPathComponent(file.name)
            try Data(file.text.utf8).write(to: url, options: .atomic)
            exported = ExportedFile(url: url)
        } catch {
            warn("Could not export: \(messageOf(error))")
        }
    }

    func reviewDrafts() async {
        guard !drafts.isEmpty else { return }
        let answer = await ask("Rejected shared edits", "The server did not accept these edits, so they are not in the shared lists.",
            choices: [Choice(value: "discard", label: "Discard them", destructive: true)], list: drafts)
        if answer?.choice == "discard" {
            app.clearDrafts()
            persist()
            render()
        }
    }
}
