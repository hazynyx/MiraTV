using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.IO.Pipes;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;

namespace MiraTVSender
{
    internal static class Program
    {
        private const int MicePort = 7250;
        private const int RtspPort = 7236;
        private static volatile bool _running = true;

        static int Main(string[] args)
        {
            string tvIp = null;
            int fps = 60;
            int bitrateMbps = 12;
            string codec = "h264";
            int monitorIdx = 0;
            bool enableAudio = true;

            for (int i = 0; i < args.Length; i++)
            {
                string a = args[i];
                if ((a == "--ip" || a == "-ip") && i + 1 < args.Length) tvIp = args[++i];
                else if (a == "--fps" && i + 1 < args.Length) int.TryParse(args[++i], out fps);
                else if (a == "--bitrate" && i + 1 < args.Length) int.TryParse(args[++i], out bitrateMbps);
                else if (a == "--codec" && i + 1 < args.Length) codec = args[++i].ToLowerInvariant();
                else if (a == "--monitor" && i + 1 < args.Length) int.TryParse(args[++i], out monitorIdx);
                else if (a == "--no-audio") enableAudio = false;
                else if (a == "--help" || a == "-h")
                {
                    PrintUsage();
                    return 0;
                }
            }

            Console.CancelKeyPress += (s, e) =>
            {
                e.Cancel = true;
                _running = false;
            };

            if (string.IsNullOrEmpty(tvIp))
            {
                Console.WriteLine("[MiraTV] Searching for MiraTV on LAN (mDNS + port 7250)...");
                tvIp = DiscoverTvIp();
            }

            if (string.IsNullOrEmpty(tvIp))
            {
                Console.Error.WriteLine("[MiraTV] Could not auto-discover TV. Pass --ip <TV_IP> (shown on MiraTV screen).");
                return 1;
            }

            Console.WriteLine("[MiraTV] Target TV: " + tvIp + " (fps=" + fps + ", bitrate=" + bitrateMbps + "M, codec=" + codec + ", audio=" + enableAudio + ")");

            Process ffmpeg = null;
            WasapiLoopbackPipe audioPipe = null;

            try
            {
                using (TcpClient rtspClient = new TcpClient())
                {
                    rtspClient.Connect(tvIp, RtspPort);
                    rtspClient.NoDelay = true;
                    string remoteIp = ((IPEndPoint)rtspClient.Client.RemoteEndPoint).Address.ToString();
                    string localIp = ((IPEndPoint)rtspClient.Client.LocalEndPoint).Address.ToString();
                    Console.WriteLine("[MiraTV] Connected to TV WFD RTSP at " + remoteIp + ":" + RtspPort);

                    RtspSession session = new RtspSession(rtspClient.GetStream(), localIp, codec, fps, bitrateMbps);
                    int rtpPort = session.Negotiate();
                    if (rtpPort <= 0)
                    {
                        Console.Error.WriteLine("[MiraTV] RTSP negotiation failed.");
                        return 3;
                    }

                    Console.WriteLine("[MiraTV] Negotiated WFD stream -> rtp://" + remoteIp + ":" + rtpPort);
                    if (enableAudio)
                    {
                        audioPipe = new WasapiLoopbackPipe();
                        if (!audioPipe.Start())
                        {
                            Console.WriteLine("[MiraTV] WASAPI loopback unavailable; falling back to video-only.");
                            audioPipe.Dispose();
                            audioPipe = null;
                        }
                    }

                    ffmpeg = StartFfmpeg(remoteIp, rtpPort, codec, fps, bitrateMbps, monitorIdx, audioPipe);
                    Console.WriteLine("[MiraTV] Streaming live! Press Ctrl+C (or Back on TV remote) to stop.");

                    // Pump remaining RTSP messages (e.g. wfd_idr_request, TEARDOWN) while ffmpeg streams
                    session.RunUntilClosed(() => !_running || ffmpeg.HasExited);
                    session.SendTeardown();
                }
            }
            catch (Exception ex)
            {
                if (_running) Console.Error.WriteLine("[MiraTV] Error: " + ex.Message);
            }
            finally
            {
                _running = false;
                if (ffmpeg != null && !ffmpeg.HasExited)
                {
                    try
                    {
                        ffmpeg.StandardInput.Write("q");
                        if (!ffmpeg.WaitForExit(1500)) ffmpeg.Kill();
                    }
                    catch
                    {
                        try { ffmpeg.Kill(); } catch { }
                    }
                }
                if (audioPipe != null) audioPipe.Dispose();
                Console.WriteLine("[MiraTV] Stopped.");
            }
            return 0;
        }

        private static void PrintUsage()
        {
            Console.WriteLine("Usage: MiraTV-Sender.exe [--ip <TV_IP>] [--fps 60|30] [--bitrate <Mbps>] [--codec h264|hevc] [--monitor <idx>] [--no-audio]");
        }

        private static string DiscoverTvIp()
        {
            // 1) Check saved tv-ip.txt next to exe first (instant)
            string cachePath = Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "tv-ip.txt");
            if (File.Exists(cachePath))
            {
                string saved = File.ReadAllText(cachePath).Trim();
                if (IsMiceOpen(saved, 300)) return saved;
            }

            // 2) Parallel TCP probe on port 7250 across RFC1918 local /24 subnets (skips 169.254.x.x APIPA)
            ThreadPool.SetMinThreads(256, 256);
            foreach (UnicastIPAddressInformation uni in GetLocalIpv4Addresses())
            {
                byte[] b = uni.Address.GetAddressBytes();
                string prefix = b[0] + "." + b[1] + "." + b[2] + ".";
                string found = null;
                object gate = new object();
                using (CountdownEvent done = new CountdownEvent(253))
                {
                    for (int host = 2; host < 255; host++)
                    {
                        string candidate = prefix + host;
                        ThreadPool.QueueUserWorkItem(_ =>
                        {
                            try
                            {
                                if (found == null && IsMiceOpen(candidate, 400))
                                {
                                    lock (gate) { if (found == null) found = candidate; }
                                }
                            }
                            finally { done.Signal(); }
                        });
                    }
                    done.Wait(2500);
                }
                if (found != null)
                {
                    try { File.WriteAllText(cachePath, found); } catch { }
                    return found;
                }
            }
            return null;
        }

        private static bool IsMiceOpen(string ip, int timeoutMs)
        {
            try
            {
                using (TcpClient c = new TcpClient())
                {
                    IAsyncResult ar = c.BeginConnect(ip, MicePort, null, null);
                    if (!ar.AsyncWaitHandle.WaitOne(timeoutMs)) return false;
                    c.EndConnect(ar);
                    return true;
                }
            }
            catch { return false; }
        }

        private static IEnumerable<UnicastIPAddressInformation> GetLocalIpv4Addresses()
        {
            foreach (NetworkInterface nif in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (nif.OperationalStatus != OperationalStatus.Up) continue;
                if (nif.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                foreach (UnicastIPAddressInformation ua in nif.GetIPProperties().UnicastAddresses)
                {
                    if (ua.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                    byte[] b = ua.Address.GetAddressBytes();
                    // Skip APIPA (169.254.x.x) virtual/disconnected adapters
                    if (b[0] == 169 && b[1] == 254) continue;
                    yield return ua;
                }
            }
        }

        private static string QueryMdnsService(string serviceName, int timeoutMs)
        {
            try
            {
                using (UdpClient udp = new UdpClient(AddressFamily.InterNetwork))
                {
                    udp.Client.ReceiveTimeout = timeoutMs;
                    udp.JoinMulticastGroup(IPAddress.Parse("224.0.0.251"));
                    byte[] q = BuildMdnsPtrQuery(serviceName);
                    IPEndPoint mdnsEp = new IPEndPoint(IPAddress.Parse("224.0.0.251"), 5353);
                    udp.Send(q, q.Length, mdnsEp);

                    DateTime end = DateTime.UtcNow.AddMilliseconds(timeoutMs);
                    while (DateTime.UtcNow < end)
                    {
                        try
                        {
                            IPEndPoint from = null;
                            byte[] resp = udp.Receive(ref from);
                            if (resp != null && resp.Length > 12 && (resp[2] & 0x80) != 0)
                            {
                                string txt = Encoding.ASCII.GetString(resp);
                                if (txt.IndexOf("MiraTV", StringComparison.OrdinalIgnoreCase) >= 0 && IsMiceOpen(from.Address.ToString(), 300))
                                {
                                    return from.Address.ToString();
                                }
                            }
                        }
                        catch (SocketException) { break; }
                    }
                }
            }
            catch { }
            return null;
        }

        private static byte[] BuildMdnsPtrQuery(string name)
        {
            MemoryStream ms = new MemoryStream();
            ms.Write(new byte[] { 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0 }, 0, 12);
            foreach (string label in name.TrimEnd('.').Split('.'))
            {
                byte[] b = Encoding.UTF8.GetBytes(label);
                ms.WriteByte((byte)b.Length);
                ms.Write(b, 0, b.Length);
            }
            ms.WriteByte(0);
            ms.Write(new byte[] { 0, 12, 0, 1 }, 0, 4); // PTR IN
            return ms.ToArray();
        }

        private static void SendMiceSourceReady(NetworkStream ns, string friendlyName, int rtspPort)
        {
            byte[] nameBytes = Encoding.Unicode.GetBytes(friendlyName);
            byte[] idBytes = Guid.NewGuid().ToByteArray();
            int total = 4 + (3 + nameBytes.Length) + (3 + 2) + (3 + 16);
            byte[] pkt = new byte[total];
            pkt[0] = (byte)(total >> 8);
            pkt[1] = (byte)total;
            pkt[2] = 0x01; // Version 1
            pkt[3] = 0x01; // SOURCE_READY
            int p = 4;
            pkt[p++] = 0x00; pkt[p++] = (byte)(nameBytes.Length >> 8); pkt[p++] = (byte)nameBytes.Length;
            Buffer.BlockCopy(nameBytes, 0, pkt, p, nameBytes.Length); p += nameBytes.Length;
            pkt[p++] = 0x02; pkt[p++] = 0; pkt[p++] = 2;
            pkt[p++] = (byte)(rtspPort >> 8); pkt[p++] = (byte)(rtspPort & 0xFF);
            pkt[p++] = 0x03; pkt[p++] = 0; pkt[p++] = 16;
            Buffer.BlockCopy(idBytes, 0, pkt, p, 16);
            ns.Write(pkt, 0, pkt.Length);
            ns.Flush();
        }

        private static void SendMiceStopProjection(NetworkStream ns)
        {
            byte[] pkt = new byte[] { 0x00, 0x04, 0x01, 0x02 };
            ns.Write(pkt, 0, pkt.Length);
            ns.Flush();
        }

        private static Process StartFfmpeg(string tvIp, int rtpPort, string codec, int fps, int bitrateMbps, int monitorIdx, WasapiLoopbackPipe audioPipe)
        {
            string encoder = PickVideoEncoder(codec);
            Console.WriteLine("[MiraTV] Using video encoder: " + encoder);

            StringBuilder args = new StringBuilder();
            args.Append("-hide_banner -loglevel warning ");
            if (audioPipe != null)
            {
                args.Append("-f f32le -ar ").Append(audioPipe.SampleRate)
                    .Append(" -ac ").Append(audioPipe.Channels)
                    .Append(" -i \"").Append(audioPipe.PipePath).Append("\" ");
            }
            args.Append("-filter_complex \"ddagrab=framerate=").Append(fps)
                .Append(":draw_mouse=1:output_idx=").Append(monitorIdx)
                .Append(",hwdownload,format=bgra,scale=1920:1080:force_original_aspect_ratio=decrease,pad=1920:1080:(ow-iw)/2:(oh-ih)/2,format=nv12[v]\" ");

            args.Append("-map \"[v]\" ");
            if (audioPipe != null) args.Append("-map 0:a ");

            if (encoder == "h264_qsv")
            {
                args.Append("-c:v h264_qsv -preset veryfast -look_ahead 0 -async_depth 1 -bf 0 ");
            }
            else if (encoder == "hevc_qsv")
            {
                args.Append("-c:v hevc_qsv -preset veryfast -look_ahead 0 -async_depth 1 -bf 0 ");
            }
            else if (encoder == "h264_mf")
            {
                args.Append("-c:v h264_mf -rate_control cbr -scenario low_latency ");
            }
            else
            {
                args.Append("-c:v libx264 -preset ultrafast -tune zerolatency -bf 0 ");
            }
            args.Append("-b:v ").Append(bitrateMbps).Append("M -maxrate ").Append(bitrateMbps).Append("M -bufsize ")
                .Append(Math.Max(2, bitrateMbps / 2)).Append("M -g ").Append(fps).Append(" ");

            if (audioPipe != null)
            {
                args.Append("-c:a aac -b:a 192k -ar 48000 -ac 2 ");
            }

            args.Append("-f rtp_mpegts -mpegts_flags +resend_headers \"rtp://").Append(tvIp).Append(":").Append(rtpPort).Append("?pkt_size=1316\"");

            ProcessStartInfo psi = new ProcessStartInfo("ffmpeg", args.ToString())
            {
                UseShellExecute = false,
                RedirectStandardInput = true,
                CreateNoWindow = false
            };
            Process p = Process.Start(psi);
            if (audioPipe != null) audioPipe.NotifyFfmpegStarted();
            return p;
        }

        private static string PickVideoEncoder(string codec)
        {
            bool hevc = codec == "hevc";
            string[] candidates = hevc
                ? new[] { "hevc_qsv", "hevc_mf", "libx265" }
                : new[] { "h264_qsv", "h264_mf", "libx264" };

            foreach (string enc in candidates)
            {
                try
                {
                    ProcessStartInfo psi = new ProcessStartInfo(
                        "ffmpeg",
                        "-hide_banner -loglevel error -f lavfi -i testsrc=size=320x240:rate=30 -t 0.1 -c:v " + enc + " -f null -")
                    {
                        UseShellExecute = false,
                        RedirectStandardError = true,
                        CreateNoWindow = true
                    };
                    using (Process p = Process.Start(psi))
                    {
                        p.WaitForExit(4000);
                        if (p.ExitCode == 0) return enc;
                    }
                }
                catch { }
            }
            return "libx264";
        }
    }

    internal sealed class RtspSession
    {
        private readonly NetworkStream _ns;
        private readonly string _localIp;
        private readonly string _codec;
        private readonly int _fps;
        private readonly int _bitrateMbps;
        private int _cseq = 1;
        private int _rtpPort = 19000;
        private readonly StringBuilder _rxBuf = new StringBuilder();
        private bool _teardownReceived;

        public RtspSession(NetworkStream ns, string localIp, string codec, int fps, int bitrateMbps)
        {
            _ns = ns;
            _localIp = localIp;
            _codec = codec;
            _fps = fps;
            _bitrateMbps = bitrateMbps;
        }

        public int Negotiate()
        {
            // M1: Source OPTIONS -> Sink
            SendRequest("OPTIONS", "*", "Require: org.wfa.wfd1.0\r\n", null);
            ReadUntilResponse(200);

            // Handle Sink M2 OPTIONS + wait for reply
            // Read M2 or send M3 once M2 handled
            PumpIncomingUntil(msg => msg.StartsWith("OPTIONS "), replyM2: true);

            // M3: GET_PARAMETER
            string m3Body = "wfd_video_formats\r\nwfd_audio_codecs\r\nwfd_client_rtp_ports\r\nwfd_connector_type\r\nwfd_display_edid\r\n";
            SendRequest("GET_PARAMETER", "rtsp://localhost/wfd1.0", "Content-Type: text/parameters\r\n", m3Body);
            string m3Resp = ReadUntilResponse(200);
            ParseRtpPort(m3Resp);

            // M4: SET_PARAMETER
            string url = "rtsp://" + _localIp + "/wfd1.0/streamid=0";
            string m4Body =
                "wfd_video_formats: 00 00 02 10 0001ffff 00000000 00000000 00 0000 0000 00 none none\r\n" +
                "wfd_audio_codecs: AAC 00000001 00\r\n" +
                "wfd_presentation_URL: " + url + " none\r\n" +
                "wfd_client_rtp_ports: RTP/AVP/UDP;unicast " + _rtpPort + " 0 mode=play\r\n";
            SendRequest("SET_PARAMETER", "rtsp://localhost/wfd1.0", "Content-Type: text/parameters\r\n", m4Body);
            ReadUntilResponse(200);

            // M5: Trigger SETUP
            SendRequest("SET_PARAMETER", "rtsp://localhost/wfd1.0", "Content-Type: text/parameters\r\n", "wfd_trigger_method: SETUP\r\n");
            ReadUntilResponse(200);

            // M6: Wait for Sink SETUP
            string setupMsg = ReadNextMessage();
            if (!setupMsg.StartsWith("SETUP ")) return -1;
            int setupSeq = ParseCSeq(setupMsg);
            SendResponse(setupSeq,
                "Session: 12345678;timeout=60\r\n" +
                "Transport: RTP/AVP/UDP;unicast;client_port=" + _rtpPort + ";server_port=19002-19003\r\n", null);

            // M7: Wait for Sink PLAY
            string playMsg = ReadNextMessage();
            if (!playMsg.StartsWith("PLAY ")) return -1;
            int playSeq = ParseCSeq(playMsg);
            SendResponse(playSeq, "Session: 12345678\r\n", null);

            return _rtpPort;
        }

        public void RunUntilClosed(Func<bool> shouldStop)
        {
            _ns.ReadTimeout = 500;
            DateTime lastKeepalive = DateTime.UtcNow;
            while (!shouldStop() && !_teardownReceived)
            {
                try
                {
                    if ((DateTime.UtcNow - lastKeepalive).TotalSeconds >= 20)
                    {
                        lastKeepalive = DateTime.UtcNow;
                        SendRequest("GET_PARAMETER", "rtsp://localhost/wfd1.0", "Session: 12345678\r\n", null);
                    }
                    if (!_ns.DataAvailable)
                    {
                        Thread.Sleep(100);
                        continue;
                    }
                    string msg = ReadNextMessage();
                    if (string.IsNullOrEmpty(msg)) break;
                    int seq = ParseCSeq(msg);
                    if (msg.StartsWith("TEARDOWN "))
                    {
                        SendResponse(seq, "", null);
                        _teardownReceived = true;
                        break;
                    }
                    else if (!msg.StartsWith("RTSP/"))
                    {
                        SendResponse(seq, "", null);
                    }
                }
                catch (IOException)
                {
                    break;
                }
            }
        }

        public void SendTeardown()
        {
            if (_teardownReceived) return;
            try
            {
                SendRequest("TEARDOWN", "rtsp://" + _localIp + "/wfd1.0/streamid=0", "Session: 12345678\r\n", null);
            }
            catch { }
        }

        private void ParseRtpPort(string msg)
        {
            foreach (string line in msg.Split(new[] { "\r\n" }, StringSplitOptions.RemoveEmptyEntries))
            {
                if (line.StartsWith("wfd_client_rtp_ports:", StringComparison.OrdinalIgnoreCase))
                {
                    string[] parts = line.Substring(21).Trim().Split(new[] { ' ' }, StringSplitOptions.RemoveEmptyEntries);
                    int p;
                    if (parts.Length >= 2 && int.TryParse(parts[1], out p) && p > 0) _rtpPort = p;
                }
            }
        }

        private void PumpIncomingUntil(Func<string, bool> predicate, bool replyM2)
        {
            for (int i = 0; i < 4; i++)
            {
                string msg = ReadNextMessage();
                if (msg.StartsWith("OPTIONS "))
                {
                    if (replyM2)
                    {
                        SendResponse(ParseCSeq(msg),
                            "Public: org.wfa.wfd1.0, SETUP, TEARDOWN, PLAY, PAUSE, GET_PARAMETER, SET_PARAMETER\r\n", null);
                    }
                    if (predicate(msg)) return;
                }
            }
        }

        private string ReadUntilResponse(int expectedStatus)
        {
            while (true)
            {
                string msg = ReadNextMessage();
                if (msg.StartsWith("RTSP/1.0 " + expectedStatus)) return msg;
                if (msg.StartsWith("OPTIONS "))
                {
                    SendResponse(ParseCSeq(msg),
                        "Public: org.wfa.wfd1.0, SETUP, TEARDOWN, PLAY, PAUSE, GET_PARAMETER, SET_PARAMETER\r\n", null);
                }
            }
        }

        private string ReadNextMessage()
        {
            byte[] buf = new byte[4096];
            while (true)
            {
                string cur = _rxBuf.ToString();
                int idx = cur.IndexOf("\r\n\r\n", StringComparison.Ordinal);
                if (idx >= 0)
                {
                    string head = cur.Substring(0, idx);
                    int len = ParseContentLength(head);
                    int total = idx + 4 + len;
                    if (cur.Length >= total)
                    {
                        string full = cur.Substring(0, total);
                        _rxBuf.Remove(0, total);
                        return full;
                    }
                }
                int n = _ns.Read(buf, 0, buf.Length);
                if (n <= 0) throw new IOException("RTSP EOF");
                _rxBuf.Append(Encoding.UTF8.GetString(buf, 0, n));
            }
        }

        private static int ParseContentLength(string head)
        {
            foreach (string line in head.Split(new[] { "\r\n" }, StringSplitOptions.RemoveEmptyEntries))
            {
                int c = line.IndexOf(':');
                int v;
                if (c > 0 && line.Substring(0, c).Trim().Equals("Content-Length", StringComparison.OrdinalIgnoreCase)
                    && int.TryParse(line.Substring(c + 1).Trim(), out v)) return v;
            }
            return 0;
        }

        private static int ParseCSeq(string msg)
        {
            foreach (string line in msg.Split(new[] { "\r\n" }, StringSplitOptions.RemoveEmptyEntries))
            {
                int c = line.IndexOf(':');
                int v;
                if (c > 0 && line.Substring(0, c).Trim().Equals("CSeq", StringComparison.OrdinalIgnoreCase)
                    && int.TryParse(line.Substring(c + 1).Trim(), out v)) return v;
            }
            return 0;
        }

        private void SendRequest(string method, string target, string headers, string body)
        {
            int seq = _cseq++;
            byte[] b = string.IsNullOrEmpty(body) ? new byte[0] : Encoding.UTF8.GetBytes(body);
            string h = method + " " + target + " RTSP/1.0\r\nCSeq: " + seq + "\r\n" + headers
                     + (b.Length > 0 ? "Content-Length: " + b.Length + "\r\n" : "") + "\r\n";
            byte[] hb = Encoding.UTF8.GetBytes(h);
            _ns.Write(hb, 0, hb.Length);
            if (b.Length > 0) _ns.Write(b, 0, b.Length);
            _ns.Flush();
        }

        private void SendResponse(int seq, string headers, string body)
        {
            byte[] b = string.IsNullOrEmpty(body) ? new byte[0] : Encoding.UTF8.GetBytes(body);
            string h = "RTSP/1.0 200 OK\r\nCSeq: " + seq + "\r\n" + headers
                     + (b.Length > 0 ? "Content-Length: " + b.Length + "\r\n" : "") + "\r\n";
            byte[] hb = Encoding.UTF8.GetBytes(h);
            _ns.Write(hb, 0, hb.Length);
            if (b.Length > 0) _ns.Write(b, 0, b.Length);
            _ns.Flush();
        }
    }

    internal sealed class WasapiLoopbackPipe : IDisposable
    {
        private readonly string _pipeName = "miratv_audio_" + Process.GetCurrentProcess().Id;
        public string PipePath { get { return @"\\.\pipe\" + _pipeName; } }
        public int SampleRate { get; private set; }
        public int Channels { get; private set; }

        private NamedPipeServerStream _pipe;
        private Thread _thread;
        private volatile bool _stop;
        private readonly ManualResetEventSlim _ffmpegReady = new ManualResetEventSlim(false);

        public bool Start()
        {
            try
            {
                IMMDeviceEnumerator enumerator = (IMMDeviceEnumerator)new MMDeviceEnumerator();
                IMMDevice device;
                enumerator.GetDefaultAudioEndpoint(0 /* eRender */, 0 /* eConsole */, out device);
                Guid iidAudioClient = new Guid("1CB9AD4C-DBFA-4c32-B178-C2F568A703B2");
                object clientObj;
                device.Activate(ref iidAudioClient, 1 /* CLSCTX_INPROC_SERVER */, IntPtr.Zero, out clientObj);
                IAudioClient client = (IAudioClient)clientObj;

                IntPtr fmtPtr;
                client.GetMixFormat(out fmtPtr);
                WaveFormatEx fmt = (WaveFormatEx)Marshal.PtrToStructure(fmtPtr, typeof(WaveFormatEx));
                SampleRate = (int)fmt.nSamplesPerSec;
                Channels = fmt.nChannels;
                int bytesPerFrame = fmt.nBlockAlign;

                // AUDCLNT_STREAMFLAGS_LOOPBACK = 0x00020000
                Guid empty = Guid.Empty;
                int hr = client.Initialize(0 /* Shared */, 0x00020000, 10000000, 0, fmtPtr, ref empty);
                Marshal.FreeCoTaskMem(fmtPtr);
                if (hr < 0) return false;

                Guid iidCapture = new Guid("C8ADBD64-E71E-48a0-A4DE-185C395CD317");
                object capObj;
                client.GetService(ref iidCapture, out capObj);
                IAudioCaptureClient capture = (IAudioCaptureClient)capObj;

                _pipe = new NamedPipeServerStream(_pipeName, PipeDirection.Out, 1, PipeTransmissionMode.Byte, PipeOptions.Asynchronous, 0, 65536);
                client.Start();

                _thread = new Thread(() => PumpLoop(client, capture, bytesPerFrame)) { IsBackground = true };
                _thread.Start();
                return true;
            }
            catch
            {
                return false;
            }
        }

        public void NotifyFfmpegStarted()
        {
            _ffmpegReady.Set();
        }

        private void PumpLoop(IAudioClient client, IAudioCaptureClient capture, int bytesPerFrame)
        {
            try
            {
                _pipe.WaitForConnection();
                byte[] silence = new byte[(SampleRate / 100) * bytesPerFrame]; // 10 ms silence
                while (!_stop && _pipe.IsConnected)
                {
                    uint pktFrames;
                    capture.GetNextPacketSize(out pktFrames);
                    if (pktFrames == 0)
                    {
                        _pipe.Write(silence, 0, silence.Length);
                        Thread.Sleep(10);
                        continue;
                    }
                    while (pktFrames > 0 && !_stop)
                    {
                        IntPtr dataPtr;
                        uint numFrames;
                        int flags;
                        ulong devPos, qpcPos;
                        capture.GetBuffer(out dataPtr, out numFrames, out flags, out devPos, out qpcPos);
                        int byteCount = (int)numFrames * bytesPerFrame;
                        byte[] buf = new byte[byteCount];
                        if ((flags & 0x2) == 0 && byteCount > 0) // not AUDCLNT_BUFFERFLAGS_SILENT
                        {
                            Marshal.Copy(dataPtr, buf, 0, byteCount);
                        }
                        capture.ReleaseBuffer(numFrames);
                        _pipe.Write(buf, 0, byteCount);
                        capture.GetNextPacketSize(out pktFrames);
                    }
                }
            }
            catch { }
            finally
            {
                try { client.Stop(); } catch { }
            }
        }

        public void Dispose()
        {
            _stop = true;
            if (_pipe != null)
            {
                try { _pipe.Dispose(); } catch { }
                _pipe = null;
            }
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct WaveFormatEx
        {
            public ushort wFormatTag;
            public ushort nChannels;
            public uint nSamplesPerSec;
            public uint nAvgBytesPerSec;
            public ushort nBlockAlign;
            public ushort wBitsPerSample;
            public ushort cbSize;
        }

        [ComImport, Guid("BCDE0395-E52F-467C-8E3D-C4579291692E")]
        private class MMDeviceEnumerator { }

        [ComImport, Guid("A95664D2-9614-4F35-A746-DE8DB63617E6"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
        private interface IMMDeviceEnumerator
        {
            int EnumAudioEndpoints(int dataFlow, int dwStateMask, out IntPtr ppDevices);
            int GetDefaultAudioEndpoint(int dataFlow, int role, out IMMDevice ppEndpoint);
        }

        [ComImport, Guid("D666063F-1587-4E43-81F1-B948E807363F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
        private interface IMMDevice
        {
            int Activate(ref Guid iid, int dwClsCtx, IntPtr pActivationParams, [MarshalAs(UnmanagedType.IUnknown)] out object ppInterface);
        }

        [ComImport, Guid("1CB9AD4C-DBFA-4c32-B178-C2F568A703B2"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
        private interface IAudioClient
        {
            int Initialize(int ShareMode, int StreamFlags, long hnsBufferDuration, long hnsPeriodicity, IntPtr pFormat, ref Guid AudioSessionGuid);
            int GetBufferSize(out uint pNumBufferFrames);
            int GetStreamLatency(out long phnsLatency);
            int GetCurrentPadding(out uint pNumPaddingFrames);
            int IsFormatSupported(int ShareMode, IntPtr pFormat, out IntPtr ppClosestMatch);
            int GetMixFormat(out IntPtr ppDeviceFormat);
            int GetDevicePeriod(out long phnsDefaultDevicePeriod, out long phnsMinimumDevicePeriod);
            int Start();
            int Stop();
            int Reset();
            int SetEventHandle(IntPtr eventHandle);
            int GetService(ref Guid riid, [MarshalAs(UnmanagedType.IUnknown)] out object ppv);
        }

        [ComImport, Guid("C8ADBD64-E71E-48a0-A4DE-185C395CD317"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
        private interface IAudioCaptureClient
        {
            int GetBuffer(out IntPtr ppData, out uint pNumFramesToRead, out int pdwFlags, out ulong pu64DevicePosition, out ulong pu64QPCPosition);
            int ReleaseBuffer(uint NumFramesRead);
            int GetNextPacketSize(out uint pNumFramesInNextPacket);
        }
    }
}
