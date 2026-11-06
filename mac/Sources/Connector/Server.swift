import CryptoKit
import Foundation
import Network

enum TransferKind { case screenshot, file }

protocol ServerDelegate: AnyObject {
    func serverDidPair(device: String)
    func serverDidReceive(_ url: URL, kind: TransferKind)
    func serverDidFail(_ message: String)
}

/// TCP listener on port 53117, also advertised over Bonjour.
final class Server {
    weak var delegate: ServerDelegate?
    private let queue = DispatchQueue(label: "connector.server")
    private var listener: NWListener?
    private var sessions: [ObjectIdentifier: Session] = [:]

    var isRunning: Bool { listener != nil }

    func start() throws {
        guard listener == nil else { return }
        let params = NWParameters.tcp
        params.allowLocalEndpointReuse = true
        let l = try NWListener(using: params, on: NWEndpoint.Port(rawValue: Wire.tcpPort)!)
        l.service = NWListener.Service(name: Host.current().localizedName, type: Wire.serviceType)
        l.newConnectionHandler = { [weak self] conn in self?.accept(conn) }
        l.stateUpdateHandler = { [weak self] state in
            if case .failed(let error) = state {
                DispatchQueue.main.async { self?.delegate?.serverDidFail("Could not listen on port \(Wire.tcpPort): \(error)") }
            }
        }
        l.start(queue: queue)
        listener = l
    }

    func stop() {
        listener?.cancel()
        listener = nil
        queue.async {
            self.sessions.values.forEach { $0.cancel() }
            self.sessions.removeAll()
        }
    }

    private func accept(_ conn: NWConnection) {
        let session = Session(conn: conn, key: Config.shared.symmetricKey, server: self)
        sessions[ObjectIdentifier(session)] = session
        session.start(queue: queue)
    }

    // Called on `queue`.
    fileprivate func finished(_ session: Session) {
        sessions.removeValue(forKey: ObjectIdentifier(session))
    }

    fileprivate func notify(_ block: @escaping (ServerDelegate) -> Void) {
        DispatchQueue.main.async { if let d = self.delegate { block(d) } }
    }
}

/// One phone connection = one message (ping / pair / file).
private final class Session {
    private let conn: NWConnection
    private let key: SymmetricKey
    private weak var server: Server?
    private let challenge = Data((0..<16).map { _ in UInt8.random(in: 0...255) })
    private var seqIn: UInt64 = 0
    private var seqOut: UInt64 = 0
    private var done = false

    private var handle: FileHandle?
    private var tempURL: URL?
    private var remaining: Int64 = 0

    init(conn: NWConnection, key: SymmetricKey, server: Server) {
        self.conn = conn
        self.key = key
        self.server = server
    }

    func start(queue: DispatchQueue) {
        conn.stateUpdateHandler = { [weak self] state in
            switch state {
            case .failed, .cancelled: self?.close()
            default: break
            }
        }
        conn.start(queue: queue)
        var hello = Wire.magic
        hello.append(Wire.version)
        hello.append(challenge)
        conn.send(content: hello, completion: .contentProcessed { _ in })
        readFrame { [weak self] in self?.handleHeader($0) }
    }

    func cancel() { conn.cancel() }

    // MARK: Reading

    private func readExactly(_ n: Int, into buffer: Data = Data(), _ next: @escaping (Data) -> Void) {
        conn.receive(minimumIncompleteLength: n - buffer.count, maximumLength: n - buffer.count) { [weak self] data, _, isComplete, error in
            guard let self else { return }
            var buf = buffer
            if let data { buf.append(data) }
            if buf.count == n { next(buf); return }
            if error != nil || isComplete { self.conn.cancel(); return }
            self.readExactly(n, into: buf, next)
        }
    }

    private func readFrame(_ next: @escaping (Data) -> Void) {
        readExactly(4) { [weak self] lenBytes in
            guard let self else { return }
            let len = Int(lenBytes.reduce(UInt32(0)) { $0 << 8 | UInt32($1) })
            guard len >= 28, len <= Wire.maxFrame else { self.conn.cancel(); return }
            self.readExactly(len) { body in
                do {
                    let plain = try Wire.open(body, key: self.key,
                                              aad: Wire.aad(dir: Wire.dirToMac, seq: self.seqIn, challenge: self.challenge))
                    self.seqIn += 1
                    next(plain)
                } catch {
                    // Wrong key (not our paired phone) or tampered data.
                    self.conn.cancel()
                }
            }
        }
    }

    // MARK: Messages

    private func handleHeader(_ plain: Data) {
        guard let header = try? JSONDecoder().decode(Header.self, from: plain) else { return reply(error: "bad header") }
        rememberPhone(header)
        switch header.type {
        case "ping":
            reply(Reply(ok: true, mac: macName))
        case "pair":
            let device = header.device ?? "Android phone"
            server?.notify { $0.serverDidPair(device: device) }
            reply(Reply(ok: true, mac: macName))
        case "screenshot", "file":
            let kind: TransferKind = header.type == "screenshot" ? .screenshot : .file
            receiveFile(header, kind: kind)
        default:
            reply(error: "unknown type")
        }
    }

    /// The frame decrypted, so this is our phone: note where it can receive files from the Mac.
    private func rememberPhone(_ header: Header) {
        guard let port = header.rport, let host = remoteHost else { return }
        let cfg = Config.shared.data
        if cfg.phoneHost != host || cfg.phonePort != port {
            Config.shared.update { $0.phoneHost = host; $0.phonePort = port }
        }
    }

    private var remoteHost: String? {
        guard case .hostPort(let host, _) = conn.endpoint else { return nil }
        switch host {
        case .ipv4(let a): return a.rawValue.map(String.init).joined(separator: ".")
        case .ipv6(let a): return "\(a)"
        case .name(let n, _): return n
        @unknown default: return nil
        }
    }

    private func receiveFile(_ header: Header, kind: TransferKind) {
        guard let size = header.size, size >= 0 else { return reply(error: "missing size") }
        let folder = kind == .screenshot ? Config.shared.screenshotsFolder : Config.shared.filesFolder
        Config.shared.ensureFolders()
        let temp = folder.appendingPathComponent(".connector-\(UUID().uuidString).part")
        guard FileManager.default.createFile(atPath: temp.path, contents: nil),
              let h = try? FileHandle(forWritingTo: temp) else { return reply(error: "cannot write on Mac") }
        tempURL = temp
        handle = h
        remaining = size

        let fallback = kind == .screenshot ? "Screenshot.png" : "file"
        let name = FileNames.safe(header.name ?? "", fallback: fallback)
        let finish = { [weak self] in
            guard let self else { return }
            try? self.handle?.close()
            self.handle = nil
            let dest = FileNames.unique(in: folder, name: name)
            do {
                try FileManager.default.moveItem(at: temp, to: dest)
                self.tempURL = nil
                self.server?.notify { $0.serverDidReceive(dest, kind: kind) }
                self.reply(Reply(ok: true, mac: macName, saved: dest.lastPathComponent))
            } catch {
                self.reply(error: "cannot save on Mac")
            }
        }
        if size == 0 { finish(); return }
        readChunks(then: finish)
    }

    private func readChunks(then finish: @escaping () -> Void) {
        readFrame { [weak self] chunk in
            guard let self, let h = self.handle else { return }
            guard Int64(chunk.count) <= self.remaining else { self.conn.cancel(); return }
            do { try h.write(contentsOf: chunk) } catch { return self.reply(error: "disk write failed") }
            self.remaining -= Int64(chunk.count)
            if self.remaining == 0 { finish() } else { self.readChunks(then: finish) }
        }
    }

    private func reply(error: String) { reply(Reply(ok: false, mac: macName, error: error)) }

    private func reply(_ r: Reply) {
        guard let json = try? JSONEncoder().encode(r),
              let frame = try? Wire.seal(json, key: key, aad: Wire.aad(dir: Wire.dirToPhone, seq: seqOut, challenge: challenge))
        else { return conn.cancel() }
        seqOut += 1
        conn.send(content: frame, contentContext: .finalMessage, isComplete: true,
                  completion: .contentProcessed { [weak self] _ in self?.conn.cancel() })
    }

    /// Runs on the server queue once the connection ends; removes any half-written file.
    private func close() {
        guard !done else { return }
        done = true
        try? handle?.close()
        handle = nil
        if let t = tempURL { try? FileManager.default.removeItem(at: t) }
        server?.finished(self)
    }
}

let macName = Host.current().localizedName ?? "Mac"

enum FileNames {
    static func safe(_ raw: String, fallback: String) -> String {
        var n = (raw as NSString).lastPathComponent
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: ":", with: "_")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        while n.hasPrefix(".") { n.removeFirst() }
        if n.isEmpty { n = fallback }
        if n.utf8.count > 200 {
            let ext = (n as NSString).pathExtension
            n = String(n.prefix(150)) + (ext.isEmpty ? "" : "." + ext)
        }
        return n
    }

    static func unique(in folder: URL, name: String) -> URL {
        let base = (name as NSString).deletingPathExtension
        let ext = (name as NSString).pathExtension
        var url = folder.appendingPathComponent(name)
        var i = 1
        while FileManager.default.fileExists(atPath: url.path) {
            url = folder.appendingPathComponent(ext.isEmpty ? "\(base) (\(i))" : "\(base) (\(i)).\(ext)")
            i += 1
        }
        return url
    }
}
