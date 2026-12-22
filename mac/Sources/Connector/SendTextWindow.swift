import AppKit

/// Small floating composer that prefills with the current clipboard and sends to the phone on ⌘↩.
final class SendTextWindowController: NSWindowController, NSWindowDelegate {
    private let textView = NSTextView()
    private let counter = NSTextField(labelWithString: "")
    private let sendButton = NSButton(title: "Send", target: nil, action: nil)
    private let onSend: (String) -> Void

    init(phoneName: String, onSend: @escaping (String) -> Void) {
        self.onSend = onSend
        let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 420, height: 220),
                              styleMask: [.titled, .closable],
                              backing: .buffered, defer: false)
        window.title = "Send Text to \(phoneName)"
        window.isReleasedWhenClosed = false
        window.level = .floating
        super.init(window: window)
        window.delegate = self
        buildContent()
    }

    required init?(coder: NSCoder) { fatalError() }

    func present() {
        // Prefill with the clipboard whenever we re-open — that's the whole point of this flow.
        let pasteboard = NSPasteboard.general.string(forType: .string) ?? ""
        textView.string = pasteboard
        updateCounter()
        if let w = window { w.center() }
        NSApp.activate(ignoringOtherApps: true)
        showWindow(nil)
        window?.makeFirstResponder(textView)
        textView.selectAll(nil)
    }

    private func buildContent() {
        guard let content = window?.contentView else { return }
        content.wantsLayer = true

        let scroll = NSScrollView(frame: NSRect(x: 16, y: 56, width: 388, height: 128))
        scroll.hasVerticalScroller = true
        scroll.borderType = .bezelBorder
        scroll.autoresizingMask = [.width, .height]
        textView.isRichText = false
        textView.font = NSFont.systemFont(ofSize: 13)
        textView.isAutomaticQuoteSubstitutionEnabled = false
        textView.isAutomaticDashSubstitutionEnabled = false
        textView.isAutomaticTextReplacementEnabled = false
        textView.allowsUndo = true
        textView.delegate = self
        textView.textContainer?.widthTracksTextView = true
        textView.autoresizingMask = [.width]
        scroll.documentView = textView
        content.addSubview(scroll)

        counter.frame = NSRect(x: 16, y: 20, width: 200, height: 18)
        counter.font = .systemFont(ofSize: 11)
        counter.textColor = .secondaryLabelColor
        counter.autoresizingMask = [.maxXMargin, .minYMargin]
        content.addSubview(counter)

        let cancel = NSButton(title: "Cancel", target: self, action: #selector(cancelClicked))
        cancel.bezelStyle = .rounded
        cancel.keyEquivalent = "\u{1b}"  // Esc
        cancel.frame = NSRect(x: 230, y: 12, width: 80, height: 32)
        cancel.autoresizingMask = [.minXMargin, .minYMargin]
        content.addSubview(cancel)

        sendButton.bezelStyle = .rounded
        sendButton.target = self
        sendButton.action = #selector(sendClicked)
        sendButton.keyEquivalent = "\r"  // Return / ⌘Return
        sendButton.keyEquivalentModifierMask = [.command]
        sendButton.frame = NSRect(x: 318, y: 12, width: 86, height: 32)
        sendButton.autoresizingMask = [.minXMargin, .minYMargin]
        content.addSubview(sendButton)
    }

    private func updateCounter() {
        let n = textView.string.count
        counter.stringValue = n == 1 ? "1 char" : "\(n) chars"
        sendButton.isEnabled = !textView.string.isEmpty
    }

    @objc private func sendClicked() {
        let text = textView.string
        guard !text.isEmpty else { return }
        onSend(text)
        window?.close()
    }

    @objc private func cancelClicked() { window?.close() }

    func windowWillClose(_ notification: Notification) {
        // Nothing to clean up; we keep the controller alive for re-use.
    }
}

extension SendTextWindowController: NSTextViewDelegate {
    func textDidChange(_ notification: Notification) { updateCounter() }
}
