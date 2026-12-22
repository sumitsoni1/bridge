import CryptoKit
import Foundation
import Network

/// Pushes files to the paired phone, which listens while its Bridge service runs.
/// Same framing as `Server` with the roles swapped: the phone sends the challenge, the Mac sends
/// header + data frames (dir 1), the phone replies (dir 0). One file per connection. See PROTOCOL.md.
final class PhoneLink {
    private let queue = DispatchQueue(label: "connector.phone")

    /// Sends `files` in order on a background queue. Callbacks arrive on the main queue:
    /// `progress(index, total, name, fraction)`, then `completion(saved names, failures as (name, reason))`.
    func send(_ files: [URL],
              progress: @escaping (Int, Int, String, Double) -> Void,
              completion: @escaping ([String], [(String, String)]) -> Void) {
        queue.async {
            var saved: [String] = []
            var failed: [(String, String)] = []
            let cfg = Config.shared.data
            for (i, url) in files.enumerated() {
                let name = url.lastPathComponent
                guard let host = cfg.phoneHost else {
                    failed.append((name, LinkError.unknownPhone.localizedDescription))
                    continue
                }
                let port = UInt16(clamping: cfg.phonePort ?? Int(Wire.phonePort))
                var lastReport = Date.distantPast
                do {
                    let s = try self.sendOne(url, host: host, port: port, key: Config.shared.symmetricKey) { sent, size in
                        let now = Date()
                        guard now.timeIntervalSince(lastReport) > 0.25 || sent == size else { return }
                        lastReport = now
                        let fraction = size > 0 ? Double(sent) / Double(size) : 1
                        DispatchQueue.main.async { progress(i, files.count, name, fraction) }
                    }
                    saved.append(s)
                } catch {
                    failed.append((name, error.localizedDescription))
                    // Unreachable phone: the rest would fail the same way, only slower.
                    if case LinkError.unreachable = error {
                        failed += files[(i + 1)...].map { ($0.lastPathComponent, error.localizedDescription) }
                        break
                    }
                }
            }
            DispatchQueue.main.async { completion(saved, failed) }
        }
    }

    /// Sends a plain-text snippet to the phone on a background queue. `completion` is called on main
    /// with the first ~40 chars the phone echoed back (for the Mac toast), or nil + the error.
    func sendText(_ text: String, completion: @escaping (String?, String?) -> Void) {
        queue.async {
            let cfg = Config.shared.data
            guard let host = cfg.phoneHost else {
                DispatchQueue.main.async { completion(nil, LinkError.unknownPhone.localizedDescription) }
                return
            }
            let port = UInt16(clamping: cfg.phonePort ?? Int(Wire.phonePort))
            do {
                let preview = try self.sendText(text, host: host, port: port, key: Config.shared.symmetricKey)
                DispatchQueue.main.async { completion(preview, nil) }
            } catch {
                DispatchQueue.main.async { completion(nil, error.localizedDescription) }
            }
        }
    }

    private func sendText(_ text: String, host: String, port: UInt16, key: SymmetricKey) throws -> String {
        let c = try BlockingConnection(host: host, port: port, timeout: 3)
        defer { c.close() }
        let hello = try c.read(21)
        guard hello.prefix(4) == Wire.magic, hello[4] == Wire.version else { throw LinkError.notBridge }
        let challenge = Data(hello.suffix(16))

        let header = Header(type: "text", name: nil, size: nil, device: macName, rport: nil, text: text)
        let plain = try JSONEncoder().encode(header)
        // Header frame must fit in one frame (1 MiB with overhead). Cap text generously below that.
        guard plain.count <= Wire.maxFrame - 1024 else { throw LinkError.textTooLong }
        try c.write(Wire.seal(plain, key: key, aad: Wire.aad(dir: Wire.dirToPhone, seq: 0, challenge: challenge)))

        let lenBytes = try c.read(4)
        let len = Int(lenBytes.reduce(UInt32(0)) { $0 << 8 | UInt32($1) })
        guard len >= 28, len <= Wire.maxFrame else { throw LinkError.badReply }
        let replyPlain = try Wire.open(c.read(len), key: key, aad: Wire.aad(dir: Wire.dirToMac, seq: 0, challenge: challenge))
        let reply = try JSONDecoder().decode(Reply.self, from: replyPlain)
        guard reply.ok else { throw LinkError.refused(reply.error ?? "phone refused the text") }
        return reply.saved ?? String(text.prefix(40))
    }

    /// Returns the name the phone saved the file under.
    private func sendOne(_ url: URL, host: String, port: UInt16, key: SymmetricKey,
                         onProgress: (Int64, Int64) -> Void) throws -> String {
        let attrs = try FileManager.default.attributesOfItem(atPath: url.path)
        guard attrs[.type] as? FileAttributeType == .typeRegular else { throw LinkError.notAFile }
        let size = (attrs[.size] as? NSNumber)?.int64Value ?? 0
        let file = try FileHandle(forReadingFrom: url)
        defer { try? file.close() }

        let c = try BlockingConnection(host: host, port: port, timeout: 3)
        defer { c.close() }
        let hello = try c.read(21)
        guard hello.prefix(4) == Wire.magic, hello[4] == Wire.version else { throw LinkError.notBridge }
        let challenge = Data(hello.suffix(16))

        var seq: UInt64 = 0
        func frame(_ plain: Data) throws {
            try c.write(Wire.seal(plain, key: key, aad: Wire.aad(dir: Wire.dirToPhone, seq: seq, challenge: challenge)))
            seq += 1
        }
        try frame(JSONEncoder().encode(Header(type: "file", name: url.lastPathComponent, size: size, device: macName)))
        var sent: Int64 = 0
        while sent < size {
            let want = Int(min(Int64(Wire.chunk), size - sent))
            guard let chunk = try file.read(upToCount: want), !chunk.isEmpty else { throw LinkError.fileChanged }
            try frame(chunk)
            sent += Int64(chunk.count)
            onProgress(sent, size)
        }
        if size == 0 { onProgress(0, 0) }

        let lenBytes = try c.read(4)
        let len = Int(lenBytes.reduce(UInt32(0)) { $0 << 8 | UInt32($1) })
        guard len >= 28, len <= Wire.maxFrame else { throw LinkError.badReply }
        let plain = try Wire.open(c.read(len), key: key, aad: Wire.aad(dir: Wire.dirToMac, seq: 0, challenge: challenge))
        let reply = try JSONDecoder().decode(Reply.self, from: plain)
        guard reply.ok else { throw LinkError.refused(reply.error ?? "phone refused the file") }
        return reply.saved ?? url.lastPathComponent
    }
}

enum LinkError: LocalizedError {
    case unknownPhone, unreachable, timeout, closed, notBridge, notAFile, fileChanged, badReply, textTooLong
    case refused(String)

    var errorDescription: String? {
        switch self {
        case .unknownPhone: return "The phone hasn't connected yet — open Bridge on the phone once."
        case .unreachable: return "Phone not reachable — open Bridge on the phone and use the same Wi-Fi or hotspot."
        case .timeout: return "The phone stopped responding."
        case .closed: return "The phone closed the connection — try pairing again."
        case .notBridge: return "Something other than Bridge answered on the phone's address."
        case .notAFile: return "Folders can't be sent — zip it first."
        case .fileChanged: return "The file changed while it was being sent."
        case .badReply: return "The phone sent a bad reply."
        case .textTooLong: return "That text is too long to send in one message."
        case .refused(let why): return why
        }
    }
}

/// Minimal blocking wrapper around NWConnection. Call only from a background queue.
private final class BlockingConnection {
    private let conn: NWConnection
    private let q = DispatchQueue(label: "connector.phone.conn")

    init(host: String, port: UInt16, timeout: TimeInterval) throws {
        conn = NWConnection(host: NWEndpoint.Host(host), port: NWEndpoint.Port(rawValue: port)!, using: .tcp)
        let settled = DispatchSemaphore(value: 0)
        var ready = false
        conn.stateUpdateHandler = { state in
            switch state {
            case .ready: ready = true; settled.signal()
            case .failed, .waiting: settled.signal()  // refused / no route
            default: break
            }
        }
        conn.start(queue: q)
        let timedOut = settled.wait(timeout: .now() + timeout) == .timedOut
        let ok = q.sync { ready }
        guard !timedOut, ok else { conn.cancel(); throw LinkError.unreachable }
    }

    func read(_ n: Int) throws -> Data {
        var buf = Data()
        while buf.count < n {
            let done = DispatchSemaphore(value: 0)
            var chunk: Data?
            var ended = false
            conn.receive(minimumIncompleteLength: 1, maximumLength: n - buf.count) { data, _, complete, error in
                chunk = data
                ended = complete || error != nil
                done.signal()
            }
            guard done.wait(timeout: .now() + 20) == .success else { throw LinkError.timeout }
            if let chunk { buf.append(chunk) }
            if buf.count < n && ended { throw LinkError.closed }
        }
        return buf
    }

    func write(_ data: Data) throws {
        let done = DispatchSemaphore(value: 0)
        var failure: NWError?
        conn.send(content: data, completion: .contentProcessed { error in
            failure = error
            done.signal()
        })
        guard done.wait(timeout: .now() + 30) == .success else { throw LinkError.timeout }
        if failure != nil { throw LinkError.closed }
    }

    func close() { conn.cancel() }
}
