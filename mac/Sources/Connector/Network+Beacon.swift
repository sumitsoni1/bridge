import Foundation

struct LocalInterface {
    let name: String
    let address: String
    let broadcast: String?
}

enum NetUtil {
    /// Active IPv4 interfaces (Wi-Fi, Ethernet, phone hotspot). Skips loopback and link-local.
    static func interfaces() -> [LocalInterface] {
        var result: [LocalInterface] = []
        var head: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&head) == 0, let first = head else { return [] }
        defer { freeifaddrs(head) }
        for ptr in sequence(first: first, next: { $0.pointee.ifa_next }) {
            let ifa = ptr.pointee
            let flags = Int32(ifa.ifa_flags)
            guard let addr = ifa.ifa_addr, addr.pointee.sa_family == UInt8(AF_INET),
                  flags & IFF_UP != 0, flags & IFF_RUNNING != 0, flags & IFF_LOOPBACK == 0 else { continue }
            let name = String(cString: ifa.ifa_name)
            if name.hasPrefix("utun") || name.hasPrefix("awdl") || name.hasPrefix("llw") { continue }
            guard let ip = string(addr), !ip.hasPrefix("169.254.") else { continue }
            var bcast: String?
            if flags & IFF_BROADCAST != 0, let b = ifa.ifa_dstaddr { bcast = string(b) }
            result.append(LocalInterface(name: name, address: ip, broadcast: bcast))
        }
        return result
    }

    private static func string(_ sa: UnsafeMutablePointer<sockaddr>) -> String? {
        var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
        guard getnameinfo(sa, socklen_t(sa.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 else { return nil }
        return String(cString: host)
    }
}

/// UDP broadcast every 3 s so the phone can find the Mac even where Bonjour doesn't work (e.g. phone hotspot).
final class Beacon {
    private var timer: DispatchSourceTimer?

    func start(macId: String) {
        guard timer == nil else { return }
        let fd = socket(AF_INET, SOCK_DGRAM, 0)
        guard fd >= 0 else { return }
        var yes: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_BROADCAST, &yes, socklen_t(MemoryLayout<Int32>.size))
        let payload = Array("{\"app\":\"connector\",\"id\":\"\(macId)\",\"port\":\(Wire.tcpPort)}".utf8)
        let t = DispatchSource.makeTimerSource(queue: .global(qos: .utility))
        t.schedule(deadline: .now(), repeating: 3)
        t.setEventHandler { [fd] in
            for iface in NetUtil.interfaces() {
                guard let b = iface.broadcast else { continue }
                var sin = sockaddr_in()
                sin.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
                sin.sin_family = sa_family_t(AF_INET)
                sin.sin_port = Wire.beaconPort.bigEndian
                inet_pton(AF_INET, b, &sin.sin_addr)
                _ = withUnsafePointer(to: &sin) {
                    $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                        sendto(fd, payload, payload.count, 0, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
                    }
                }
            }
        }
        t.setCancelHandler { close(fd) }
        t.resume()
        timer = t
    }

    func stop() {
        timer?.cancel()
        timer = nil
    }
}
