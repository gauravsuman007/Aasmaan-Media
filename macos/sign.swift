// Release signing. `sign.swift keygen <private-key-file>` or `sign.swift sign <key-file or -> <file>`
// ("-" reads the key from AASMAAN_SIGNING_KEY). The signature covers the contents and the file name.
import Foundation
import CryptoKit
let a = CommandLine.arguments
if a[1] == "keygen" {
    let k = Curve25519.Signing.PrivateKey()
    FileManager.default.createFile(atPath: a[2], contents: Data(k.rawRepresentation.base64EncodedString().utf8), attributes: [.posixPermissions: 0o600])
    print(k.publicKey.rawRepresentation.base64EncodedString())
} else {
    let text = a[2] == "-" ? ProcessInfo.processInfo.environment["AASMAAN_SIGNING_KEY"]! : try String(contentsOfFile: a[2], encoding: .utf8)
    let k = try Curve25519.Signing.PrivateKey(rawRepresentation: Data(base64Encoded: text.trimmingCharacters(in: .whitespacesAndNewlines))!)
    let file = URL(fileURLWithPath: a[3])
    let sig = try k.signature(for: Data(SHA256.hash(data: try Data(contentsOf: file))) + Data(file.lastPathComponent.utf8))
    try sig.base64EncodedString().write(toFile: a[3] + ".sig", atomically: true, encoding: .utf8)
}
