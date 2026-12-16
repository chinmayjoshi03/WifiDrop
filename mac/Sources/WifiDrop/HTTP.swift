import Foundation
import Network
import CryptoKit

enum Proto {
    static let serviceType = "_wifidrop._tcp"
    static let chunkSize = 1 << 20          // 1 MB read/write chunks
    static let maxReceive = 4 << 20         // up to 4 MB per network read
}

/// TCP parameters tuned for bulk LAN transfer.
func fastTCPParameters() -> NWParameters {
    let tcp = NWProtocolTCP.Options()
    tcp.noDelay = true
    tcp.enableKeepalive = true
    tcp.connectionTimeout = 8
    let params = NWParameters(tls: nil, tcp: tcp)
    params.includePeerToPeer = false
    params.serviceClass = .responsiveData
    return params
}

struct HTTPHead {
    var method = ""
    var path = ""
    var status = 0
    var headers: [String: String] = [:]   // keys lower-cased

    var contentLength: Int64 { Int64(headers["content-length"] ?? "") ?? 0 }

    static func parse(_ data: Data, isResponse: Bool) -> HTTPHead? {
        let text = String(decoding: data, as: UTF8.self)
        let lines = text.components(separatedBy: "\r\n")
        guard let first = lines.first else { return nil }
        let parts = first.split(separator: " ", maxSplits: 2).map(String.init)
        guard parts.count >= 2 else { return nil }
        var head = HTTPHead()
        if isResponse {
            head.status = Int(parts[1]) ?? 0
        } else {
            head.method = parts[0].uppercased()
            head.path = parts[1].components(separatedBy: "?").first ?? parts[1]
        }
        for line in lines.dropFirst() where !line.isEmpty {
            guard let colon = line.firstIndex(of: ":") else { continue }
            let key = line[..<colon].trimmingCharacters(in: .whitespaces).lowercased()
            let value = line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
            head.headers[key] = value
        }
        return head
    }
}

/// Buffered reader over an NWConnection: reads an HTTP head, then streams the body.
final class HTTPReader {
    let conn: NWConnection
    private var buffer = Data()
    private static let separator = Data("\r\n\r\n".utf8)

    init(_ conn: NWConnection) { self.conn = conn }

    func readHead(isResponse: Bool, _ done: @escaping (HTTPHead?) -> Void) {
        if let range = buffer.range(of: Self.separator) {
            let headData = buffer.subdata(in: buffer.startIndex..<range.lowerBound)
            buffer = Data(buffer[range.upperBound...])
            done(HTTPHead.parse(headData, isResponse: isResponse))
            return
        }
        if buffer.count > 64 * 1024 { done(nil); return }
        conn.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [self] data, _, _, _ in
            guard let data, !data.isEmpty else { done(nil); return }
            buffer.append(data)
            readHead(isResponse: isResponse, done)
        }
    }

    /// Streams exactly `length` bytes. `chunk` returns false to abort.
    func readBody(length: Int64, chunk: @escaping (Data) -> Bool, done: @escaping (Bool) -> Void) {
        var remaining = length
        if !buffer.isEmpty && remaining > 0 {
            let take = Int(min(Int64(buffer.count), remaining))
            let first = Data(buffer.prefix(take))
            buffer = Data(buffer.dropFirst(take))
            remaining -= Int64(take)
            if !chunk(first) { done(false); return }
        }
        func loop() {
            if remaining <= 0 { done(true); return }
            let maxLen = Int(min(remaining, Int64(Proto.maxReceive)))
            conn.receive(minimumIncompleteLength: 1, maximumLength: maxLen) { data, _, _, _ in
                guard let data, !data.isEmpty else { done(false); return }
                remaining -= Int64(data.count)
                if !chunk(data) { done(false); return }
                loop()
            }
        }
        loop()
    }

    func readSmallBody(length: Int64, limit: Int64 = 1 << 16, _ done: @escaping (Data?) -> Void) {
        guard length <= limit else { done(nil); return }
        var body = Data()
        readBody(length: length, chunk: { body.append($0); return true }) { ok in done(ok ? body : nil) }
    }
}

func sendJSON(_ conn: NWConnection, status: Int, _ json: [String: Any]) {
    let body = (try? JSONSerialization.data(withJSONObject: json)) ?? Data()
    let reasons = [200: "OK", 400: "Bad Request", 401: "Unauthorized", 403: "Forbidden",
                   404: "Not Found", 500: "Internal Server Error"]
    let head = "HTTP/1.1 \(status) \(reasons[status] ?? "OK")\r\n" +
        "Content-Type: application/json\r\nContent-Length: \(body.count)\r\nConnection: close\r\n\r\n"
    conn.send(content: Data(head.utf8) + body, completion: .contentProcessed { _ in
        conn.cancel()
    })
}

extension SHA256.Digest {
    var hex: String { map { String(format: "%02x", $0) }.joined() }
}

func randomHex(bytes: Int) -> String {
    var gen = SystemRandomNumberGenerator()
    return (0..<bytes).map { _ in String(format: "%02x", UInt8.random(in: 0...255, using: &gen)) }.joined()
}

/// Percent-encodes everything except unreserved characters so the header stays ASCII.
func headerEncode(_ s: String) -> String {
    var allowed = CharacterSet.alphanumerics
    allowed.insert(charactersIn: "-._~")
    return s.addingPercentEncoding(withAllowedCharacters: allowed) ?? "file"
}

/// Makes a received file name safe to write to disk.
func sanitizeFileName(_ raw: String) -> String {
    var name = (raw as NSString).lastPathComponent
    name = name.replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: ":", with: "_")
    while name.hasPrefix(".") { name.removeFirst() }
    name = name.trimmingCharacters(in: .whitespacesAndNewlines)
    return name.isEmpty ? "file" : String(name.prefix(240))
}

func uniqueURL(in dir: URL, name: String) -> URL {
    let fm = FileManager.default
    var url = dir.appendingPathComponent(name)
    guard fm.fileExists(atPath: url.path) else { return url }
    let base = (name as NSString).deletingPathExtension
    let ext = (name as NSString).pathExtension
    var i = 1
    repeat {
        let candidate = ext.isEmpty ? "\(base) (\(i))" : "\(base) (\(i)).\(ext)"
        url = dir.appendingPathComponent(candidate)
        i += 1
    } while fm.fileExists(atPath: url.path)
    return url
}

func constantTimeEqual(_ a: String, _ b: String) -> Bool {
    let x = Array(a.utf8), y = Array(b.utf8)
    guard x.count == y.count else { return false }
    var diff: UInt8 = 0
    for i in 0..<x.count { diff |= x[i] ^ y[i] }
    return diff == 0
}

/// Fires at most every `interval` seconds; used to throttle UI progress updates.
final class Throttle {
    private var last = Date.distantPast
    let interval: TimeInterval
    init(_ interval: TimeInterval = 0.15) { self.interval = interval }
    func ready() -> Bool {
        let now = Date()
        if now.timeIntervalSince(last) >= interval { last = now; return true }
        return false
    }
}
