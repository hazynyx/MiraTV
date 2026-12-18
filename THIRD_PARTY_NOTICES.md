# Third-Party Notices

MiraTV incorporates and adapts MIT-licensed code from the following open-source projects:

1. **Wireless Display Receiver** (`p3perLTU/wireless-display-receiver`)
   - License: MIT License (Copyright (c) 2026 p3perLTU)
   - Used for: Android TV Miracast RTSP Sink (`RtspSink`, `RtspText`), MPEG-TS/RTP hardware playback (`TsPlayer`), WFD capability negotiation & Windows EDID (`WfdCaps`), Leanback TV UI (`MainActivity`, `Guide`, `PictureView`), self-ADB 5 GHz country-code helper (`SelfAdb`, `AdbWire`, `CountryCode`), and SDK-only build scripts/tests.

2. **Mirax** (`Morishima-Yoru/Mirax`)
   - License: MIT License (Copyright (c) 2026 Trinitrix)
   - Reference & protocol patterns used: Windows 11 Miracast WFD capability / EDID / LPCM audio / RTSP `TEARDOWN` & `PrimarySinkBeacon` patterns (`setWfdInfo` opportunistic support and API 30 GO-intent=0 client handling).

Microsoft Miracast over Infrastructure Connection Establishment (`[MS-MICE]`) protocol handling in `MiceServer.java` and `MiraTV-Sender.cs` is implemented from the published Microsoft `[MS-MICE]` specification.
