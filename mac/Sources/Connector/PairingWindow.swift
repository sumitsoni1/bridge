import AppKit
import CoreImage

/// Window showing the pairing QR code. Closed automatically once the phone pairs.
final class PairingWindowController: NSWindowController {
    convenience init() {
        let cfg = Config.shared.data
        let macName = Host.current().localizedName ?? "Mac"
        let hosts = NetUtil.interfaces().map(\.address)
        let payload: [String: Any] = [
            "app": "connector", "v": 1, "id": cfg.macId, "name": macName,
            "port": Int(Wire.tcpPort), "hosts": hosts, "key": cfg.key,
        ]
        let json = String(data: try! JSONSerialization.data(withJSONObject: payload, options: [.sortedKeys]), encoding: .utf8)!

        let width: CGFloat = 360
        let content = NSView(frame: NSRect(x: 0, y: 0, width: width, height: 470))

        let title = NSTextField(labelWithString: "Pair your phone")
        title.font = .systemFont(ofSize: 18, weight: .semibold)
        title.alignment = .center
        title.frame = NSRect(x: 20, y: 420, width: width - 40, height: 26)

        let qrBox = NSView(frame: NSRect(x: (width - 300) / 2, y: 110, width: 300, height: 300))
        qrBox.wantsLayer = true
        qrBox.layer?.backgroundColor = NSColor.white.cgColor
        qrBox.layer?.cornerRadius = 12
        let qr = NSImageView(frame: qrBox.bounds.insetBy(dx: 18, dy: 18))
        qr.imageScaling = .scaleProportionallyUpOrDown
        qr.image = Self.qrImage(json, side: 264)
        qrBox.addSubview(qr)

        let hint = NSTextField(wrappingLabelWithString:
            "Open Bridge on your Android phone and tap “Scan QR to pair”.\n"
            + "Both devices must be on the same Wi-Fi or your phone's hotspot.")
        hint.alignment = .center
        hint.textColor = .secondaryLabelColor
        hint.frame = NSRect(x: 20, y: 44, width: width - 40, height: 54)

        let ips = NSTextField(labelWithString: hosts.isEmpty ? "No network connection" : "\(macName) · \(hosts.joined(separator: ", "))")
        ips.alignment = .center
        ips.font = .systemFont(ofSize: 11)
        ips.textColor = hosts.isEmpty ? .systemRed : .tertiaryLabelColor
        ips.frame = NSRect(x: 20, y: 16, width: width - 40, height: 16)

        [title, qrBox, hint, ips].forEach(content.addSubview)

        let window = NSWindow(contentRect: content.frame, styleMask: [.titled, .closable], backing: .buffered, defer: false)
        window.title = "Bridge"
        window.contentView = content
        window.isReleasedWhenClosed = false
        window.level = .floating
        window.center()
        self.init(window: window)
    }

    func present() {
        NSApp.activate(ignoringOtherApps: true)
        showWindow(nil)
        window?.makeKeyAndOrderFront(nil)
    }

    private static func qrImage(_ text: String, side: CGFloat) -> NSImage? {
        guard let filter = CIFilter(name: "CIQRCodeGenerator") else { return nil }
        filter.setValue(Data(text.utf8), forKey: "inputMessage")
        filter.setValue("M", forKey: "inputCorrectionLevel")
        guard let out = filter.outputImage else { return nil }
        let scale = max(1, (side * 2 / out.extent.width).rounded(.down))  // integer scale keeps modules sharp
        let scaled = out.transformed(by: CGAffineTransform(scaleX: scale, y: scale))
        let rep = NSCIImageRep(ciImage: scaled)
        let image = NSImage(size: NSSize(width: side, height: side))
        image.addRepresentation(rep)
        return image
    }
}
