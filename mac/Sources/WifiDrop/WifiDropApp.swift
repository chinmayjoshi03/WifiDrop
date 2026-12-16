import SwiftUI
import AppKit
import UniformTypeIdentifiers

@main
struct WifiDropApp: App {
    @StateObject private var model = AppModel.shared

    init() {
        // Menu-bar only (no Dock icon) even when run outside an .app bundle.
        NSApplication.shared.setActivationPolicy(.accessory)
    }

    var body: some Scene {
        MenuBarExtra("WifiDrop", systemImage: "arrow.up.arrow.down.circle.fill") {
            ContentView().environmentObject(model)
        }
        .menuBarExtraStyle(.window)
    }
}

final class UIState: ObservableObject {
    @Published var dropTargeted = false
}

struct ContentView: View {
    @EnvironmentObject var model: AppModel
    // Plain ObservableObject instead of @State (which needs Xcode's macro plugin on newer SDKs).
    @StateObject private var ui = UIState()
    private var dropTargeted: Bool { ui.dropTargeted }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            header
            Divider()
            pairingSection
            phonesSection
            dropZone
            transfersSection
            Divider()
            footer
        }
        .padding(14)
        .frame(width: 360)
    }

    private var header: some View {
        HStack {
            Image(systemName: "arrow.up.arrow.down.circle.fill").font(.title2).foregroundStyle(.tint)
            VStack(alignment: .leading, spacing: 1) {
                Text("WifiDrop").font(.headline)
                Text("\(Identity.name) · \(model.serverStatus)").font(.caption).foregroundStyle(.secondary)
            }
            Spacer()
        }
    }

    @ViewBuilder private var pairingSection: some View {
        if let pin = model.pin {
            VStack(spacing: 6) {
                Text("Enter this PIN on your phone").font(.subheadline)
                Text(pin.prefix(3) + " " + pin.suffix(3))
                    .font(.system(size: 34, weight: .semibold, design: .monospaced))
                Text("Open WifiDrop on the phone → tap Pair next to this Mac. Valid for 2 minutes.")
                    .font(.caption).foregroundStyle(.secondary).multilineTextAlignment(.center)
                Button("Cancel") { model.cancelPairing() }.controlSize(.small)
            }
            .frame(maxWidth: .infinity)
            .padding(10)
            .background(RoundedRectangle(cornerRadius: 10).fill(Color.accentColor.opacity(0.12)))
        }
    }

    private var phonesSection: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Text("Phones").font(.subheadline.bold())
                Spacer()
                if model.pin == nil {
                    Button("Pair new phone") { model.startPairing() }.controlSize(.small)
                }
            }
            if model.phones.isEmpty {
                Text("No phones found. Open WifiDrop on your phone and make sure Receive is on and both are on the same Wi‑Fi.")
                    .font(.caption).foregroundStyle(.secondary)
            } else {
                ForEach(model.phones) { phone in
                    HStack {
                        Image(systemName: model.selectedPhoneID == phone.id ? "largecircle.fill.circle" : "circle")
                            .foregroundStyle(.tint)
                        Image(systemName: "iphone.gen3")
                        Text(phone.name)
                        Spacer()
                        Text(phone.paired ? "Paired" : "Not paired")
                            .font(.caption).foregroundStyle(phone.paired ? .green : .orange)
                    }
                    .contentShape(Rectangle())
                    .onTapGesture { model.selectedPhoneID = phone.id }
                }
            }
            let offline = model.paired.filter { p in !model.phones.contains { $0.id == p.id } }
            if !offline.isEmpty {
                ForEach(offline) { p in
                    HStack {
                        Image(systemName: "iphone.gen3.slash").foregroundStyle(.secondary)
                        Text(p.name).foregroundStyle(.secondary)
                        Spacer()
                        Text("Offline").font(.caption).foregroundStyle(.secondary)
                        Button { model.forget(p) } label: { Image(systemName: "xmark.circle") }
                            .buttonStyle(.borderless).help("Forget this phone")
                    }
                }
            }
        }
    }

    private var canSend: Bool { model.selectedPhone?.paired == true }

    private var dropZone: some View {
        VStack(spacing: 6) {
            Image(systemName: "tray.and.arrow.up").font(.title2)
            if let phone = model.selectedPhone, canSend {
                Text("Drop files here to send to \(phone.name)").font(.callout)
                Button("Choose files…") { chooseFiles() }.controlSize(.small)
            } else {
                Text("Pair a phone to send files to it").font(.callout).foregroundStyle(.secondary)
            }
        }
        .frame(maxWidth: .infinity, minHeight: 90)
        .background(
            RoundedRectangle(cornerRadius: 10)
                .strokeBorder(style: StrokeStyle(lineWidth: 1.5, dash: [6]))
                .foregroundStyle(dropTargeted ? Color.accentColor : Color.secondary.opacity(0.5))
        )
        .dropDestination(for: URL.self) { urls, _ in
            guard canSend else { return false }
            model.send(urls.filter { $0.isFileURL })
            return true
        } isTargeted: { ui.dropTargeted = $0 }
    }

    @ViewBuilder private var transfersSection: some View {
        if !model.transfers.isEmpty {
            HStack {
                Text("Transfers").font(.subheadline.bold())
                Spacer()
                Button("Clear finished") { model.clearFinished() }.buttonStyle(.borderless).font(.caption)
            }
            ScrollView {
                VStack(spacing: 8) {
                    ForEach(model.transfers) { TransferRow(transfer: $0) }
                }
            }
            .frame(maxHeight: 240)
        }
    }

    private var footer: some View {
        HStack {
            Button("Open received folder") { model.openReceiveFolder() }
            Spacer()
            Button("Quit") { NSApp.terminate(nil) }
        }
        .buttonStyle(.borderless)
        .font(.caption)
    }

    private func chooseFiles() {
        NSApp.activate(ignoringOtherApps: true)
        let panel = NSOpenPanel()
        panel.allowsMultipleSelection = true
        panel.canChooseDirectories = true
        panel.canChooseFiles = true
        panel.prompt = "Send"
        if panel.runModal() == .OK { model.send(panel.urls) }
    }
}

struct TransferRow: View {
    @ObservedObject var transfer: Transfer

    var body: some View {
        VStack(alignment: .leading, spacing: 3) {
            HStack(spacing: 6) {
                Image(systemName: transfer.direction == .incoming ? "arrow.down.circle" : "arrow.up.circle")
                    .foregroundStyle(.tint)
                Text(transfer.name).lineLimit(1).truncationMode(.middle)
                Spacer()
                statusIcon
            }
            .font(.callout)
            if transfer.state == .running || transfer.state == .waiting {
                ProgressView(value: transfer.fraction)
            }
            Text(detail).font(.caption2).foregroundStyle(.secondary).lineLimit(2)
        }
        .contentShape(Rectangle())
        .onTapGesture(count: 2) {
            if let url = transfer.savedURL { NSWorkspace.shared.activateFileViewerSelecting([url]) }
        }
    }

    @ViewBuilder private var statusIcon: some View {
        switch transfer.state {
        case .done:
            if let url = transfer.savedURL {
                Button { NSWorkspace.shared.activateFileViewerSelecting([url]) } label: {
                    Image(systemName: "magnifyingglass.circle")
                }.buttonStyle(.borderless).help("Show in Finder")
            }
            Image(systemName: "checkmark.circle.fill").foregroundStyle(.green)
        case .failed: Image(systemName: "exclamationmark.triangle.fill").foregroundStyle(.red)
        default: EmptyView()
        }
    }

    private var detail: String {
        let fmt = ByteCountFormatter()
        let size = fmt.string(fromByteCount: transfer.size)
        let speed = fmt.string(fromByteCount: Int64(transfer.speed)) + "/s"
        let dir = transfer.direction == .incoming ? "from" : "to"
        switch transfer.state {
        case .waiting: return "Waiting · \(size) \(dir) \(transfer.peerName)"
        case .running: return "\(fmt.string(fromByteCount: transfer.bytes)) of \(size) · \(speed)"
        case .done: return "\(size) \(dir) \(transfer.peerName) · avg \(speed) · verified ✓"
        case .failed(let msg): return msg
        }
    }
}
