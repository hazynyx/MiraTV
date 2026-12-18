# MiraTV

**Miracast / Wi-Fi Display Receiver (Android TV) + Windows 11 Desktop & Audio Sender (No Chrome required).**

Built by adapting MIT-licensed components from [p3perLTU/wireless-display-receiver](https://github.com/p3perLTU/wireless-display-receiver) and protocol patterns from [Morishima-Yoru/Mirax](https://github.com/Morishima-Yoru/Mirax), tailored for Android TV 11+ devices (verified on **Hisense / Toshiba `hayward` MT5867**).

---

## Verified TV Specifications (`hayward` / `Toshiba TV`)

| Property | Observed Value |
|---|---|
| Manufacturer / Model | Hisense / Toshiba TV (`huashan_emT` / `hayward`) |
| SoC / Architecture | MediaTek `mt5867` (`armeabi-v7a`, Linux `4.19.116+`) |
| OS / Security | Android 11 (SDK 30), Build `RTMA.250416.097`, locked bootloader (`vbmeta` green) |
| RAM | 913 MB (+ 500 MB swap) |
| Panel / UI | Physical `1920x1080`, UI `1280x720` @ 60 Hz |
| Hardware Video Decoders | `OMX.MS.AVC.Decoder` (H.264 up to `1920x1088`), `OMX.MS.HEVC.Decoder` (HEVC up to `1920x1088`) |
| Wi-Fi / P2P | `MT7668` (`wlan_mt7668_usb`), `p2p0` interface up, `Wifi Country Code = IN` (5 GHz enabled), `eth0` wired LAN |
| Built-in Miracast | Disabled (`config_enableWifiDisplay = false`, only Google Cast `mediashell` installed) |

### Why Stock Windows `Win + K` Cannot Discover Unrooted Stock Firmware

Reverse-engineering `/system/apex/com.android.wifi/javalib/service-wifi.jar` (`WifiP2pServiceImpl.getWfdPermission`) and testing via `app_process` (`uid=2000`) confirmed:
- `WifiP2pManager.startListening()` succeeds and Windows 11 discovers the TV over Wi-Fi Direct.
- However, `WifiP2pManager.setWfdInfo()` throws `SecurityException: Wifi Display Permission denied for uid = 2000` because `android.permission.CONFIGURE_WIFI_DISPLAY` is `signature`-only (`uid=1000`) and is not granted to `com.android.shell` or third-party APKs on this firmware.
- Without the WFD Information Element (`0x50-6F-9A-0A`), Windows 11 `Win + K` (`Display.Miracast`) refuses to list the device.

### How MiraTV Solves It

MiraTV runs a **dual-mode Miracast Sink** on the TV:
1. **Wi-Fi Direct Miracast Sink (`p2p0`)**: Works out of the box with Samsung Smart View / DeX / Android Miracast (and opportunistically calls `setWfdInfo()` if ever run with `CONFIGURE_WIFI_DISPLAY` / root).
2. **LAN Miracast Sink (`TCP 7250` MS-MICE + `TCP 7236` WFD RTSP + `UDP 19000` MPEG-TS/RTP)**:
   - Advertises `_miratv._tcp` & `_display._tcp` via mDNS and accepts standard WFD RTSP M1–M7 + MPEG-TS over RTP (`H.264`/`HEVC` + `AAC`/`LPCM`) over your LAN/Ethernet.
   - Paired with **`sender/MiraTV-Sender.exe`** on Windows 11: captures your **entire Windows desktop** via DXGI Desktop Duplication (`ddagrab`) and **system-wide audio** via native **WASAPI Loopback**, encodes with hardware **Intel QuickSync (`h264_qsv`)** (falling back to MediaFoundation / `libx264`), and streams directly to the TV's `OMX.MS.AVC.Decoder` at 1080p60 with zero Chrome dependency and zero Windows Firewall prompts.

---

## Project Layout

- `tv/` — Dependency-free Android TV APK (`com.hazynyx.miratv`), built using Android SDK build-tools only (`tv/build.ps1`), plus 32 plain-Java unit tests (`tv/tests/run-tests.ps1`).
- `android-sender/` — Lightweight native Android phone sender APK (`com.hazynyx.miratvsender`) with a **Quick Settings notification panel tile**, `MediaProjection` hardware H.264 capture, and Android 10+ `AudioPlaybackCapture` system audio.
- `linux-sender/` — Zero-dependency Python 3 Linux sender (`miratv-sender.py`) supporting **X11** (`ffmpeg x11grab` + VAAPI/NVENC/QSV/x264 + PulseAudio) and **Wayland** (XDG ScreenCast Portal + PipeWire + GStreamer), plus a desktop launcher (`install.sh`).
- `sender/` — Standalone Windows 11 Miracast LAN sender (`MiraTV-Sender.cs`, `build-sender.ps1`, `cast.ps1`), compiled via built-in `.NET Framework csc.exe` and powered by `ffmpeg`.

---

## Quick Start

### 1. Build & Install on Android TV
```powershell
.\tv\tests\run-tests.ps1
.\tv\build.ps1
adb install -r .\tv\build\miratv.apk
adb shell pm grant com.hazynyx.miratv android.permission.ACCESS_FINE_LOCATION
adb shell am start -n com.hazynyx.miratv/.MainActivity
```

### 2. Cast Your Windows 11 Desktop & Audio (No Chrome!)
Requires `ffmpeg` on `PATH` (e.g. `winget install Gyan.FFmpeg`).
```powershell
.\sender\cast.ps1
```
Options:
```powershell
.\sender\cast.ps1 -Ip 192.168.1.128 -Fps 60 -Bitrate 12
.\sender\bin\MiraTV-Sender.exe --fps 60 --bitrate 12 --codec h264
```
### 3. Cast from Android Phone (Redmi / Any Android 10+ Phone)
Install `miratv-sender.apk` on your phone (from Releases or `.\android-sender\build.ps1`):
- Swipe down your notification / Quick Settings panel, tap **Edit**, and drag the **MiraTV** tile into your panel (or use **Pin Quick Settings Tile** inside the app on Android 13+).
- Tap the **MiraTV** Quick Settings tile (or **Cast Screen** in the app) to mirror your phone screen and internal audio directly to your TV.

### 4. Cast from Linux (X11 & Wayland)
Requires `python3` and `ffmpeg` (for X11) or `gst-launch-1.0` + `python3-gi` + PipeWire (for Wayland):
```bash
./linux-sender/cast.sh
# Or install CLI + desktop launcher:
./linux-sender/install.sh
miratv-sender
```
