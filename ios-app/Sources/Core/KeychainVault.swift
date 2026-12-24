import Foundation
#if canImport(Security)
import Security
#endif

/// Pluggable secret storage abstraction for provider API keys (Keychain on iOS, in-memory for CLI unit tests).
public protocol SecretKeyVault {
    func saveSecret(_ secret: String, forAccount account: String)
    func loadSecret(forAccount account: String) -> String?
    func deleteSecret(forAccount account: String)
}

/// Pure Foundation in-memory vault for headless Swift verification tests.
public final class InMemorySecretVault: SecretKeyVault {
    private var storage: [String: String] = [:]
    private let lock = NSLock()

    public init() {}

    public func saveSecret(_ secret: String, forAccount account: String) {
        lock.lock(); defer { lock.unlock() }
        if secret.isEmpty {
            storage.removeValue(forKey: account)
        } else {
            storage[account] = secret
        }
    }

    public func loadSecret(forAccount account: String) -> String? {
        lock.lock(); defer { lock.unlock() }
        return storage[account]
    }

    public func deleteSecret(forAccount account: String) {
        lock.lock(); defer { lock.unlock() }
        storage.removeValue(forKey: account)
    }
}

/// Hardware-protected Apple Keychain vault (`kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`).
public final class KeychainSecretVault: SecretKeyVault {
    private let service: String

    public init(service: String = "com.omnilive.app.apikeys") {
        self.service = service
    }

    public func saveSecret(_ secret: String, forAccount account: String) {
        let trimmed = secret.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty {
            deleteSecret(forAccount: account)
            return
        }
        #if os(iOS) || os(macOS)
        guard let data = trimmed.data(using: .utf8) else { return }
        deleteSecret(forAccount: account)
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
            kSecValueData as String: data
        ]
        SecItemAdd(query as CFDictionary, nil)
        #endif
    }

    public func loadSecret(forAccount account: String) -> String? {
        #if os(iOS) || os(macOS)
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne
        ]
        var result: AnyObject?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        guard status == errSecSuccess, let data = result as? Data else { return nil }
        return String(data: data, encoding: .utf8)
        #else
        return nil
        #endif
    }

    public func deleteSecret(forAccount account: String) {
        #if os(iOS) || os(macOS)
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account
        ]
        SecItemDelete(query as CFDictionary)
        #endif
    }
}
