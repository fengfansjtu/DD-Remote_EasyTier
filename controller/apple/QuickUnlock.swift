// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

import CryptoKit
import LocalAuthentication
import Security
import WebKit

// Called only by the shell's main-frame bridge, never by a remote page.
final class QuickUnlock {
    @MainActor private var busy = false

    static func validHex(_ value: String, length: Int) -> Bool {
        value.utf8.count == length && value.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }

    static func message(_ challenge: String?) -> Data? {
        guard let challenge, challenge.utf8.count == 44,
              let raw = Data(base64Encoded: challenge), raw.count == 32,
              raw.base64EncodedString() == challenge else { return nil }
        return Data(("DD-Remote quick unlock v1:" + challenge).utf8)
    }

    @MainActor func handle(_ body: [String: Any], web: WKWebView, port: Int, reason: String) {
        guard let id = body["id"] as? String, Self.validHex(id, length: 32) else { return }
        func reply(_ fields: [String: String]?) {
            guard let url = web.url, url.scheme == "http", url.host == "127.0.0.1", url.port == port else { return }
            var result: [String: Any] = fields ?? [:]
            result["id"] = id
            result["ok"] = fields != nil
            guard let json = try? JSONSerialization.data(withJSONObject: result) else { return }
            web.evaluateJavaScript("window.ddQuickResult?.(\(String(decoding: json, as: UTF8.self)))", completionHandler: nil)
        }
        guard !busy, let op = body["op"] as? String,
              let scope = body["scope"] as? String, Self.validHex(scope, length: 64) else {
            reply(nil)
            return
        }
        busy = true
        let challenge = body["challenge"] as? String
        Task {
            let result = try? await Self.perform(op, scope: scope, challenge: challenge, reason: reason)
            busy = false
            reply(result)
        }
    }

    // The keychain stores only the Secure Enclave's device-bound, wrapped key representation.
    private static func perform(_ op: String, scope: String, challenge: String?, reason: String) async throws -> [String: String]? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: "com.ybblab.ddremote.controller.quickunlock",
            kSecAttrAccount as String: scope
        ]
        if op == "delete" {
            let status = SecItemDelete(query as CFDictionary)
            return status == errSecSuccess || status == errSecItemNotFound ? [:] : nil
        }

        let context = LAContext()
        defer { context.invalidate() }
        guard SecureEnclave.isAvailable, context.canEvaluatePolicy(.deviceOwnerAuthentication, error: nil) else { return nil }
        switch op {
        case "available":
            guard context.canEvaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, error: nil) else { return [:] }
            switch context.biometryType {
            case .faceID: return ["method": "faceID"]
            case .touchID: return ["method": "touchID"]
            default: return [:]
            }
        case "enable":
            guard try await context.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: reason) else { return nil }
            #if os(iOS)
            let protection = kSecAttrAccessibleWhenPasscodeSetThisDeviceOnly
            #else
            let protection = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
            #endif
            guard let access = SecAccessControlCreateWithFlags(nil, protection, [.privateKeyUsage, .userPresence], nil) else { return nil }
            let key = try SecureEnclave.P256.Signing.PrivateKey(compactRepresentable: false, accessControl: access, authenticationContext: context)
            let value = [kSecValueData as String: key.dataRepresentation]
            var item = query
            item[kSecValueData as String] = key.dataRepresentation
            #if os(iOS)
            item[kSecAttrAccessible as String] = protection
            #endif
            let status = SecItemAdd(item as CFDictionary, nil)
            guard status == errSecSuccess || (status == errSecDuplicateItem &&
                SecItemUpdate(query as CFDictionary, value as CFDictionary) == errSecSuccess) else { return nil }
            return ["algorithm": "ES256", "publicKey": key.publicKey.derRepresentation.base64EncodedString()]
        case "sign":
            guard let data = message(challenge) else { return nil }
            var lookup = query
            lookup[kSecReturnData as String] = true
            var value: CFTypeRef?
            guard SecItemCopyMatching(lookup as CFDictionary, &value) == errSecSuccess,
                  let wrapped = value as? Data,
                  try await context.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: reason) else { return nil }
            let key = try SecureEnclave.P256.Signing.PrivateKey(dataRepresentation: wrapped, authenticationContext: context)
            return ["signature": try key.signature(for: data).derRepresentation.base64EncodedString()]
        default:
            return nil
        }
    }
}
