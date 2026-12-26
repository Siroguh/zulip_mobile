import Foundation
import Security
import ZurillCore

struct Account: Codable, Sendable {
    let address: String
    let email: String
    let key: String
    let userID: Int?

    func credentials() throws -> Credentials {
        try Credentials(address: address, email: email, key: key)
    }
}

actor AccountStore {
    private var query: [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: "chat.zurill.ios.zulip",
         kSecAttrAccount as String: "current"]
    }

    enum Failure: Error { case keychain }

    func load() throws -> Account? {
        var attributes = query
        attributes[kSecReturnData as String] = true
        attributes[kSecMatchLimit as String] = kSecMatchLimitOne
        var item: CFTypeRef?
        let status = SecItemCopyMatching(attributes as CFDictionary, &item)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess, let bytes = item as? Data,
              let account = try? JSONDecoder().decode(Account.self, from: bytes),
              let id = account.userID, id > 0 else { throw Failure.keychain }
        return account
    }

    func save(_ account: Account) throws {
        var attributes = query
        attributes[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
        attributes[kSecValueData as String] = try JSONEncoder().encode(account)
        guard SecItemAdd(attributes as CFDictionary, nil) == errSecSuccess else { throw Failure.keychain }
    }

    func clear() throws {
        let result = SecItemDelete(query as CFDictionary)
        guard result == errSecSuccess || result == errSecItemNotFound else { throw Failure.keychain }
    }
}
