import CryptoKit
import Foundation

/// Shared protocol constants and framing. See PROTOCOL.md.
enum Wire {
    static let magic = Data("CNCT".utf8)
    static let version: UInt8 = 1
    static let tcpPort: UInt16 = 53117
    static let beaconPort: UInt16 = 53118
    static let phonePort: UInt16 = 53119  // default; the phone reports its own in `rport`
    static let serviceType = "_connector._tcp"
    static let maxFrame = 1 << 20
    static let chunk = 256 * 1024
    static let dirToMac: UInt8 = 0
    static let dirToPhone: UInt8 = 1

    static func aad(dir: UInt8, seq: UInt64, challenge: Data) -> Data {
        var d = magic
        d.append(version)
        d.append(dir)
        withUnsafeBytes(of: seq.bigEndian) { d.append(contentsOf: $0) }
        d.append(challenge)
        return d
    }

    /// Returns a full frame: len | nonce | ciphertext | tag.
    static func seal(_ plain: Data, key: SymmetricKey, aad: Data) throws -> Data {
        let box = try AES.GCM.seal(plain, using: key, nonce: AES.GCM.Nonce(), authenticating: aad)
        var body = box.nonce.withUnsafeBytes { Data($0) }
        body.append(box.ciphertext)
        body.append(box.tag)
        var frame = Data()
        withUnsafeBytes(of: UInt32(body.count).bigEndian) { frame.append(contentsOf: $0) }
        frame.append(body)
        return frame
    }

    /// `body` is everything after the length prefix.
    static func open(_ body: Data, key: SymmetricKey, aad: Data) throws -> Data {
        let nonce = try AES.GCM.Nonce(data: body.prefix(12))
        let box = try AES.GCM.SealedBox(nonce: nonce, ciphertext: body.dropFirst(12).dropLast(16), tag: body.suffix(16))
        return try AES.GCM.open(box, using: key, authenticating: aad)
    }
}

struct Header: Codable {
    var type: String
    var name: String?
    var size: Int64?
    var device: String?
    var rport: Int?  // phone → Mac: port the phone accepts files on
    var text: String?  // `type: "text"` carries its payload inline, no data frames
}

struct Reply: Codable {
    var ok: Bool
    var mac: String?
    var saved: String?
    var error: String?
}
