// Where the app keeps things on the iPhone: the lists in a file, and the sessions with sharing
// servers in the keychain, since a session token lets anyone who has it act as the user.

import Foundation
import Security

/// The saved lists, as the core's JSON, in the app's Application Support folder.
struct StateFile {
    private let folder: URL = {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        return base.appendingPathComponent("MultiList", isDirectory: true)
    }()

    private var state: URL { folder.appendingPathComponent("checklists.json") }

    /// Return the saved state, or nil if there is none.
    func read() throws -> String? {
        guard FileManager.default.fileExists(atPath: state.path) else { return nil }
        return try String(contentsOf: state, encoding: .utf8)
    }

    /// Save [text] as the state, replacing the earlier state only once all of it is written.
    func write(_ text: String) throws {
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        try Data(text.utf8).write(to: state, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }

    /// Keep a copy of [text], state that this version cannot read, instead of discarding it.
    func setAside(_ text: String) {
        let name = "checklists-unreadable-\(Int(Date().timeIntervalSince1970)).json"
        try? Data(text.utf8).write(to: folder.appendingPathComponent(name), options: .atomic)
    }
}

/// The sessions with sharing servers, by server origin: each a token and the account's email
/// address, in the keychain, readable only on this device while it has been unlocked since starting.
struct SessionKeychain {
    private let service = "edu.cornell.cs.multilist.session"

    private struct Session: Codable {
        let token: String
        let email: String
    }

    private func query(_ origin: String) -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service, kSecAttrAccount as String: origin]
    }

    private func read(_ origin: String) -> Session? {
        var query = query(origin)
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: AnyObject?
        guard SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess, let data = result as? Data else { return nil }
        return try? JSONDecoder().decode(Session.self, from: data)
    }

    func token(_ origin: String) -> String? { read(origin)?.token }

    func email(_ origin: String) -> String? { read(origin)?.email }

    func save(_ origin: String, token: String, email: String) {
        guard let data = try? JSONEncoder().encode(Session(token: token, email: email)) else { return }
        remove(origin)
        var item = query(origin)
        item[kSecValueData as String] = data
        item[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        SecItemAdd(item as CFDictionary, nil)
    }

    func remove(_ origin: String) {
        SecItemDelete(query(origin) as CFDictionary)
    }
}
