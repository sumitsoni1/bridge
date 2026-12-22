import AppKit

final class AppDelegate: NSObject, NSApplicationDelegate, NSMenuDelegate, NSWindowDelegate, NSDraggingDestination, ServerDelegate {
    private let statusItem = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
    private let server = Server()
    private let beacon = Beacon()
    private let notifier = Notifier()
    private let phone = PhoneLink()
    private var sendingStatus: String?
    private var pairing: PairingWindowController?
    private var textSender: SendTextWindowController?

    private let statusLine = NSMenuItem(title: "", action: nil, keyEquivalent: "")
    private let toggle = NSSwitch()

    private var enabled: Bool { Config.shared.data.enabled }
    private var pairedDevice: String? { Config.shared.data.pairedDevice }

    func applicationDidFinishLaunching(_ notification: Notification) {
        Config.shared.ensureFolders()
        notifier.setup()
        server.delegate = self
        buildMenu()
        // Files dropped on the menu bar icon go to the phone (the button's window forwards drags to its delegate).
        statusItem.button?.window?.registerForDraggedTypes([.fileURL])
        statusItem.button?.window?.delegate = self
        setReceiving(enabled)
    }

    /// Finder "Open With → Bridge", or files dropped on the app icon.
    func application(_ application: NSApplication, open urls: [URL]) { sendToPhone(urls) }

    // MARK: Menu

    private func buildMenu() {
        let menu = NSMenu()
        menu.delegate = self

        let toggleItem = NSMenuItem()
        let row = NSView(frame: NSRect(x: 0, y: 0, width: 250, height: 30))
        let label = NSTextField(labelWithString: "Receiving")
        label.font = .menuFont(ofSize: 0)
        label.frame = NSRect(x: 14, y: 6, width: 150, height: 18)
        toggle.frame = NSRect(x: 190, y: 4, width: 44, height: 22)
        toggle.target = self
        toggle.action = #selector(toggleChanged)
        row.addSubview(label)
        row.addSubview(toggle)
        toggleItem.view = row
        menu.addItem(toggleItem)

        statusLine.isEnabled = false
        menu.addItem(statusLine)
        menu.addItem(.separator())
        menu.addItem(item("Send Text to Phone…", #selector(sendTextToPhone)))
        menu.addItem(item("Send Files to Phone…", #selector(chooseFilesToSend)))
        menu.addItem(.separator())
        menu.addItem(item("Open Screenshots Folder", #selector(openScreenshots)))
        menu.addItem(item("Open Files Folder", #selector(openFiles)))
        menu.addItem(.separator())
        menu.addItem(item("Pair New Phone…", #selector(pairNewPhone)))
        menu.addItem(.separator())
        menu.addItem(item("Quit Bridge", #selector(quit), key: "q"))
        statusItem.menu = menu
    }

    private func item(_ title: String, _ action: Selector, key: String = "") -> NSMenuItem {
        let i = NSMenuItem(title: title, action: action, keyEquivalent: key)
        i.target = self
        return i
    }

    func menuWillOpen(_ menu: NSMenu) { refreshUI() }

    private func refreshUI() {
        toggle.state = enabled ? .on : .off
        if let sendingStatus {
            statusLine.title = sendingStatus
        } else if !enabled {
            statusLine.title = "Off — not receiving"
        } else if let device = pairedDevice {
            statusLine.title = "Paired with \(device)"
        } else {
            statusLine.title = "Waiting for phone to pair"
        }
        let symbol = enabled ? "iphone.and.arrow.forward" : "iphone.slash"
        if let img = NSImage(systemSymbolName: symbol, accessibilityDescription: "Bridge") {
            img.isTemplate = true
            statusItem.button?.image = img
            statusItem.button?.title = ""
        } else {
            statusItem.button?.title = enabled ? "📲" : "📵"
        }
    }

    // MARK: Actions

    @objc private func toggleChanged() { setReceiving(toggle.state == .on) }

    private func setReceiving(_ on: Bool) {
        Config.shared.update { $0.enabled = on }
        if on {
            do {
                try server.start()
                beacon.start(macId: Config.shared.data.macId)
            } catch {
                serverDidFail("Could not start: \(error)")
                return
            }
            // First time (no phone yet): show the QR code straight away.
            if pairedDevice == nil { showPairing() }
        } else {
            server.stop()
            beacon.stop()
            pairing?.close()
        }
        refreshUI()
    }

    @objc private func pairNewPhone() {
        if let device = pairedDevice {
            let alert = NSAlert()
            alert.messageText = "Pair a new phone?"
            alert.informativeText = "\(device) will be disconnected and must scan the new QR code to connect again."
            alert.addButton(withTitle: "Pair New Phone")
            alert.addButton(withTitle: "Cancel")
            NSApp.activate(ignoringOtherApps: true)
            guard alert.runModal() == .alertFirstButtonReturn else { return }
        }
        // A fresh key immediately locks out the previously paired phone.
        Config.shared.update {
            $0.key = Config.newKey()
            $0.pairedDevice = nil
            $0.phoneHost = nil
            $0.phonePort = nil
        }
        pairing?.close()
        pairing = nil
        if enabled { showPairing() } else { setReceiving(true) }
        refreshUI()
    }

    private func showPairing() {
        if pairing == nil { pairing = PairingWindowController() }
        pairing?.present()
    }

    // MARK: Sending to the phone

    @objc private func sendTextToPhone() {
        let phoneName = pairedDevice ?? "phone"
        guard pairedDevice != nil else {
            notifier.post(title: "No phone paired", body: "Choose “Pair New Phone…” in the Bridge menu first.")
            return
        }
        if textSender == nil {
            textSender = SendTextWindowController(phoneName: phoneName) { [weak self] text in
                self?.sendText(text)
            }
        }
        textSender?.present()
    }

    private func sendText(_ text: String) {
        let phoneName = pairedDevice ?? "phone"
        sendingStatus = "Sending text to \(phoneName)…"
        refreshUI()
        phone.sendText(text) { [weak self] preview, error in
            guard let self else { return }
            self.sendingStatus = nil
            self.refreshUI()
            if let error {
                self.notifier.post(title: "Couldn’t send text to \(phoneName)", body: error)
            } else {
                self.notifier.post(title: "Text sent to \(phoneName)", body: preview ?? "")
            }
        }
    }

    @objc private func chooseFilesToSend() {
        let panel = NSOpenPanel()
        panel.canChooseFiles = true
        panel.canChooseDirectories = false
        panel.allowsMultipleSelection = true
        panel.prompt = "Send"
        panel.message = "Choose files to send to \(pairedDevice ?? "your phone")"
        NSApp.activate(ignoringOtherApps: true)
        guard panel.runModal() == .OK else { return }
        sendToPhone(panel.urls)
    }

    private func sendToPhone(_ urls: [URL]) {
        guard !urls.isEmpty else { return }
        let phoneName = pairedDevice ?? "phone"
        guard pairedDevice != nil else {
            notifier.post(title: "No phone paired", body: "Choose “Pair New Phone…” in the Bridge menu first.")
            return
        }
        sendingStatus = "Sending to \(phoneName)…"
        refreshUI()
        phone.send(urls, progress: { [weak self] i, total, name, fraction in
            let pct = Int(fraction * 100)
            self?.sendingStatus = total > 1 ? "Sending \(i + 1) of \(total) · \(pct)%" : "Sending \(name) · \(pct)%"
            self?.refreshUI()
        }, completion: { [weak self] saved, failed in
            guard let self else { return }
            self.sendingStatus = nil
            self.refreshUI()
            if failed.isEmpty {
                self.notifier.post(title: saved.count == 1 ? "Sent to \(phoneName)" : "Sent \(saved.count) files to \(phoneName)",
                                   body: saved.count == 1 ? "\(saved[0]) · Downloads/Bridge" : "Saved in Downloads/Bridge")
            } else {
                let title = saved.isEmpty ? "Couldn’t send to \(phoneName)" : "\(failed.count) of \(urls.count) not sent"
                self.notifier.post(title: title, body: failed.count == 1 || Set(failed.map(\.1)).count == 1
                                   ? failed[0].1 : failed.map(\.0).joined(separator: ", "))
            }
        })
    }

    func draggingEntered(_ sender: NSDraggingInfo) -> NSDragOperation {
        droppedFiles(sender).isEmpty ? [] : .copy
    }

    func performDragOperation(_ sender: NSDraggingInfo) -> Bool {
        let urls = droppedFiles(sender)
        sendToPhone(urls)
        return !urls.isEmpty
    }

    private func droppedFiles(_ info: NSDraggingInfo) -> [URL] {
        info.draggingPasteboard.readObjects(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) as? [URL] ?? []
    }

    @objc private func openScreenshots() { open(Config.shared.screenshotsFolder) }
    @objc private func openFiles() { open(Config.shared.filesFolder) }

    private func open(_ url: URL) {
        Config.shared.ensureFolders()
        NSWorkspace.shared.open(url)
    }

    @objc private func quit() { NSApp.terminate(nil) }

    // MARK: ServerDelegate

    func serverDidPair(device: String) {
        Config.shared.update { $0.pairedDevice = device }
        pairing?.close()
        pairing = nil
        notifier.post(title: "Phone paired", body: "\(device) and this Mac can now send each other files.")
        refreshUI()
    }

    func serverDidReceive(_ url: URL, kind: TransferKind) {
        notifier.received(url, kind: kind)
    }

    func serverDidFail(_ message: String) {
        server.stop()
        beacon.stop()
        Config.shared.update { $0.enabled = false }
        refreshUI()
        let alert = NSAlert()
        alert.messageText = "Bridge couldn’t start receiving"
        alert.informativeText = message + "\n\nIs another copy of Bridge already running?"
        NSApp.activate(ignoringOtherApps: true)
        alert.runModal()
    }
}
