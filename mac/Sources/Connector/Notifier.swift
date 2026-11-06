import AppKit
import UserNotifications

/// macOS notifications. Arrivals within 1.5 s are grouped into one notification.
final class Notifier: NSObject, UNUserNotificationCenterDelegate {
    private var pending: [(URL, TransferKind)] = []
    private var flushScheduled = false
    private var authorized = false

    func setup() {
        let center = UNUserNotificationCenter.current()
        center.delegate = self
        center.requestAuthorization(options: [.alert, .sound]) { ok, _ in
            DispatchQueue.main.async { self.authorized = ok }
        }
    }

    func received(_ url: URL, kind: TransferKind) {
        pending.append((url, kind))
        guard !flushScheduled else { return }
        flushScheduled = true
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.5) { self.flush() }
    }

    func post(title: String, body: String, open path: URL? = nil) {
        guard authorized else {
            // Fallback when notification permission wasn't granted.
            let script = "display notification \"\(escape(body))\" with title \"\(escape(title))\""
            let p = Process()
            p.executableURL = URL(fileURLWithPath: "/usr/bin/osascript")
            p.arguments = ["-e", script]
            try? p.run()
            return
        }
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        content.sound = .default
        if let path { content.userInfo = ["path": path.path] }
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: UUID().uuidString, content: content, trigger: nil))
    }

    private func flush() {
        flushScheduled = false
        let items = pending
        pending.removeAll()
        guard !items.isEmpty else { return }
        let shots = items.filter { $0.1 == .screenshot }.count
        let files = items.count - shots
        var parts: [String] = []
        if shots > 0 { parts.append(shots == 1 ? "1 screenshot" : "\(shots) screenshots") }
        if files > 0 { parts.append(files == 1 ? "1 file" : "\(files) files") }
        let body = items.count == 1 ? items[0].0.lastPathComponent : items.map { $0.0.lastPathComponent }.prefix(3).joined(separator: ", ")
            + (items.count > 3 ? "…" : "")
        // One item: reveal it. Several: open the folder of the last one.
        post(title: "Received " + parts.joined(separator: " and "), body: body,
             open: items.count == 1 ? items[0].0 : items.last!.0.deletingLastPathComponent())
    }

    private func escape(_ s: String) -> String {
        s.replacingOccurrences(of: "\\", with: "\\\\").replacingOccurrences(of: "\"", with: "\\\"")
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification,
                                withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void) {
        completionHandler([.banner, .sound])
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse,
                                withCompletionHandler completionHandler: @escaping () -> Void) {
        if let path = response.notification.request.content.userInfo["path"] as? String {
            let url = URL(fileURLWithPath: path)
            var isDir: ObjCBool = false
            if FileManager.default.fileExists(atPath: path, isDirectory: &isDir), !isDir.boolValue {
                NSWorkspace.shared.activateFileViewerSelecting([url])
            } else {
                NSWorkspace.shared.open(url)
            }
        }
        completionHandler()
    }
}
