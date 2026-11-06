import CryptoKit
import Foundation

struct ConfigData: Codable {
    var macId: String
    var key: String  // base64, 32 bytes
    var pairedDevice: String?
    var enabled: Bool
    /// Where the paired phone accepts files, as last seen on an authenticated connection.
    var phoneHost: String?
    var phonePort: Int?
}

/// Persistent settings in ~/Library/Application Support/Connector/config.json (mode 0600).
final class Config {
    static let shared = Config()

    let baseFolder = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Desktop/Bridge")
    var screenshotsFolder: URL { baseFolder.appendingPathComponent("Screenshots") }
    var filesFolder: URL { baseFolder.appendingPathComponent("Files") }

    private let url: URL
    private let lock = NSLock()
    private var _data: ConfigData

    private init() {
        let dir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("Connector")
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        url = dir.appendingPathComponent("config.json")
        if let raw = try? Data(contentsOf: url), let d = try? JSONDecoder().decode(ConfigData.self, from: raw) {
            _data = d
        } else {
            _data = ConfigData(macId: UUID().uuidString, key: Config.newKey(), pairedDevice: nil, enabled: true)
            save()
        }
    }

    var data: ConfigData {
        lock.lock(); defer { lock.unlock() }
        return _data
    }

    var symmetricKey: SymmetricKey { SymmetricKey(data: Data(base64Encoded: data.key)!) }

    func update(_ change: (inout ConfigData) -> Void) {
        lock.lock()
        change(&_data)
        lock.unlock()
        save()
    }

    static func newKey() -> String {
        SymmetricKey(size: .bits256).withUnsafeBytes { Data($0).base64EncodedString() }
    }

    func ensureFolders() {
        for f in [screenshotsFolder, filesFolder] {
            try? FileManager.default.createDirectory(at: f, withIntermediateDirectories: true)
        }
    }

    private func save() {
        guard let raw = try? JSONEncoder().encode(data) else { return }
        try? raw.write(to: url, options: .atomic)
        chmod(url.path, 0o600)
    }
}
