# CR-ROAR

**Remote Orbbec Android Relay** *(or, you know, a Raptor ROARs)* — a lean, standalone proof-of-concept Android Scan Bridge and Mirror viewer for **Creality CR-Scan Raptor / Raptor Pro / Raptor Pro Max** and other Orbbec-based Creality 3D scanners.

This is a proof-of-concept fork of **[CR-BYOB](https://github.com/NickLD/CR-BYOB)** by **[NickLD](https://github.com/NickLD)** (MIT License). The main changes in this fork are:

- **Full Creality CR-Scan Raptor Pro Max (`2BC5:0C11`, fw `1.5.9`) compatibility & tuning:** parallel 2-stripe Blue Laser RLE (`39.8 fps` at `1920×1200@40`), 1 µs hardware UVC PTS stereo sync for Infrared, resolution-aware IR JPEG + adaptive Color MJPG spike protection, uninterruptible USB URB drain, larger 128 KB USB transfers (with automatic fallback), and `opcode 26` (`GET_CMD_VER`) support.
- **Full Android 17 (API 37) and GrapheneOS compatibility:** `ACCESS_LOCAL_NETWORK` permission flow, isolated `:mirror` WebView process (so Vanadium/WebView updates or OOM kills never stop `BridgeService`), strict HTTPS-only WebView policy, no-backup exclusions, and **zero Google Play Services**.
- **Refactored & stripped down strictly to scanning:** cleaned up everything not directly needed for USB-to-LAN scanning and Mirror — removing upstream's optional community device-compatibility reporting, built-in self-updater (`REQUEST_INSTALL_PACKAGES` removed), Play flavor, bundled offline docs/images, and funding links — leaving a minimal, fully offline app (**~382 KB** / `373 KiB` release APK).
- **Hardened stability, clean-room hygiene & diagnostics:** refactored modular codebase with **230 automated unit & loopback tests** (32 suites), clean-room bundled models, USB/XU/Mirror/LAN hardening, lockstep left/right IR frame pairing (`IrPairs`), dual-process structure-preserving redacted log export (`bridge.jsonl` + `mirror.jsonl`), Creality Scan 4.3.5 Mirror protocol (`1.5.1`), and native Android ICU4C regex verification (`41/41`).

### What this fork is not

- **Not a maintained Play Store app:** There are no plans to publish or maintain CR-ROAR on the Google Play Store.
- **No planned general maintenance:** This repository is shared as a personal proof-of-concept with no roadmap, issue triage, or guarantee of future updates for other scanners, phones, or Creality Scan / Android releases.
- **Not a replacement for upstream CR-BYOB:** If you want an actively maintained multi-scanner project, check upstream **[CR-BYOB](https://github.com/NickLD/CR-BYOB)**.

Other Orbbec scanners should hopefully still work, **but this fork has only been tested on real hardware with a Creality CR-Scan Raptor Pro Max** (on a Google Pixel 9 running GrapheneOS / Android 17, with Creality Scan 4.3.5).

---

## Disclaimer (As-Is)

- **Provided as-is, with no warranty:** This is an unofficial personal proof-of-concept fork released under the [MIT License](LICENSE). There is no guarantee of ongoing maintenance, updates, or support.
- **Not affiliated with Creality or Orbbec:** Independent community software; not endorsed by or supported by Creality or Orbbec.
- **Hardware coverage:** Verified on real hardware **only** with CR-Scan Raptor Pro Max (`2BC5:0C11`, fw `1.5.9`) on Google Pixel 9 (GrapheneOS / Android 17). Use on other scanners or Android devices at your own risk.
- **Trusted networks only:** Like Creality's official Scan Bridge, the scanner bridge protocol has no built-in authentication. Use it only on networks you trust, or choose **This phone only** mode.

---

## How to Use

Plug the scanner into an Android phone over USB 3, and **Creality Scan** on your PC discovers and uses it over Wi-Fi, Wi-Fi Direct, or Ethernet just like Creality's official Scan Bridge — with a live Mirror viewer and scan controls right on the phone.

1. **Install the APK:** Download the signed release APK from **[Releases](https://github.com/oszczech/cr-roar/releases)** (or [build it yourself](#build--verify-yourself) below).
   - *Upgrade note:* The app ID is `com.crroar.bridge`. Versions up to `v0.7.0` (and upstream CR-BYOB) used `com.crbyob.bridge`, so Android treats them as a separate app — **uninstall the old app first** (settings start fresh, so note your Wi-Fi Direct name/password beforehand if you want to keep them).
2. **Grant permissions:** Open **CR-ROAR** and follow the first-run cards explaining each Android permission (see [Android Permissions](#android-permissions-and-why-each-is-needed) below).
3. **Connect & start:** Supply 12 V power to the scanner (or use a powered USB 3 hub for bus-powered scanners), plug USB 3 into the phone, pick your network interface (**Home Wi-Fi**, **Wi-Fi Direct**, **Ethernet**, or **This phone only**), and tap **Start**.
   - *Tip (Pixel 9 / Raptor Pro Max):* **Experimental → Larger USB transfers** is enabled by default on Android 9+ (with automatic fallback to standard payload sizes if a phone refuses 128 KB transfers), cutting USB interrupts ~8–10× and eliminating steady-state UVC errors during 40 fps Blue Laser testing.
4. **Scan from Creality Scan:** Open **Creality Scan** on your PC — the phone appears automatically as a Scan Bridge.
5. **Mirror viewer *(optional)*:** Click **Mobile connection** in Creality Scan to auto-connect the phone's live 3D/IR/RGB Mirror view with Start / Pause / Finish / Delete, scan setup, and laser/exposure controls.

For hardware test logs and small-room Infrared tips, see **[docs/raptor-pro-max.md](docs/raptor-pro-max.md)**.

---

## Android Permissions (and Why Each Is Needed)

Unfortunately, Android requires quite a few permissions to bridge a USB 3 camera scanner over a local network. CR-ROAR explains every runtime permission before Android prompts for it and makes **zero internet calls**.

### Runtime permissions (Android asks you)

| Permission | Required? | Why Android requires it | What CR-ROAR actually does |
|---|---|---|---|
| **Camera** (`CAMERA`) | **Required** | Android 9+ blocks apps from opening USB Video Class (UVC) cameras via `UsbManager` unless they hold `CAMERA`. | Opens the USB scanner's video endpoints only. **Never** opens or uses the phone's own cameras. |
| **Local network** (`ACCESS_LOCAL_NETWORK`) | **Required on Android 17+** | Android 17 (API 37) blocks LAN TCP/UDP/broadcast/WebRTC traffic unless allowed (listed under *Nearby devices*). Ignored on Android 8–16. | Lets Creality Scan on your PC discover the bridge (`UDP 3956`), stream scanner video/IMU (`TCP 8090`, `8554–8888`, `8900`), and run Mirror (`57301`/`57308`). |
| **Notifications** (`POST_NOTIFICATIONS`) | Optional *(Android 13+)* | Foreground services must show an ongoing status notification while running. | Shows bridge status + a **Stop** button while running. Sends no other notifications. |
| **Nearby Wi-Fi devices** (`NEARBY_WIFI_DEVICES`, `neverForLocation`) | Optional *(Wi-Fi Direct only, Android 13+)* | Required by Android to create a Wi-Fi Direct (`DIRECT-SB-CRROAR`) group for direct phone-to-PC scanning. | Only requested if you choose **Wi-Fi Direct** mode. Not needed for Home Wi-Fi or Ethernet. |
| **Location** (`ACCESS_FINE_LOCATION` + `ACCESS_COARSE_LOCATION`) | Optional *(Required for Wi-Fi Direct on Android ≤ 12)* | Android hides the connected Wi-Fi SSID behind Location (and Android 12+ requires requesting `COARSE` alongside `FINE`). | Used only to show your Wi-Fi network name and warn about 2.4 GHz or weak signal. **Never** reads, stores, or transmits your GPS/location. |
| **USB device access** *(per-device system prompt)* | **Required** | Android asks before granting USB access when you plug the scanner in. | Grants access to that scanner only. Tick *"Always open CR-ROAR"* if you want auto-launch on plug-in. |

### Normal (install-time) manifest permissions

- `INTERNET`, `ACCESS_NETWORK_STATE`, `CHANGE_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE` — local LAN/Wi-Fi/Ethernet sockets, GVCP UDP broadcast discovery, Wi-Fi Direct group setup, and live Wi-Fi disconnect recovery. *(No internet servers are contacted; `network_security_config.xml` disables cleartext WebView traffic.)*
- `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_CONNECTED_DEVICE` — keeps the USB scanner bridge running reliably while the screen is off or Mirror is open.
- `WAKE_LOCK` — prevents CPU/Wi-Fi sleep from stalling active scans.
- `VIBRATE` — optional tracking-lost haptic feedback in the Mirror viewer.

**Not requested:** no `REQUEST_INSTALL_PACKAGES` (no self-updater), no Storage/Files access, no Microphone, no Contacts, no Phone state, and no Google Play Services.

---

## Build & Verify Yourself

You are welcome (and encouraged) to inspect the source and rebuild the APK yourself.

### Build from source

**Prerequisites:**
- **JDK 17** (e.g., Eclipse Temurin 17)
- **Android SDK** with **`platforms;android-37.0`** (Android 17) and **`build-tools;37.0.0`** (`ANDROID_HOME` set)

```bash
git clone https://github.com/oszczech/cr-roar.git
cd CR-ROAR/android
./gradlew :CRROAR:testDebugUnitTest :CRROAR:lintDebug :CRROAR:assembleDebug :CRROAR:assembleRelease
```

Built APKs are written to `android/CRROAR/build/outputs/apk/debug/` and `android/CRROAR/build/outputs/apk/release/`.

- **Signing your own release build:** Without signing config, `assembleRelease` produces an unsigned APK. To sign with your own keystore, set the environment variables `CRROAR_KEYSTORE`, `CRROAR_KEYSTORE_PASSWORD`, `CRROAR_KEY_ALIAS`, and `CRROAR_KEY_PASSWORD` (or place `storeFile`, `storePassword`, `keyAlias`, `keyPassword` in a git-ignored `android/keystore.properties`).

### Verify a release APK or your own build

1. **Check the download SHA-256** against the `.apk.sha256` file attached to the release:
   ```bash
   # Linux / macOS
   sha256sum -c CR-ROAR-0.8.2.apk.sha256
   ```
   ```powershell
   # Windows PowerShell
   Get-FileHash -Algorithm SHA256 CR-ROAR-0.8.2.apk
   ```
2. **Verify the APK signature & signing certificate** (using `apksigner` from Android SDK `build-tools`):
   ```bash
   apksigner verify --print-certs CR-ROAR-0.8.2.apk
   ```
   Official CR-ROAR release APKs (`v0.7.0+`, `CN=CR-ROAR Release`, 4096-bit RSA, APK Signature Scheme v2) match this **Signer #1 certificate SHA-256 digest**:
   ```text
   29d16e0d5ea30a5bde72c8b5f390397ea25eae9a36ce71f071b66b4ea552f38c
   ```
3. **Inspect permissions, package ID, and SDK targets** inside any APK:
   ```bash
   aapt2 dump badging CR-ROAR-0.8.2.apk
   ```
   Verify `package: name='com.crroar.bridge'`, `targetSdkVersion:'37'`, and that neither `REQUEST_INSTALL_PACKAGES` nor Google Play Services is present.
4. **Run the full test & lint suite from source:**
   ```bash
   cd android
   ./gradlew :CRROAR:testDebugUnitTest :CRROAR:lintDebug :CRROAR:lintVitalRelease
   ```
   As of `v0.8.2`, this runs **230 unit & loopback tests** across **32 suites** with **0 lint errors** (including automated checks for clean-room assets, `:mirror` process isolation, regex syntax safety, and build-time guards against upstream/external endpoints).

---

## Compared to CR-BYOB

CR-ROAR forked from **[CR-BYOB](https://github.com/NickLD/CR-BYOB)** at `v0.2.23`. Upstream CR-BYOB may continue evolving independently — this table reflects how CR-ROAR (`v0.8.2`) differs from that fork base:

| Area | Upstream CR-BYOB *(at fork base `v0.2.23`)* | CR-ROAR (`v0.8.2`) |
|---|---|---|
| **App ID & bridge names** | `com.crbyob.bridge`, `CRBYOB…` SN, `DIRECT-SB-CRBYOB-…` | `com.crroar.bridge`, `CRROAR…` SN, `DIRECT-SB-CRROAR` *(do not install side-by-side)* |
| **Target scanner hardware** | Otter, Ferret Pro, Sermoon S1, Raptor | Tuned & hardware-verified on **CR-Scan Raptor Pro Max (`0x0C11`)**; includes Raptor family (`0x06A8`/`0x0C00`/`0x0C03`), Otter, Sermoon, Ferret + UVC auto-detection |
| **Android 17 & GrapheneOS** | Older target SDK; no Android 17 local-network permission flow | Targets **API 37 (Android 17)** with `ACCESS_LOCAL_NETWORK` UX, Vanadium WebView compatibility, strict no-backup/HTTPS defaults, zero Play Services |
| **Scope & footprint** | Includes community device-compatibility reporting, built-in updater (`REQUEST_INSTALL_PACKAGES`), Play flavor, bundled offline docs/images, and funding links (~1.9 MB APK) | **Refactored strictly for scanning** — cleaned up everything not directly related to scanning/mirroring, standalone-only, clean-room bundled models, zero outbound internet calls (**~382 KB** / `373 KiB` release APK) |
| **Blue Laser RLE pipeline** | Single-threaded RLE, periodic blocking `rle_probe`, `fw ≥ 1.1.7` gate on inherited Raptor entries | **Parallel 2-stripe RLE** (~5 ms/frame, `39.8 fps` at `1920×1200@40`), `rle_probe` off, pipelined RTSP TX, WMM DSCP QoS (`AF41`/`EF`), `0xFC3` ceilings |
| **Infrared & Color tuning** | Standard IR JPEG quality; direct Color passthrough | **1 µs hardware UVC PTS** stereo sync, lockstep left/right IR pairing (`IrPairs`, arrival-jitter safe on non-PTS scanners), resolution-aware IR JPEG (`q=97` binned / `q=94` full) + shared `IrGate` backoff, `ColorJpeg` EOI trim & spike protection |
| **USB & protocol safety** | Standard URB stop/drain; no XU destructive-write deny-list; 128 KB transfers opt-in | **Uninterruptible URB drain** + refcounted shutdown (`0` leaked URBs), **Larger USB transfers ON by default** (Android 9+, with automatic fallback), `URGENT_AUDIO` USB reaper priority, ~20 ms URB retry cadence, IMU auto-restart with per-client rings, `≥ 1 s` slow XU reply tolerance, monotonic XU `wireReqId`/length matching, XU destructive-write deny-list + exact `opcode 26` (`GET_CMD_VER`) framing |
| **Mirror viewer & isolation** | Runs in bridge process; protocol `1.4.3`; background `WebView.pauseTimers()` stall risk | Isolated **`android:process=":mirror"`** (`BIND_IMPORTANT` foreground rank forwarding, dedicated `mirror.xml` prefs — WebView updates/OOMs never stop scanning), Creality Scan 4.3.5 **protocol `1.5.1`**, confirmed-host/private-link auto-connect gating, 64 KiB signaling caps, adaptive Blue Laser / IR `scan.paramsSync` UI, OOM/crash backoff, refusal-reason retention, 12-try cap, Wi-Fi auto-reconnect, Lights & Exposure laser slider & small-room IR warnings |
| **Unsupported / new scanners** | Edit `models/scanners.json` & rebuild | Automatic UVC descriptor role inference + in-app **Choose scanner profile…**, **Import scanners.json** (depth/bounds-validated, blocking privileged XU overrides), and `suggestedModelEntry` in log zips (no `adb` needed) |
| **Diagnostics & privacy** | Basic redacted text logs | `scanner-diagnostics.json` + binary `usb-descriptors.bin` + dual-process redacted logs (`bridge.jsonl` & `mirror.jsonl`) with streaming JSON redaction (nested objects/arrays, IPv4-in-IPv6, MACs, SSIDs, hostnames, serials hidden; Wi-Fi RSSI preserved) |
| **Codebase & verification** | Monolithic core classes | Refactored modular architecture (size-capped core/UI/Mirror classes), **230 unit & loopback tests** (32 suites), native Android ICU4C regex verification, and strict network-policy isolation |

---

## Hardware & Requirements

- **Phone:** **Android 14 or newer recommended**, with USB host (OTG) and a **USB 3 SuperSpeed** port. USB 2 is too slow for the scanner's video streams. Works on de-Googled GrapheneOS with no Play Services installed.
- **Older Android:** Installs on Android 8.0+ (API 26), but versions before 14 are not actively tested. Many **Android 10** phones can't open the scanner at all due to an OS bug that refuses USB cameras without showing a prompt.
- **Scanner power:**
  - **Raptor series (`0x0C11`, `0x06A8`, `0x0C00`, `0x0C03`):** Supply **12 V DC** to the scanner's barrel jack (wall adapter or a USB-C PD power bank with a 12 V barrel trigger cable) and connect the USB 3 data cable straight to the phone (or via a USB 3 hub).
  - **Bus-powered scanners (Otter, Ferret):** Use a **powered USB 3 hub** with USB-C PD pass-through so the phone does not brown out.
- **Network:** Pick one interface on the dashboard before tapping **Start**:
  - **Home Wi-Fi (5 GHz / 6 GHz):** Easiest when phone and PC are on the same router.
  - **Wi-Fi Direct (5 GHz):** Direct phone-to-PC link with no router (join the phone's `DIRECT-SB-CRROAR` network from Windows Wi-Fi settings).
  - **Gigabit Ethernet:** Most deterministic link using a powered USB-C hub with Gigabit Ethernet.
  - **This phone only:** Loopback-only mode for the CrealityScan mobile app on the same device (nothing exposed on the LAN).

---

## Supported Scanners & Using Other Devices

### Tested on hardware in CR-ROAR

| Scanner | USB PID (`2BC5:`) | Status | Notes |
|---|---|---|---|
| **CR-Scan Raptor Pro Max** | `0x0C11` | **Verified** | Tested end-to-end on hardware (fw `1.5.9`, Pixel 9 / GrapheneOS Android 17, Creality Scan 4.3.5). |

### Included profiles (not hardware-tested in CR-ROAR)

| Scanner | USB PID (`2BC5:`) | Status | Notes |
|---|---|---|---|
| **CR-Scan Raptor** | `0x06A8` | Unverified in CR-ROAR | Pioneer layout, 1 µs UVC PTS, q94/q97 IR JPEG, RLE ≥ fw `1.1.7`, 12 V supply. |
| **CR-Scan Raptor Pro** | `0x0C03` | Unverified in CR-ROAR | Inherits Raptor + RLE enabled on `1.0.x` firmware, parallel + cross lasers. |
| **CR-Scan Raptor X** | `0x0C00` | Unverified in CR-ROAR | Inherits Raptor + RLE enabled on `1.0.x` firmware, parallel + cross lasers. |
| **CR-Scan Otter** | `0x06DA` | Verified upstream (CR-BYOB) | Not re-tested in CR-ROAR (powered USB 3 hub required). |
| **CR-Scan Otter Lite / Basic** | `0x0C04`, `0x0C09` | Unverified in CR-ROAR | Inherits Otter layout. |
| **Sermoon S1 / X1** | `0x0C06`, `0x0C05` | Unverified in CR-ROAR | S1 interleaved stereo IR + 180° left-IR rotation + UVC PTS; X1 dual-VS IR. |
| **CR-Scan Ferret / Pro** | `0x069C`, `0x06A1` | Unverified / Verified upstream | Ferret Pro verified upstream in CR-BYOB (powered USB 3 hub required). |

### Bringing up a different or newer Orbbec scanner (no `adb` required)

1. **Plug it in and try Auto first:** CR-ROAR detects any Orbbec (`0x2BC5`) device and automatically infers stereo IR, depth, and color streams from its UVC descriptors when the PID is not in `models/scanners.json`.
2. **Try an existing profile:** Stop the bridge, scroll to **Experimental → Scanner compatibility**, and tap **Choose scanner profile…** to run your scanner with an existing profile (for example, `CR-Scan Raptor (0x06A8)` or `CR-Scan Otter (0x06DA)`). The bridge still reports your scanner's real USB PID to Creality Scan.
3. **Create & import a custom `scanners.json`:** Tap **Export log** with the scanner connected, open `scanner-diagnostics.json` from the zip, copy the ready-to-use `suggestedModelEntry` snippet into a small JSON file like `{"models": {"0x0C99": { ... }}}`, and load it via **Experimental → Import scanners.json** (validated before saving; tap **Reset** anytime to revert).

---

## Diagnostic Log Export

Tap **Export log** on the dashboard to save/share a diagnostic `.zip` useful for troubleshooting scanner detection, USB/UVC profiles, frame drops, or Mirror issues.

**Included in the archive:**
- `scanner-diagnostics.json` — structured snapshot of app/device info, attached USB VID/PID/speed/interfaces/endpoints, probed firmware/hardware/chipset versions, parsed UVC VideoControl/VideoStreaming/HID descriptors, Extension Unit control lengths, matched `scanners.json` model & stream roles, active `0xFC3` effective profile ceilings, `IrGate` state, per-port RTSP/IMU counters, Wi-Fi band capabilities, and session latency histograms.
- `usb-descriptors.bin` — raw binary USB device & configuration descriptors (contains zero USB string descriptors or serial numbers).
- `summary.txt` — pinned scanner setup events and chronologically merged recent bridge & Mirror activity.
- `bridge.1.jsonl` / `bridge.jsonl` — full redacted bridge JSONL logs.
- `mirror.1.jsonl` / `mirror.jsonl` — full redacted `:mirror` process JSONL logs (when present).
- `stream-map.json`, `scanners-override.json`, `runs/*.json` — local overrides and crash records, if present.

**Never included / automatically redacted:**
- `p2p.json`, `wifi.json`, and app `SharedPreferences` (`bridge.xml`, `mirror.xml`) are never added to the archive (and are excluded from Android device transfers).
- Passwords, passphrases, tokens, secrets, Wi-Fi SSIDs/BSSIDs, client lists, MAC addresses, scanner/bridge serial numbers, PC hostnames, RTSP credentials, and raw IPv4/IPv6 addresses (replaced consistently with `ip1`, `ip2`, `host1`, …) are scrubbed.

---

## Security & Safety

- **Unauthenticated bridge protocol:** Like Creality's official Scan Bridge, GVCP / HostProtocol / RTSP / IMU have no built-in authentication. Run the bridge only on trusted networks, or select **This phone only** for local-only scanning.
- **Interface isolation:** TCP servers and Mirror broadcast discovery enforce the active network policy (and reject mismatched interfaces).
- **Scanner XU safety filter:** `Otter` enforces a strict opcode allow-list, blocks destructive `OP_SET_PROPERTY` (opcode `2`) writes (reboot, recovery/bootloader, factory restore, calibration/device reset — IDs `57, 62, 102, 108, 110`, including upper-16-bit masked IDs) unless explicitly allow-listed in local overrides, and enforces exact 12-byte read-only framing on `OP_GET_CMD_VER` (opcode `26`).

---

## Credits & License

CR-ROAR is built on **[CR-BYOB](https://github.com/NickLD/CR-BYOB)**, originally created by **[NickLD](https://github.com/NickLD)**. NickLD conceived the DIY Android Scan Bridge approach, reverse-engineered the Orbbec/Creality Scan Bridge and Mirror protocols, and built the original Android bridge and Mirror architecture.

Licensed under the **[MIT License](LICENSE)**. Not affiliated with, endorsed by, or supported by Creality or Orbbec.
