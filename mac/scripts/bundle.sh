#!/bin/bash
# Builds WifiDrop.app (release) into mac/build/.
set -euo pipefail
cd "$(dirname "$0")/.."
swift build -c release
APP=build/WifiDrop.app
rm -rf "$APP"
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources"
cp "$(swift build -c release --show-bin-path)/WifiDrop" "$APP/Contents/MacOS/WifiDrop"
cat > "$APP/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleName</key><string>WifiDrop</string>
  <key>CFBundleDisplayName</key><string>WifiDrop</string>
  <key>CFBundleIdentifier</key><string>app.wifidrop.mac</string>
  <key>CFBundleExecutable</key><string>WifiDrop</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>CFBundleShortVersionString</key><string>1.0</string>
  <key>CFBundleVersion</key><string>1</string>
  <key>LSMinimumSystemVersion</key><string>13.0</string>
  <key>LSUIElement</key><true/>
  <key>NSHighResolutionCapable</key><true/>
  <key>NSLocalNetworkUsageDescription</key>
  <string>WifiDrop finds your phone on the local Wi-Fi network to send and receive files.</string>
  <key>NSBonjourServices</key>
  <array><string>_wifidrop._tcp</string></array>
</dict>
</plist>
PLIST
codesign --force --sign - "$APP"
echo "Built $(pwd)/$APP"
