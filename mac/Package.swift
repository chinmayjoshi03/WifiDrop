// swift-tools-version:5.9
import PackageDescription

let package = Package(
    name: "WifiDrop",
    platforms: [.macOS(.v13)],
    targets: [
        .executableTarget(name: "WifiDrop", path: "Sources/WifiDrop")
    ]
)
