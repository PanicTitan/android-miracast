# Android Miracast (Pure-Native Windows 10/11 Wireless Monitor)

An Android Miracast (Wi-Fi Display / `[MS-MICE]`) receiver app engineered like **Samsung Second Screen**, turning Android tablets and phones into a low-latency wireless Windows 10/11 monitor (`Win + K`) with **100% native `MediaCodec` zero-copy rendering**, **native `AudioTrack` sound**, and full **Windows 11 UIBC HIDC input** (S-Pen stylus, 10-finger touch, mouse, keyboard, consumer media keys, and XInput-compatible W3C gamepad), powered by an embedded [Shizuku](https://github.com/rikkaapps/shizuku)-like wireless/local ADB & shell privilege service built directly into this single APK.

---

## Showcase

![Android Miracast Demo](/showcase/showcase.gif)

| Preset Selection | Floating Toolbar |
| :---: | :---: |
| ![Preset Selection](/showcase/presets.png) | ![Floating Toolbar](/showcase/toolbar.png) |

| Settings | Connector |
| :---: | :---: |
| ![Settings](/showcase/settings.png) | ![Connector](/showcase/connector.png) |

---

## Quick Start

1. **Install & launch** the APK on your Android device (Android 6.0+ / API 23+, Android 11+ recommended for Wireless Debugging).
2. **Grant runtime permissions** when prompted (Nearby Wi-Fi / Location on older Android, and Notifications for guided pairing).
3. **Start the privileged Wi-Fi Direct helper** via the in-app **Notification-First Wireless Debugging pairing** (or automatic root/`adb tcpip` if available).
4. **Press `Win + K`** on your Windows 10/11 PC and select your Android device (check **"Allow mouse, keyboard, touch, and pen input..."** if you want touch/pen/keyboard control).

---

## Key Features & Architecture

1. **Pure-Native Zero-Copy Video & Audio (`media/` + `MainActivity.kt`)**
  - **`NativeSurfaceDecoder.kt`**: Decodes H.264 (`CBP` / `High`) and WFD2 H.265/HEVC directly onto a hardware-accelerated `SurfaceView` via vendor low-latency `MediaCodec` (`KEY_LOW_LATENCY`, `KEY_PRIORITY = 0`) with configurable frame pacing (`smooth_video` / `balanced` / `turbo_game`) and packet-loss recovery (`hold_until_idr`, `drop_corrupted_frame`, `slice_concealment`).
  - **`AudioTrack` Output**: Decodes Miracast **AAC-LC (48 kHz)** and **WFD Big-Endian LPCM (48 kHz -> LE PCM16)** with selectable smooth (`~120 ms`) or ultra-low (`~25 ms`) buffering.
  - **Floating HUD, Telemetry & Display Tools (`FloatingToolbarView.kt` + `FloatingStatsBar.kt` + `MiracastTileService.kt`)**: Auto-fullscreen on connect/disconnect, S-Pen-style floating action handle, customizable **Floating Stats Bar** (FPS + Battery by default, plus optional Bitrate Mbps, rolling Packet Loss %, Profile, Preset, Decoder, and Windows `Allow input` badge), **Screen Fit** (`Fit` / `Fill` / `Stretch`), optional **Portrait EDID** (auto-rotated `HxW`), optional **Brightness Slider & Black-Screen Drawing Pad**, **OLED Burn-In Guard**, **Remember Sound**, and an Android **Quick Settings Tile** (`Miracast Display`).

2. **Adaptive Native Dashboard, Searchable Settings & Light/Dark Themes (`NativeDashboardView.kt` + `UiTheme.kt`)**
- **Unified Top Status Card**: Color-coded live status (`Connected`, `Connecting`, `Waiting`, `Stopped`), transport and `Allow input` pills, PC & Device cards, `Receiver ▾` menu (Start, Restart, Stop), and a lazy collapsible `Stats ▾` drawer.
  - **Categorized Settings & Search**: Six lazy-loaded categories (`General & Display`, `Stylus & Touch`, `Keyboard, Mouse & Controller`, `Interface & Stats Bar`, `Network & Security`, and `Diagnostics & Logs`) with live bilingual search.
  - **Localization & Theme**: Follows device defaults, with selectable **English / Português (Brasil)** (`AppStrings.kt`) and **System Default / Light / Dark** (`UiTheme.kt`).

3. **Three Stream Presets + Full Custom Mode (`SinkPreferences.kt` + `RtspSessionEngine.kt`)**
- **Quality Mode (`max_quality`)**: 200 Mbps ceiling, H.265/HEVC + H.264 High, `[MS-WFDPE]` `normal` pipeline, 50 ms smoothing buffer, Max Audio Quality (`LPCM + ~120 ms`), Adaptive RTCP feedback, and `wfd_uibc_setting: disable` at connect for maximum bitrate (input can still be re-enabled anytime).
  - **Balanced Mode (Default, `mid_balanced`)**: 100 Mbps ceiling, H.265/HEVC + H.264 High, minimum latency budget (`microsoft_latency_management_capability: low` `<50 ms`, `wfdLatency = 0x00` `0 ms`, `turbo_game` pacing, `ultra_low` AAC audio), Adaptive RTCP, starting with input paused on connect.
  - **Fast Mode (`game_mode`)**: `<50 ms` ultra-low-latency H.264 Constrained Baseline (zero B-frames), `0 ms` decode buffer, LPCM Ultra-Low audio, 200 Mbps ceiling, RTCP throttling bypass, and input enabled immediately on connect.
  - **Custom Mode (`custom`)**: Keeps all settings from your active preset as a starting point while unlocking every parameter (`Start with input enabled`, pacing, keyframe keepalive, codec profile/level, bitrate, latency hints, and audio buffering).
  - **Allow Windows to Change Resolution & Refresh Rate**: Locks to a single exact EDID/WFD resolution & refresh rate (`Non-Lowerable Stream Lock`, rejecting downgrades with RTSP `303 See Other` / `552`) when OFF, or advertises all resolutions up to 4K plus 30-120 Hz VFR when ON.

4. **Full Windows 11 UIBC HIDC Input Suite (`UibcClient.kt` + `MiracastInputView.kt` + `HidKeyMapper.kt` + `PenPressureCurve.kt`)**
- **Composite `0x01` Multi-TLC HID Device** alongside Touch, Pen & Consumer Control:
  - **Mouse (`0x28`)**: Relative pointer movement (`API 26+` pointer capture + uncaptured fallback + Trackpad mode), buttons `1..5`, vertical & horizontal scroll, and Android cursor auto-hiding.
    - **Input-Only USB Keyboard (`0x29`, 9-byte `8103` boot-compatible format)**: Supports both Android's Virtual Keyboard (IME bridge + 1-tap Clipboard Paste) and physical Bluetooth/USB keyboards (with Linux `evdev` scan-code fallback for ABNT2 & international keys). Uses an input-only descriptor because Windows' Miracast receiver suppresses or stalls virtual keyboards that declare LED Output Reports (`0x91`).
    - **W3C Standard Gamepad (`0x2B`, 17-byte `17 buttons + 6x16-bit axes + D-Pad Hat`)**: Maps Xbox/PS/Bluetooth controllers natively with automatic keyboard/mouse fallback when needed.
    - **Windows Ink Precision Stylus (`0x14`, `HID_TYPE_GESTURE`)**: Hover (`inRange`), 4096-level pressure with a **live 5-point spline pressure graph editor** (`Soft`, `Normal`, `Firm`, plus draggable custom points), circular hover/pressure cursor, `tiltX`/`tiltY`, customizable barrel-button actions (`Right-Click`, `Eraser`, `Middle-Click`, `Ctrl+Z`, or custom combos), and **palm rejection** (`pen_palm_reject`).
    - **10-Finger Multi-Touch (`0x13` + Feature `0x12`)**: Dual-chunk 5+5 finger packets per scan cycle for smooth zoom and panning on Windows 11.
    - **Consumer Control (`0x2A`, `HID_TYPE_CONSUMER`)**: Hardware Volume button override with optional OSD pill, Volume Up (`0x00E9`), Volume Down (`0x00EA`), Mute (`0x00E2`), media, and brightness keys.
  - **Customizable Shortcuts Bar (`ShortcutDockConfig.kt` + `ShortcutDockCustomizerView.kt`)**: Compact main strip (`Win`, `Ctrl+C`, `Ctrl+V`, `Enter`, `PrtSc`, `Esc`, Keyboard icon, `More ▴`, `x`) with an expandable `More` drawer (`Win+K`, `Alt+Tab`, `Win+D`, `Ctrl+Z`, `Ctrl+Y`, `Ctrl+S`, `Alt+F4`, `Paste`, Sound controls, `Fix Input`, `Fix Frame`), visual reorder editor, and custom user-defined keyboard shortcuts.

5. **Embedded Shizuku-Like Privilege Engine, Security & Notification Pairing (`adb/` + `shizuku/` + `miracast/` + `ConnectionAccessControl.kt`)**
- Pure-Kotlin Wireless Debugging SPAKE2-Ed25519 + TLSv1.3 ADB pairing & shell daemon starter (`StandaloneShellEntry.kt`, `ShellBinderProvider.kt`, `WfdShellUserService.kt`) launching as `UID 2000` (ADB) or `UID 0` (root), requiring **no external Shizuku APK or NDK**.
  - **Notification-First Guided Pairing (`AdbPairingService.kt`)**: Enter the 6-digit Wireless Debugging pairing code directly in the notification shade (auto-discovering the port via mDNS), with a collapsible manual code/port backup.
  - **Network Isolation & Access Control**: `Wi-Fi LAN discovery (MS-MICE)` is OFF by default, ignoring `wlan0` traffic on `:7236` and `:19000` so only Wi-Fi Direct (`Win + K`) connections are exposed unless LAN discovery is explicitly enabled. Optional **Connection Access Control** prompts before accepting unknown PCs and manages persistent **Allowed / Denied** peer lists.
  - **RTSP (`RtspSessionEngine.kt`) + RTP/MPEG2-TS (`RtpMpegTsDemuxer.kt`) + EDID (`EdidBuilder.kt`) + `[MS-MICE]` (`MiceServer.kt`)**: Supports Wi-Fi Direct (`Win + K`), Private Wi-Fi LAN MS-MICE (`:7250`), and Direct IP RTSP (`:7236`).

---

## Troubleshooting Windows Input / Keyboard Blocks

- **Check "Allow input" in `Win + K`**: Ensure **"Allow mouse, keyboard, touch, and pen input from this device"** is checked (or run `reg add "HKLM\SOFTWARE\Policies\Microsoft\Windows\Connect" /v AllowUserInputFromWirelessDisplayReceiver /t REG_DWORD /d 1 /f` as Administrator).
- **BadUSB / Device Install Policy Blocking Only the Keyboard (`0xE0000248`)**:
  - Windows enumerates Miracast virtual HID collections under Microsoft's Virtual HID Framework (`HID\HID_DEVICE_SYSTEM_VHF` / `VID_045E&PID_9002`, keyboard on `Col02`).
  - If mouse, S-Pen, touch, gamepad, and media keys work **but typing fails**, check `HKLM\SOFTWARE\Policies\Microsoft\Windows\DeviceInstall\Restrictions` (`DenyDeviceClasses`) or `C:\Windows\INF\setupapi.dev.log` for `0xe0000248` (`restricted by policy`).
  - Device-install hardening tools, including **[PanicTitan/keyboard-policy](https://github.com/PanicTitan/keyboard-policy)** (`DenyDeviceClasses` blocking `{4d36e96b-e325-11ce-bfc1-08002be10318}`), will block Windows from installing `HID\HID_DEVICE_SYSTEM_VHF&Col02` unless protection is paused (e.g. `keyboard-policy protect off`) or `HID\VID_045E&PID_9002` / `HID\HID_DEVICE_SYSTEM_VHF` is allowlisted.

---

## Protocol Specifications & Reference Documentation

- **Wi-Fi Alliance Miracast / Wi-Fi Display Specification (WFD 1.0 & v2.3)**:
  Covers RTSP M1-M16 capability negotiation, MPEG2-TS RTP payloads, UIBC GENERIC & HIDC framing, Appendix E.6 USB HID boot descriptors, and Section 4.10.3.2 VFR control, as documented in the [Wi-Fi Alliance Technical Specifications](https://www.wi-fi.org/discover-wi-fi/specifications).
- **Microsoft `[MS-WFDPE]`: Wi-Fi Display Protocol Extension**:
  Defines `microsoft_latency_management_capability`, `microsoft_max_bitrate`, `microsoft_rtcp_capability`, and `microsoft_format_change_capability`, available in [MS-WFDPE.pdf](https://winprotocoldocs-bhdugrdyduf5h2e4.b02.azurefd.net/MS-WFDPE/%5BMS-WFDPE%5D.pdf) and in the [HTML Overview](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-wfdpe/c853f745-75b7-4c9a-8443-8764301815d6).
- **Microsoft `[MS-MICE]`: Miracast over Infrastructure Connection Establishment Protocol**:
  Specifies mDNS `_display._tcp` service discovery and the TCP `:7250` handshake over LAN Wi-Fi, detailed in [MS-MICE.pdf](https://winprotocoldocs-bhdugrdyduf5h2e4.b02.azurefd.net/MS-MICE/%5BMS-MICE%5D.pdf) and in the [HTML Overview](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-mice/80b6b3fa-3cb4-4b28-b9be-428749c549cf).
- **USB-IF HID 1.11 & Usage Tables v1.5**:
  [HID1_11.pdf](https://www.usb.org/sites/default/files/documents/hid1_11.pdf) · [hut1_5.pdf](https://usb.org/sites/default/files/hut1_5.pdf)
- **Microsoft Virtual HID Framework (VHF) & Windows Pen / Touch HID Descriptors**:
  [Virtual HID Framework (VHF)](https://learn.microsoft.com/en-us/windows-hardware/drivers/hid/virtual-hid-framework--vhf-) · [Supporting Windows Pen & Multi-Touch Devices](https://learn.microsoft.com/en-us/windows-hardware/design/component-guidelines/supporting-usages-in-multitouch-digitizer-drivers)
- **W3C Gamepad API (Standard Gamepad Mapping)**:
  Describes the 17-button index layout (`B0..B16`) and stick axis polarity used by `DESC_GAMEPAD`, according to the [W3C Gamepad Specification](https://w3c.github.io/gamepad/).

---

## Roadmap (Potential Future Ideas)

Exploratory ideas under consideration (not implemented yet):

- **Quick Input-Mode Toggle on the Shortcut Bar**: Switch `Pen Only` / `Pen + Touch` / `Trackpad` without opening Settings.
- **Named Custom S-Pen Curve Presets**: Save multiple named pressure curves (e.g. Inking, Sketching, Note-taking).
- **Settings Export & Import (JSON)**: Back up and restore pressure curves, custom combos, Shortcut Bar layout, Allowed/Denied PC lists, and Custom Mode tuning.
- **Notification Quick Actions & Rich Quick Settings Tile**: Direct Mute/Unmute and Disconnect buttons in the notification, plus live PC name and status subtitles on `MiracastTileService`.
- **Lazy Bitrate & Packet Loss Mini-Graph in `Stats ▾`**: Lightweight 30-second sparkline rendered only while expanded.

---

## Building & Testing

Open the project in **Android Studio** (Gradle 8.9 / AGP 8.7.3 / Kotlin 2.0.21, `compileSdk 35`, `minSdk 23`, `targetSdk 34`), or run from terminal with Gradle 8.9+ & Android SDK installed:

```bash
gradle assembleDebug
gradle testDebugUnitTest
```

No external Shizuku APK, C++ NDK, or BouncyCastle dependencies are required.

---

## Pairing Guide Video

<!-- Place your video at showcase/pairing.mp4, or replace the link below by dragging and dropping the .mp4 into GitHub's web editor for inline playback -->
![Wireless Debugging pairing guide](/showcase/pairing.gif)
