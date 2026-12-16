import Foundation

enum Identity {
    static let id: String = {
        let key = "wifidrop.deviceId"
        if let existing = UserDefaults.standard.string(forKey: key) { return existing }
        let fresh = UUID().uuidString.lowercased()
        UserDefaults.standard.set(fresh, forKey: key)
        return fresh
    }()
    static let name: String = Host.current().localizedName ?? "Mac"
    static var json: [String: Any] { ["id": id, "name": name, "platform": "mac"] }
}

struct Peer: Codable, Hashable, Identifiable {
    var id: String
    var name: String
    var platform: String
    var token: String
}

/// Paired devices, stored in ~/Library/Application Support/WifiDrop/peers.json (mode 0600).
final class PeerStore {
    static let shared = PeerStore()
    private let lock = NSLock()
    private var peers: [String: Peer] = [:]
    private let fileURL: URL

    private init() {
        let dir = ProcessInfo.processInfo.environment["WIFIDROP_DATA_DIR"].map { URL(fileURLWithPath: $0) }
            ?? FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
                .appendingPathComponent("WifiDrop", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        fileURL = dir.appendingPathComponent("peers.json")
        if let data = try? Data(contentsOf: fileURL),
           let list = try? JSONDecoder().decode([Peer].self, from: data) {
            peers = Dictionary(uniqueKeysWithValues: list.map { ($0.id, $0) })
        }
    }

    func all() -> [Peer] {
        lock.lock(); defer { lock.unlock() }
        return peers.values.sorted { $0.name < $1.name }
    }

    func peer(_ id: String) -> Peer? {
        lock.lock(); defer { lock.unlock() }
        return peers[id]
    }

    func verify(id: String, token: String) -> Peer? {
        guard let p = peer(id), constantTimeEqual(p.token, token) else { return nil }
        return p
    }

    func add(_ peer: Peer) {
        lock.lock(); peers[peer.id] = peer; lock.unlock()
        save()
    }

    func remove(_ id: String) {
        lock.lock(); peers[id] = nil; lock.unlock()
        save()
    }

    private func save() {
        let list = all()
        guard let data = try? JSONEncoder().encode(list) else { return }
        try? data.write(to: fileURL, options: .atomic)
        try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: fileURL.path)
    }
}

/// The PIN currently shown on screen. Thread-safe; at most 5 wrong guesses per PIN.
final class PinBox {
    static let shared = PinBox()
    private let lock = NSLock()
    private var pin: String?
    private var expires = Date.distantPast
    private var failures = 0

    func newPin(validFor seconds: TimeInterval) -> String {
        let p = String(format: "%06d", Int.random(in: 0...999_999))
        lock.lock(); pin = p; expires = Date().addingTimeInterval(seconds); failures = 0; lock.unlock()
        return p
    }

    /// Test hook: a fixed PIN (used only when WIFIDROP_TEST_PIN is set).
    func setFixed(_ p: String) {
        lock.lock(); pin = p; expires = .distantFuture; failures = 0; lock.unlock()
    }

    func clear() { lock.lock(); pin = nil; lock.unlock() }

    /// Returns true and invalidates the PIN if it matches.
    func consume(_ guess: String) -> Bool {
        lock.lock(); defer { lock.unlock() }
        guard let p = pin, Date() < expires else { return false }
        if constantTimeEqual(p, guess) { pin = nil; return true }
        failures += 1
        if failures >= 5 { pin = nil }
        return false
    }
}
