# WifiDrop

[![Download for macOS](https://img.shields.io/badge/Download-macOS%20DMG-blue?logo=apple)](https://github.com/chinmayjoshi03/WifiDrop/releases/latest/download/WifiDrop.dmg)
[![Download for Android](https://img.shields.io/badge/Download-Android%20APK-green?logo=android)](https://github.com/chinmayjoshi03/WifiDrop/releases/latest/download/WifiDrop.apk)

Send files between your Mac and your Android phone over Wi‑Fi — **byte‑for‑byte identical**
(no recompression, original name, format and size), fast, with no cloud and no internet needed.

- **Android → Mac**: in any app select files → **Share** → **WifiDrop**. Files land in `~/WifiDrop` (the WifiDrop folder in your home folder).
- **Mac → Android**: drag files onto the WifiDrop menu‑bar window (or click *Choose files…*).
  Files land in the phone's `Download/WifiDrop` folder (visible in Files / Gallery).
- Every transfer is verified with SHA‑256 on both ends; a mismatch is reported as a failure.

Both devices must be on the **same Wi‑Fi network**.

## Install (pre-built)

| Platform | Download | Notes |
|---|---|---|
| macOS 13+ | [WifiDrop.dmg](https://github.com/chinmayjoshi03/WifiDrop/releases/latest/download/WifiDrop.dmg) | Open the DMG, drag WifiDrop to Applications. First launch: allow **local network** access and **incoming connections**. |
| Android 10+ | [WifiDrop.apk](https://github.com/chinmayjoshi03/WifiDrop/releases/latest/download/WifiDrop.apk) | Enable *Install from unknown sources* in Settings (or tap the APK in your browser's Downloads). |

## Build & run

### Mac (macOS 13+, only Command Line Tools needed — no Xcode)
```bash
cd mac
./scripts/bundle.sh          # builds build/WifiDrop.app
open build/WifiDrop.app
```
Move `build/WifiDrop.app` to `/Applications` if you like. First launch: macOS asks to allow
**local network** access and possibly **incoming connections** — allow both.

### Android (Android 10+)
```bash
cd android
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
Or open the `android` folder in Android Studio and press Run.

## Pair once
1. Mac: click the WifiDrop menu‑bar icon → **Pair new phone** → a 6‑digit PIN appears.
2. Phone: open WifiDrop → your Mac is listed → **Pair** → enter the PIN.

After that both directions work automatically. Unknown devices on the network are rejected.

## Speed
- Files are streamed in 1 MB chunks straight from disk to the socket (never loaded fully into memory).
- The SHA‑256 is computed while streaming — the file is read only once.
- Up to 3 files are sent in parallel (helps a lot with many small photos).
- Android holds a high‑performance / low‑latency Wi‑Fi lock during transfers so the radio does not
  drop into power‑save; the Mac app disables App Nap for its server.
- Real‑world speed is limited by your Wi‑Fi: use **5 GHz / Wi‑Fi 6** and stay near the router
  for best results (typically 30–100+ MB/s).
- Using the phone's **hotspot** also works (the Mac joins it). Some phones' hotspots are
  2.4 GHz only (e.g. 72 Mbit/s 802.11n), which caps transfers at roughly 6–8 MB/s; a 5 GHz
  router is much faster.

## Tested
On a moto g86 power 5G (Android 16) ⇄ MacBook Air over the phone's 2.4 GHz hotspot:
500 MB phone → Mac via the Share sheet and 200 MB Mac → phone, both byte‑identical (SHA‑256),
~6 MB/s (the link's limit). Loopback on the Mac: 1 GB at ~1.4 GB/s.

## Protocol (v1)
Each device runs a plain HTTP/1.1 server and advertises it via Bonjour / mDNS as
`_wifidrop._tcp` with TXT keys `id`, `name`, `platform` (`mac` | `android`).

| Request | Purpose |
|---|---|
| `GET /ping` | → `{"id","name","platform"}` |
| `POST /pair` body `{"pin","id","name","platform"}` | Only while the receiver shows a PIN. → `{"token","id","name","platform"}`. 403 on wrong PIN (5 tries per PIN). |
| `POST /upload` | Raw file bytes as the body. Headers: `Content-Length`, `X-Device-Id`, `X-Token`, `X-File-Name` (percent‑encoded UTF‑8), `X-File-Mtime` (ms, optional). → `{"sha256","savedAs","bytes"}`. 401 if not paired. |

The sender compares the returned `sha256` with the one it computed while sending.
The token from pairing is stored on both sides and used for both directions.
