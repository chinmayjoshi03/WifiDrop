import Foundation
import Network
import CryptoKit

/// HTTP server that receives files from paired phones and handles pairing.
final class Server {
    private var listener: NWListener?
    private let queue = DispatchQueue(label: "wifidrop.listener")
    var onStatus: ((String) -> Void)?

    func start() {
        do {
            let l = try NWListener(using: fastTCPParameters())
            var txt = NWTXTRecord()
            txt["id"] = Identity.id
            txt["name"] = Identity.name
            txt["platform"] = "mac"
            l.service = NWListener.Service(name: Identity.name, type: Proto.serviceType,
                                           domain: nil, txtRecord: txt.data)
            l.stateUpdateHandler = { [weak self] state in
                switch state {
                case .ready:
                    self?.onStatus?("Ready to receive")
                case .failed(let err):
                    self?.onStatus?("Server error: \(err.localizedDescription)")
                    l.cancel()
                    self?.queue.asyncAfter(deadline: .now() + 3) { self?.start() }
                default: break
                }
            }
            l.newConnectionHandler = { [weak self] conn in self?.handle(conn) }
            l.start(queue: queue)
            listener = l
        } catch {
            onStatus?("Server error: \(error.localizedDescription)")
        }
    }

    private func handle(_ conn: NWConnection) {
        conn.start(queue: DispatchQueue(label: "wifidrop.conn"))
        let reader = HTTPReader(conn)
        reader.readHead(isResponse: false) { [weak self] head in
            guard let self, let head else { conn.cancel(); return }
            switch (head.method, head.path) {
            case ("GET", "/ping"):
                sendJSON(conn, status: 200, Identity.json)
            case ("POST", "/pair"):
                self.handlePair(head, reader, conn)
            case ("POST", "/upload"):
                self.handleUpload(head, reader, conn)
            default:
                sendJSON(conn, status: 404, ["error": "not found"])
            }
        }
    }

    private func handlePair(_ head: HTTPHead, _ reader: HTTPReader, _ conn: NWConnection) {
        reader.readSmallBody(length: head.contentLength) { body in
            guard let body,
                  let obj = try? JSONSerialization.jsonObject(with: body) as? [String: Any],
                  let pin = obj["pin"] as? String, let id = obj["id"] as? String else {
                sendJSON(conn, status: 400, ["error": "bad request"]); return
            }
            guard PinBox.shared.consume(pin) else {
                sendJSON(conn, status: 403, ["error": "Wrong or expired PIN"]); return
            }
            let peer = Peer(id: id, name: obj["name"] as? String ?? "Phone",
                            platform: obj["platform"] as? String ?? "android",
                            token: randomHex(bytes: 32))
            PeerStore.shared.add(peer)
            var reply = Identity.json
            reply["token"] = peer.token
            sendJSON(conn, status: 200, reply)
            DispatchQueue.main.async { AppModel.shared.didPair(peer) }
        }
    }

    private func handleUpload(_ head: HTTPHead, _ reader: HTTPReader, _ conn: NWConnection) {
        guard let id = head.headers["x-device-id"], let token = head.headers["x-token"],
              let peer = PeerStore.shared.verify(id: id, token: token) else {
            sendJSON(conn, status: 401, ["error": "Not paired"]); return
        }
        let name = sanitizeFileName(head.headers["x-file-name"]?.removingPercentEncoding ?? "file")
        let length = head.contentLength
        let dir = AppModel.receiveDir
        let fm = FileManager.default
        try? fm.createDirectory(at: dir, withIntermediateDirectories: true)
        let tmp = dir.appendingPathComponent(".\(UUID().uuidString).wifidrop-part")
        guard fm.createFile(atPath: tmp.path, contents: nil),
              let fh = try? FileHandle(forWritingTo: tmp) else {
            sendJSON(conn, status: 500, ["error": "Cannot write to \(dir.path)"]); return
        }

        let transfer = Transfer(name: name, direction: .incoming, peerName: peer.name, size: length)
        DispatchQueue.main.async { AppModel.shared.add(transfer) }

        var hasher = SHA256()
        var received: Int64 = 0
        let throttle = Throttle()

        reader.readBody(length: length, chunk: { data in
            do { try fh.write(contentsOf: data) } catch { return false }
            hasher.update(data: data)
            received += Int64(data.count)
            if throttle.ready() { transfer.report(received) }
            return true
        }, done: { ok in
            try? fh.close()
            guard ok else {
                try? fm.removeItem(at: tmp)
                transfer.fail("Connection lost")
                conn.cancel()
                return
            }
            let digest = hasher.finalize().hex
            let dest = uniqueURL(in: dir, name: name)
            do {
                try fm.moveItem(at: tmp, to: dest)
            } catch {
                try? fm.removeItem(at: tmp)
                transfer.fail("Save failed")
                sendJSON(conn, status: 500, ["error": "save failed"])
                return
            }
            if let ms = head.headers["x-file-mtime"].flatMap(Double.init), ms > 0 {
                try? fm.setAttributes([.modificationDate: Date(timeIntervalSince1970: ms / 1000)],
                                      ofItemAtPath: dest.path)
            }
            sendJSON(conn, status: 200, ["sha256": digest, "savedAs": dest.lastPathComponent,
                                         "bytes": received])
            transfer.complete(received, savedURL: dest)
        })
    }
}
