import Foundation
import Network
import CryptoKit

struct Phone: Identifiable, Hashable {
    let id: String
    let name: String
    let platform: String
    let endpoint: NWEndpoint
    var paired: Bool { PeerStore.shared.peer(id) != nil }
}

/// Finds phones advertising `_wifidrop._tcp` on the local network.
final class PhoneBrowser {
    var onChange: (([Phone]) -> Void)?
    private var browser: NWBrowser?

    func start() {
        let b = NWBrowser(for: .bonjourWithTXTRecord(type: Proto.serviceType, domain: nil), using: .tcp)
        b.browseResultsChangedHandler = { [weak self] results, _ in
            var byID: [String: Phone] = [:]
            for r in results {
                guard case .bonjour(let txt) = r.metadata, let id = txt["id"], id != Identity.id,
                      case .service(let svcName, _, _, _) = r.endpoint else { continue }
                byID[id] = Phone(id: id, name: txt["name"] ?? svcName,
                                 platform: txt["platform"] ?? "?", endpoint: r.endpoint)
            }
            self?.onChange?(byID.values.sorted { $0.name < $1.name })
        }
        b.stateUpdateHandler = { [weak self] state in
            if case .failed = state {
                b.cancel()
                DispatchQueue.main.asyncAfter(deadline: .now() + 3) { self?.start() }
            }
        }
        b.start(queue: .main)
        browser = b
    }
}

/// Streams one file to a phone: headers, then raw bytes in 1 MB chunks, hashing as it goes.
final class Uploader {
    private let file: URL
    private let endpoint: NWEndpoint
    private let peer: Peer
    private let transfer: Transfer
    private let queue = DispatchQueue(label: "wifidrop.upload")
    private var conn: NWConnection?
    private var handle: FileHandle?
    private var hasher = SHA256()
    private var sent: Int64 = 0
    private var inFlight = 0
    private var eof = false
    private var finished = false
    private let throttle = Throttle()
    private var completion: ((String?) -> Void)?
    private static let window = 4   // chunks queued in the TCP stack at once

    init(file: URL, endpoint: NWEndpoint, peer: Peer, transfer: Transfer) {
        self.file = file; self.endpoint = endpoint; self.peer = peer; self.transfer = transfer
    }

    /// completion(nil) on success, otherwise an error message. Called on the main queue.
    func start(_ completion: @escaping (String?) -> Void) {
        self.completion = completion
        queue.async { [self] in
            do { handle = try FileHandle(forReadingFrom: file) } catch { finish("Can't read file"); return }
            let c = NWConnection(to: endpoint, using: fastTCPParameters())
            c.stateUpdateHandler = { [weak self] state in
                guard let self else { return }
                switch state {
                case .ready: self.sendHead()
                case .waiting(let e): self.finish("Phone unreachable (\(e.localizedDescription)). Is WifiDrop receiving on the phone?")
                case .failed(let e): self.finish("Connection failed: \(e.localizedDescription)")
                default: break
                }
            }
            conn = c
            c.start(queue: queue)
        }
    }

    private func sendHead() {
        let attrs = try? FileManager.default.attributesOfItem(atPath: file.path)
        let mtime = (attrs?[.modificationDate] as? Date).map { Int64($0.timeIntervalSince1970 * 1000) } ?? 0
        let head = "POST /upload HTTP/1.1\r\nHost: wifidrop\r\n" +
            "Content-Length: \(transfer.size)\r\n" +
            "X-Device-Id: \(Identity.id)\r\nX-Token: \(peer.token)\r\n" +
            "X-File-Name: \(headerEncode(file.lastPathComponent))\r\n" +
            "X-File-Mtime: \(mtime)\r\nConnection: close\r\n\r\n"
        conn?.send(content: Data(head.utf8), completion: .contentProcessed { [weak self] err in
            guard let self else { return }
            if err != nil { self.readResponse(); return }
            self.pump()
        })
    }

    private func pump() {
        guard !finished, let conn, let handle else { return }
        while !eof && inFlight < Self.window {
            let chunk: Data
            do { chunk = try handle.read(upToCount: Proto.chunkSize) ?? Data() } catch {
                finish("Read error"); return
            }
            if chunk.isEmpty { eof = true; break }
            hasher.update(data: chunk)
            sent += Int64(chunk.count)
            inFlight += 1
            if throttle.ready() { transfer.report(sent) }
            conn.send(content: chunk, completion: .contentProcessed { [weak self] err in
                guard let self else { return }
                self.inFlight -= 1
                if err != nil { self.readResponse(); return }
                self.pump()
            })
        }
        if eof && inFlight == 0 {
            if sent != transfer.size { finish("File changed while sending"); return }
            transfer.report(sent)
            readResponse()
        }
    }

    private var readingResponse = false
    private func readResponse() {
        guard !finished, !readingResponse, let conn else { return }
        readingResponse = true
        let reader = HTTPReader(conn)
        reader.readHead(isResponse: true) { [self] head in
            guard let head else { finish("Connection lost"); return }
            reader.readSmallBody(length: head.contentLength) { [self] body in
                let json = body.flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] } ?? [:]
                switch head.status {
                case 200:
                    let theirs = json["sha256"] as? String ?? ""
                    let ours = hasher.finalize().hex
                    if eof && theirs == ours { finish(nil) }
                    else { finish("Checksum mismatch — file was not received intact") }
                case 401: finish("Not paired — pair this phone again")
                default: finish(json["error"] as? String ?? "Phone replied \(head.status)")
                }
            }
        }
    }

    private func finish(_ error: String?) {
        guard !finished else { return }
        finished = true
        conn?.cancel()
        try? handle?.close()
        let done = completion
        DispatchQueue.main.async { done?(error) }
    }
}
