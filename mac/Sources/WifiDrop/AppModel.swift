import Foundation
import AppKit
import UserNotifications

final class Transfer: ObservableObject, Identifiable {
    enum Direction { case incoming, outgoing }
    enum State: Equatable { case waiting, running, done, failed(String) }

    let id = UUID()
    let name: String
    let direction: Direction
    let peerName: String
    let size: Int64
    @Published private(set) var bytes: Int64 = 0
    @Published private(set) var state: State = .waiting
    @Published private(set) var speed: Double = 0      // bytes per second
    @Published private(set) var savedURL: URL?
    private var started: Date?

    init(name: String, direction: Direction, peerName: String, size: Int64) {
        self.name = name; self.direction = direction; self.peerName = peerName; self.size = size
    }

    var isFinished: Bool {
        if case .failed = state { return true }
        return state == .done
    }

    var fraction: Double { size > 0 ? min(1, Double(bytes) / Double(size)) : (state == .done ? 1 : 0) }

    // Thread-safe updaters (hop to main).
    func report(_ n: Int64) {
        DispatchQueue.main.async { [self] in
            if started == nil { started = Date() }
            if state == .waiting { state = .running }
            bytes = n
            let elapsed = Date().timeIntervalSince(started!)
            if elapsed > 0.2 { speed = Double(n) / elapsed }
        }
    }

    func complete(_ n: Int64, savedURL: URL? = nil) {
        DispatchQueue.main.async { [self] in
            let elapsed = started.map { Date().timeIntervalSince($0) } ?? 0
            bytes = n
            if elapsed > 0.05 { speed = Double(n) / elapsed }
            self.savedURL = savedURL
            state = .done
            AppModel.shared.transferFinished(self)
        }
    }

    func fail(_ msg: String) {
        DispatchQueue.main.async { [self] in
            state = .failed(msg)
            AppModel.shared.transferFinished(self)
        }
    }
}

final class AppModel: ObservableObject {
    static let shared = AppModel()
    static let receiveDir = ProcessInfo.processInfo.environment["WIFIDROP_RECEIVE_DIR"]
        .map { URL(fileURLWithPath: $0) }
        ?? FileManager.default.homeDirectoryForCurrentUser   // e.g. /Users/<you>/WifiDrop
            .appendingPathComponent("WifiDrop", isDirectory: true)

    @Published var phones: [Phone] = []
    @Published var selectedPhoneID: String?
    @Published var transfers: [Transfer] = []
    @Published var pin: String?
    @Published var serverStatus = "Starting…"
    @Published var paired: [Peer] = []

    private let server = Server()
    private let browser = PhoneBrowser()
    private var pending: [(URL, Phone, Transfer)] = []
    private var active = 0
    private var uploaders: [UUID: Uploader] = [:]
    private let maxParallel = 3
    private var pinTimer: Timer?
    private var activity: NSObjectProtocol?
    private let canNotify = Bundle.main.bundleIdentifier != nil

    private init() {
        // Keep the server responsive even when the app is in the background (no App Nap).
        activity = ProcessInfo.processInfo.beginActivity(
            options: [.userInitiatedAllowingIdleSystemSleep], reason: "WifiDrop file server")
        paired = PeerStore.shared.all()
        server.onStatus = { [weak self] s in DispatchQueue.main.async { self?.serverStatus = s } }
        server.start()
        if let testPin = ProcessInfo.processInfo.environment["WIFIDROP_TEST_PIN"] {
            PinBox.shared.setFixed(testPin)
        }
        browser.onChange = { [weak self] phones in self?.updatePhones(phones) }
        browser.start()
        if canNotify {
            UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound]) { _, _ in }
        }
    }

    var selectedPhone: Phone? { phones.first { $0.id == selectedPhoneID } }

    private var testSendDone = false

    private func updatePhones(_ list: [Phone]) {
        phones = list
        // Test hook: auto-send these files to the first paired phone (only when WIFIDROP_TEST_SEND is set).
        if !testSendDone, let paths = ProcessInfo.processInfo.environment["WIFIDROP_TEST_SEND"],
           let phone = list.first(where: { $0.paired }) {
            testSendDone = true
            selectedPhoneID = phone.id
            send(paths.split(separator: ":").map { URL(fileURLWithPath: String($0)) })
        }
        if selectedPhone == nil || selectedPhone?.paired == false {
            selectedPhoneID = list.first(where: { $0.paired })?.id ?? list.first?.id
        }
    }

    // MARK: Pairing

    func startPairing() {
        pin = PinBox.shared.newPin(validFor: 120)
        pinTimer?.invalidate()
        pinTimer = Timer.scheduledTimer(withTimeInterval: 120, repeats: false) { [weak self] _ in
            PinBox.shared.clear(); self?.pin = nil
        }
    }

    func cancelPairing() {
        PinBox.shared.clear(); pin = nil; pinTimer?.invalidate()
    }

    func didPair(_ peer: Peer) {
        cancelPairing()
        paired = PeerStore.shared.all()
        phones = phones   // refresh paired badges
        if selectedPhone == nil || selectedPhone?.paired == false {
            selectedPhoneID = phones.first(where: { $0.id == peer.id })?.id ?? selectedPhoneID
        }
        notify("Paired with \(peer.name)", body: "You can now send files both ways.")
    }

    func forget(_ peer: Peer) {
        PeerStore.shared.remove(peer.id)
        paired = PeerStore.shared.all()
        phones = phones
    }

    // MARK: Transfers

    func add(_ t: Transfer) { transfers.insert(t, at: 0); trimHistory() }

    func clearFinished() {
        transfers.removeAll { $0.isFinished }
    }

    private func trimHistory() { if transfers.count > 200 { transfers.removeLast(transfers.count - 200) } }

    /// Queue files (folders are expanded) to the selected phone.
    func send(_ urls: [URL]) {
        guard let phone = selectedPhone else { return }
        for url in expand(urls) {
            let size = (try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize).map(Int64.init) ?? 0
            let t = Transfer(name: url.lastPathComponent, direction: .outgoing, peerName: phone.name, size: size)
            add(t)
            pending.append((url, phone, t))
        }
        startNext()
    }

    private func expand(_ urls: [URL]) -> [URL] {
        var out: [URL] = []
        for url in urls {
            var isDir: ObjCBool = false
            guard FileManager.default.fileExists(atPath: url.path, isDirectory: &isDir) else { continue }
            if isDir.boolValue {
                let e = FileManager.default.enumerator(at: url, includingPropertiesForKeys: [.isRegularFileKey],
                                                       options: [.skipsHiddenFiles])
                while let f = e?.nextObject() as? URL {
                    if (try? f.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) == true { out.append(f) }
                }
            } else {
                out.append(url)
            }
        }
        return out
    }

    private func startNext() {
        while active < maxParallel, !pending.isEmpty {
            let (url, phone, t) = pending.removeFirst()
            guard let peer = PeerStore.shared.peer(phone.id) else {
                t.fail("Not paired — pair from the phone first"); continue
            }
            active += 1
            let uploader = Uploader(file: url, endpoint: phone.endpoint, peer: peer, transfer: t)
            uploaders[t.id] = uploader
            uploader.start { [weak self] err in
                guard let self else { return }
                self.uploaders[t.id] = nil
                self.active -= 1
                if let err { t.fail(err) } else { t.complete(t.size) }
                self.startNext()
            }
        }
    }

    func transferFinished(_ t: Transfer) {
        guard t.direction == .incoming else {
            if case .failed(let msg) = t.state { notify("Send failed: \(t.name)", body: msg) }
            return
        }
        if t.state == .done { notify("Received \(t.name)", body: "From \(t.peerName)") }
    }

    func openReceiveFolder() {
        try? FileManager.default.createDirectory(at: Self.receiveDir, withIntermediateDirectories: true)
        NSWorkspace.shared.open(Self.receiveDir)
    }

    private func notify(_ title: String, body: String) {
        guard canNotify else { return }
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        UNUserNotificationCenter.current().add(
            UNNotificationRequest(identifier: UUID().uuidString, content: content, trigger: nil))
    }
}
