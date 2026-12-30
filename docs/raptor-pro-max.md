# CR-Scan Raptor Pro Max (`0x0C11`) — Hardware Verification & Experiment Log

**CR-ROAR** (*Remote Orbbec Android Relay*, `https://github.com/oszczech/cr-roar`) is a streamlined fork of
**[CR-BYOB](https://github.com/NickLD/CR-BYOB)** by **[NickLD](https://github.com/NickLD)** (MIT License), tuned and
verified on the **Creality CR-Scan Raptor Pro Max (`2BC5:0C11`)**. Provided as-is with no warranty.

## Test environment

- **Scanner**: Creality CR-Scan Raptor Pro Max (`USB 2BC5:0C11`, decimal PID `3089`, `SCANNER_RAPTORPROMAX`, fw `1.5.9`, MX6600)
- **Scanner power**: External 12V DC via a USB-C PD power bank with a 12V barrel trigger cable (scanner data plugged directly into phone USB-C at USB 3 SuperSpeed)
- **Phone / OS**: Google Pixel 9 running **GrapheneOS (Android 17, API 37)**
- **PC client**: **Creality Scan 4.3.5** on Windows over home 5 GHz Wi-Fi
- **Observed USB topology (`0x0C11`)**: Pioneer layout (`VC0` Depth/`IR_R`, `VC2` IR/`IR_L`, `VC4` Color RGB, `HID6` IMU), zero blocked HostProtocol opcodes, SCR light tags `0xB1`/`0xB2`/`0xB4` (Blue Laser) and `0xA2` (Infrared speckle)
- **Observed `0xFC3` hardware ceilings (`fw 1.5.9`)**:
  - Blue Laser (`Laser Lines Scan`): `1920×1200 ≤ 50 fps`, `1520×1200 ≤ 60 fps`, `1320×1040 ≤ 60 fps`
  - Infrared (`Chip Scale Speckle Scan`): `1280×800 ≤ 30 fps`, Color `1280×800 ≤ 30 fps`
  - Infrared (`Sensor Binned Speckle Scan`): `960×600 ≤ 60 fps` (capped at `30 fps` in `fps_cap` for Wi-Fi/spec headroom)

## What was tried, what failed in logs, and what fixed it

Every change below came directly from paired phone (`bridge.jsonl`) and PC Creality Scan 4.3.5 logs:

| Area | What was tried / observed | Root cause found in logs | Verified fix |
|---|---|---|---|
| **Blue Laser RLE (`v0.3.0`, `v0.4.0`)** | Initial `0x0C11` entry inherited `0x06A8`'s `ir_synth_min_fw.RLE = 10107` and single-threaded RLE encoding with a blocking ~200 ms `rle_probe`. | High-res `1920×1200` Blue Laser frames needed lower CPU latency and direct `0xFC3` capping; early firmware versions risked being gated from RLE. | Set `ir_synth_min_fw: {"RLE": 0}`, disabled blocking `rle_probe` by default, parallelized `RleCodec` across 2 horizontal stripes (~2× faster, bit-exact), and added pipelined RTSP TX + 4-packet coalescing + WMM DSCP QoS (`AF41`/`EF`). |
| **USB scan-stop stability (`v0.5.0`)** | After multiple back-to-back scans, streams showed sudden bursts of `drop_size`/`drop_sync` errors (`uvcErrors=576`), ending in `uvc_requeue_failed` → `usb_reap_null` → mid-stream `USB_DEVICE_DETACHED`. | `TEARDOWN` interrupted `streamThread`; `UvcCapture.close()` called `wait(100)` without clearing `Thread.interrupted()`, aborting URB drain at `0 ms` with **30–83 active URBs** still queued in Linux xHCI. Those zombie URBs stole packets from the *next* scan and leaked ~600 native `UsbRequest` handles. | Added uninterruptible drain waits (`awaitDrain`, save/clear/restore `Thread.interrupted()`) in `UvcCapture`, `ImuServer`, `SharedIrCapture`, and `RtspServer.TxPipe` so every cancelled URB is reaped cleanly before closing. |
| **Infrared stereo sync (`v0.3.0`)** | Infrared mode initially had severe frame timeouts and poor tracking even when all packets arrived. | `VS1` (`IR_R`), `VS3` (`IR_L`), and `VS5` (`COLOR`) share one 1 µs hardware UVC PTS clock (`IR_L` and `IR_R` match to `0 µs`), while phone arrival jitter pushed pairs outside Creality Scan's 25 ms `FrameSync` window. | Enabled `pts_timestamps: true` and skipped rejected `0x70`/`0x12` pre-stream XU writes (`ir_pre_stream_props: []`). |
| **Infrared speckle quality (`v0.3.0` → `v0.5.0`)** | Tried `q=98` (official default → saturated Wi-Fi on speckle frames), then dropped to `q=90` (smooth Wi-Fi, but room scans triggered `InsufficientPoints` 15× while `960×600` frames shrank to 14 KB on dim walls). | Static `q=90` used 5× coarser quantization than `q=98`, wiping out faint 850 nm structured-light dots on binned `960×600` room walls even though Wi-Fi had plenty of headroom (2–21 Mbit/s per eye). | Added resolution-aware `ir_jpeg_quality_binned: 97` (`960×600`) and `ir_jpeg_quality: 94` (`1280×800`) + shared adaptive quality backoff (`IrGate`) across both IR eyes so stereo disparity sees identical quantization and backs off *only* if Wi-Fi saturates. |
| **Color MJPG spike & RGBD Texture lag (`v0.5.0`)** | RGBD Texture scans stalled (`Scan #3`: 22 frames in 78 s; `Scan #13`: 178 frames in 57 s) with hundreds of OrbbecSDK `Wait for frame timeout=100` logs. | After `GAIN=1` / `EXPOSURE_AUTO=1` on `VC4`, `VS5 MJPG 1280×800@20` jumped from `122 KB` to **368–460 KB/frame** (`50–74 Mbit/s`, plus trailing DMA zero-padding). A `2 MB` kernel TCP send buffer + 5-frame capture queue built up **400–707 ms** of Color lag and 497 dropped frames. | Added `ColorJpeg` (O(1) trailing padding trim past JPEG EOI, `256 KB` Color `SO_SNDBUF`, queue capped `≤ 3`, async `TxPipe`, and adaptive `q82/q74` re-encoding *only* when oversized `>= 180 KB` frames stall or drop — 100% lossless passthrough on clean links). |
| **Paired IR decimation (`v0.3.0` → `v0.5.0`)** | Blue Laser sessions accumulated 501 unpaired IR frames during brief Wi-Fi dips. | A `4 MB` (`8 MB` kernel) IR send buffer hid congestion for ~650 ms, `IrGate` waited 2 s before reacting, and it stepped back to `k=1` when only *one* IR eye reported clean while the other was still dropping. | Right-sized IR `SO_SNDBUF` to `1 MB`, added 1 s write-pressure reporting, required **all** active IR ports to be clean before relaxing `k` or quality, and reset `IrGate` cleanly between scans. |
| **Discovery identity race (`v0.3.0`)** | Starting the bridge or replugging USB occasionally made Creality Scan see an Otter (`SubDevicePid=1754`) instead of Raptor Pro Max. | GVCP answered discovery before USB probe finished opening the scanner. | Gated GVCP discovery ACKs on `scannerReady`. |
| **Creality Scan 4.3.5 Mirror & WebRTC (`v0.3.0` → `v0.5.0`)** | Mirror showed "outdated app" (`TitleType 5001`), New Scan didn't distinguish Blue Laser vs Infrared, background reconnects stalled on **46 consecutive unanswered WebRTC offers**, and hidden tracks decoded 60 fps off-screen for 30 minutes. | Mirror advertised `1.4.3` instead of `1.5.1`; `WebView.pauseTimers()` froze background Chromium signaling timers; `<video>` detach alone didn't stop WebRTC track decoding. | Advertised `1.5.1`, wired live `scan.paramsSync` for adaptive Blue Laser / Infrared New Scan UI, removed `pauseTimers()`, serialized `onOffer`, added a 5 s offer-answer watchdog (peer reset → WebView recreate), muted hidden/backgrounded `MediaStreamTrack`s, and added amber edge-glow + haptics on `InsufficientPoints`. |
| **Wi-Fi toggle & Android 17 / GrapheneOS (`v0.3.0` → `v0.4.0`)** | Accidental Wi-Fi toggle left stale sockets wedged; Android 17 / GrapheneOS restricts LAN access behind `ACCESS_LOCAL_NETWORK`. | Missing `TRANSPORT_WIFI` loss callback and API 37 local-network permission flow. | Added live `ConnectivityManager` Wi-Fi monitoring + one-tap **Turn on Wi-Fi** + auto-rebind/reconnect, targeted API 37 with `ACCESS_LOCAL_NETWORK` permission flow, `network_security_config.xml`, `data_extraction_rules.xml`, and Vanadium WebView compatibility. |
| **12V external power (`v0.3.0`)** | Dashboard fired misleading "No external power" / brown-out warnings even though the Raptor Pro Max was powered via its 12V barrel plug. | Upstream assumed all scanners were USB bus-powered like the Otter. | Added `"external_power": true` for the Raptor family (`0x06A8`, `0x0C00`, `0x0C03`, `0x0C11`). |
| **Hardening, streamlining & scanner diagnostics (`v0.6.0`)** | Removed Play flavor, self-updater, community reporting, and bundled docs/images; audited full USB/RTSP/Mirror/logging paths. | Found upper-16-bit masked XU bypass, `ColorJpeg` 6 s oscillation, `BridgeService` Start/Stop race, Wi-Fi-toggle interference on Ethernet/P2P, WebRTC stale callbacks, and sparse offline USB/UVC export info. | Fixed verified reliability & security bugs and added `scanner-diagnostics.json` + binary `usb-descriptors.bin` (zero secrets) to exported log zips. |
| **Opcode `26` fix & full-codebase audit (`v0.7.0`)** | Independent audit against captured `bridge.jsonl` (`fw 1.5.9`) found `v0.6.0`–`v0.6.2` rejecting Creality Scan 4.3.5's 12-byte `opcode=26` (`GET_CMD_VER`) queries; audited USB/P2P/RTSP/Mirror/redaction/backup paths. | `v0.6.0` misclassified read-only 12-byte opcode `26` (`GET_CMD_VER`) as a 16-byte `SET_PROPERTY` write; also found P2P/URB/Mirror/backup edge cases. | Restricted `isSetPropertyOpcode` to opcode `2` and enforced exact 12-byte read-only framing for opcode `26`; fixed all audited reliability/redaction/backup issues. |
| **ICU4C regex fix, `IrPairs`, default 128 KB USB & `:mirror` isolation (`v0.7.2`–`v0.8.0`)** | Pixel 9 (Android 17) crashed on `v0.7.0`/`v0.7.1` launch (`RTSP_HOSTNAME` ICU4C POSIX syntax); earlier tests showed 104 UVC errors on 16 KB URBs and WebView updates killing `BridgeService`. | Android's ICU4C rejects unescaped `[:` inside `[...]`; 16 KB URBs caused ~8–10× extra interrupts; Chromium WebView shared the bridge process. | Fixed all regexes (verified via native ICU4C), enabled 128 KB USB transfers by default with fallback, added `IrPairs` lockstep pairing, and moved Mirror into `android:process=":mirror"` (`BIND_IMPORTANT` rank forwarding). Verified live on Pixel 9 + Raptor Pro Max (`v0.8.0`): **92,160 Blue Laser URBs @ 40 fps with 0 UVC errors**, `2,804/2,804/2,804` IR+Color frames, `108 ms` USB replug, `0` `play: AbortError`, `0` raw IP leaks. |
| **Clean-room audit & full hardening (`v0.8.1`)** | 5-way 100%-file-coverage audit inspected all bundled models, USB/XU shutdown, LAN/Mirror DoS surfaces, JSONL redaction, and CI workflows. | Bundled JSON still carried upstream RE notes / `loc_key` strings; found edge-case USB shutdown UAF, XU `wireReqId`/length, GVCP pre-policy flood, unconfirmed LAN Mirror auto-connect, nested JSONL redaction, and `android-37.0` CI gaps. | Rewrote `mirror-protocol.json` in clean-room English, stripped RE addresses/`sdk_class` from `scanners.json`, and hardened USB/XU/GVCP/NetworkMonitor/Mirror/LogExport/CI (verified by **228 tests / 32 suites**, `0` lint errors, `41/41` native ICU4C regexes, and binary APK scan). |

## Practical tips for scanning small rooms in Infrared mode (`0x0C11`)

Even over direct USB, scanning blank painted walls in Infrared mode is physically challenging for structured light (in
our paired PC logs, direct USB on white walls had 27.6% tracking hit rate, while CR-ROAR with `Large + Geometry +
Exclude flat base OFF` reached 76.8%). For the best results in small rooms:

1. **Raise Scanning Distance to `1200 mm` in Creality Scan on PC**: Raptor Pro Max's Large/Body IR mode supports
   `200–1200 mm`, but Creality Scan defaults to `200–800 mm` and hides this slider from the mobile RPC protocol.
2. **Turn OFF "Exclude flat base" (`PlaneRemove`)**: flat-plane removal tries to strip floors and walls and destroys
   tracking in rooms (the app's Infrared Large/Body settings sheet now shows a live amber warning if this is ON or if
   the PC distance cap is `≤ 850 mm`).
3. **Keep 3D structure or visual texture in frame**:
   - **Large (`960×600`) + Geometry** works best along room corners, doorframes, shelves, and furniture (stay
     `0.4–1.1 m` away and pan smoothly).
   - For blank painted walls, place a few geometric/textured reference anchors (chairs, boxes, posters, or painter's
     tape crosses) and use **Texture (RGBD)** mode with even room lighting.

## Credits

Original [CR-BYOB](https://github.com/NickLD/CR-BYOB) architecture, protocol reverse engineering, and documentation by
**[NickLD](https://github.com/NickLD)** (MIT License).
