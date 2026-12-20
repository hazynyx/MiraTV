#!/usr/bin/env python3
"""
MiraTV Linux Sender — Lightweight native Miracast-over-LAN sender for X11 & Wayland.
Zero third-party Python dependencies (stdlib only); uses ffmpeg (X11) or
XDG ScreenCast Portal + GStreamer (Wayland), with PulseAudio/PipeWire system audio.
"""

from __future__ import annotations

import argparse
import os
import re
import shlex
import shutil
import signal
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

MICE_PORT = 7250
RTSP_PORT = 7236
DEFAULT_RTP_PORT = 19000


def is_rfc1918_ipv4(ip: str) -> bool:
    parts = ip.split(".")
    if len(parts) != 4:
        return False
    try:
        b = [int(p) for p in parts]
    except ValueError:
        return False
    if any(x < 0 or x > 255 for x in b):
        return False
    if b[0] == 10:
        return True
    if b[0] == 172 and 16 <= b[1] <= 31:
        return True
    if b[0] == 192 and b[1] == 168:
        return True
    return False


def build_mdns_ptr_query(service_name: str) -> bytes:
    pkt = bytearray(b"\x00\x00\x00\x00\x00\x01\x00\x00\x00\x00\x00\x00")
    for label in service_name.rstrip(".").split("."):
        enc = label.encode("utf-8")
        pkt.append(len(enc))
        pkt.extend(enc)
    pkt.append(0)
    pkt.extend(b"\x00\x0c\x00\x01")  # QTYPE=PTR (12), QCLASS=IN (1)
    return bytes(pkt)


def is_port_open(ip: str, port: int = MICE_PORT, timeout: float = 0.35) -> bool:
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    s.settimeout(timeout)
    try:
        s.connect((ip, port))
        return True
    except OSError:
        return False
    finally:
        s.close()


def local_rfc1918_ipv4s() -> list[str]:
    ips: list[str] = []
    # Probe routing table via UDP socket without sending packets
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("192.168.1.1", 80))
        ip = s.getsockname()[0]
        s.close()
        if is_rfc1918_ipv4(ip):
            ips.append(ip)
    except OSError:
        pass
    if shutil.which("ip"):
        try:
            out = subprocess.check_output(["ip", "-4", "-o", "addr", "show", "up"], text=True, timeout=2)
            for m in re.finditer(r"inet\s+(\d+\.\d+\.\d+\.\d+)/", out):
                ip = m.group(1)
                if is_rfc1918_ipv4(ip) and ip not in ips:
                    ips.append(ip)
        except Exception:
            pass
    return ips


def query_mdns_miratv(timeout: float = 1.5) -> str | None:
    if shutil.which("avahi-browse"):
        try:
            out = subprocess.check_output(
                ["avahi-browse", "-r", "-p", "-t", "_miratv._tcp"],
                text=True,
                stderr=subprocess.DEVNULL,
                timeout=timeout + 1.0,
            )
            for line in out.splitlines():
                if line.startswith("="):
                    fields = line.split(";")
                    if len(fields) >= 8 and is_rfc1918_ipv4(fields[7]) and is_port_open(fields[7], MICE_PORT, 0.35):
                        return fields[7]
        except Exception:
            pass

    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
    sock.settimeout(0.4)
    try:
        mreq = struct.pack("4s4s", socket.inet_aton("224.0.0.251"), socket.inet_aton("0.0.0.0"))
        sock.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, mreq)
        sock.sendto(build_mdns_ptr_query("_miratv._tcp.local."), ("224.0.0.251", 5353))
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                data, addr = sock.recvfrom(4096)
                if b"MiraTV" in data and is_rfc1918_ipv4(addr[0]) and is_port_open(addr[0], MICE_PORT, 0.35):
                    return addr[0]
            except socket.timeout:
                continue
    except OSError:
        pass
    finally:
        sock.close()
    return None


def discover_tv_ip() -> str | None:
    cache = Path.home() / ".config" / "miratv" / "tv-ip.txt"
    if cache.exists():
        saved = cache.read_text(encoding="utf-8").strip()
        if saved and is_port_open(saved, MICE_PORT, 0.3):
            return saved

    mdns = query_mdns_miratv(1.5)
    if mdns:
        save_cached_ip(cache, mdns)
        return mdns

    for local_ip in local_rfc1918_ipv4s():
        prefix = ".".join(local_ip.split(".")[:3]) + "."
        found: list[str] = []
        lock = threading.Lock()
        sem = threading.Semaphore(64)

        def check(candidate: str) -> None:
            try:
                if not found and is_port_open(candidate, MICE_PORT, 0.35):
                    with lock:
                        if not found:
                            found.append(candidate)
            finally:
                sem.release()

        threads: list[threading.Thread] = []
        for host in range(2, 255):
            if found:
                break
            candidate = f"{prefix}{host}"
            if candidate == local_ip:
                continue
            sem.acquire()
            t = threading.Thread(target=check, args=(candidate,), daemon=True)
            t.start()
            threads.append(t)
        for t in threads:
            t.join(timeout=0.5)
        if found:
            save_cached_ip(cache, found[0])
            return found[0]
    return None


def save_cached_ip(cache: Path, ip: str) -> None:
    try:
        cache.parent.mkdir(parents=True, exist_ok=True)
        cache.write_text(ip + "\n", encoding="utf-8")
    except OSError:
        pass


class RtspSession:
    """Minimal WFD RTSP Source state machine talking outbound to MiraTV on TCP 7236."""

    def __init__(self, sock: socket.socket, local_ip: str) -> None:
        self.sock = sock
        self.local_ip = local_ip
        self.cseq = 1
        self.rtp_port = DEFAULT_RTP_PORT
        self.rx = ""
        self.teardown_received = False

    def negotiate(self) -> int:
        self._send_request("OPTIONS", "*", "Require: org.wfa.wfd1.0\r\n")
        self._read_until_200()
        self._read_incoming_options()

        m3 = "wfd_video_formats\r\nwfd_audio_codecs\r\nwfd_client_rtp_ports\r\nwfd_connector_type\r\nwfd_display_edid\r\n"
        self._send_request("GET_PARAMETER", "rtsp://localhost/wfd1.0", "Content-Type: text/parameters\r\n", m3)
        m3_resp = self._read_until_200()
        self._parse_rtp_port(m3_resp)

        url = f"rtsp://{self.local_ip}/wfd1.0/streamid=0"
        m4 = (
            "wfd_video_formats: 00 00 02 10 0001ffff 00000000 00000000 00 0000 0000 00 none none\r\n"
            "wfd_audio_codecs: AAC 00000001 00\r\n"
            f"wfd_presentation_URL: {url} none\r\n"
            f"wfd_client_rtp_ports: RTP/AVP/UDP;unicast {self.rtp_port} 0 mode=play\r\n"
        )
        self._send_request("SET_PARAMETER", "rtsp://localhost/wfd1.0", "Content-Type: text/parameters\r\n", m4)
        self._read_until_200()

        self._send_request(
            "SET_PARAMETER",
            "rtsp://localhost/wfd1.0",
            "Content-Type: text/parameters\r\n",
            "wfd_trigger_method: SETUP\r\n",
        )
        self._read_until_200()

        setup = self._read_next_message()
        if not setup.startswith("SETUP "):
            raise RuntimeError(f"Expected SETUP, got: {setup.splitlines()[0]}")
        self._send_response(
            self._parse_cseq(setup),
            f"Session: 12345678;timeout=60\r\nTransport: RTP/AVP/UDP;unicast;client_port={self.rtp_port};server_port=19002-19003\r\n",
        )

        play = self._read_next_message()
        if not play.startswith("PLAY "):
            raise RuntimeError(f"Expected PLAY, got: {play.splitlines()[0]}")
        self._send_response(self._parse_cseq(play), "Session: 12345678\r\n")
        return self.rtp_port

    def pump_until_stopped(self, stop_event: threading.Event) -> None:
        self.sock.settimeout(0.3)
        last_keepalive = time.monotonic()
        while not stop_event.is_set() and not self.teardown_received:
            now = time.monotonic()
            if now - last_keepalive >= 20.0:
                last_keepalive = now
                try:
                    self._send_request("GET_PARAMETER", "rtsp://localhost/wfd1.0", "Session: 12345678\r\n")
                except OSError:
                    break
            try:
                msg = self._read_next_message()
            except socket.timeout:
                continue
            except OSError:
                break
            seq = self._parse_cseq(msg)
            if msg.startswith("TEARDOWN "):
                try:
                    self._send_response(seq, "")
                except OSError:
                    pass
                self.teardown_received = True
                break
            elif not msg.startswith("RTSP/"):
                try:
                    self._send_response(seq, "")
                except OSError:
                    break

    def send_teardown(self) -> None:
        if self.teardown_received:
            return
        try:
            self._send_request("TEARDOWN", f"rtsp://{self.local_ip}/wfd1.0/streamid=0", "Session: 12345678\r\n")
        except OSError:
            pass

    def _parse_rtp_port(self, msg: str) -> None:
        for line in msg.split("\r\n"):
            if line.lower().startswith("wfd_client_rtp_ports:"):
                parts = line[21:].strip().split()
                if len(parts) >= 2 and parts[1].isdigit():
                    port = int(parts[1])
                    if port > 0:
                        self.rtp_port = port

    def _read_incoming_options(self) -> None:
        for _ in range(4):
            msg = self._read_next_message()
            if msg.startswith("OPTIONS "):
                self._send_response(
                    self._parse_cseq(msg),
                    "Public: org.wfa.wfd1.0, SETUP, TEARDOWN, PLAY, PAUSE, GET_PARAMETER, SET_PARAMETER\r\n",
                )
                return

    def _read_until_200(self) -> str:
        while True:
            msg = self._read_next_message()
            if msg.startswith("RTSP/1.0 200"):
                return msg
            if msg.startswith("OPTIONS "):
                self._send_response(
                    self._parse_cseq(msg),
                    "Public: org.wfa.wfd1.0, SETUP, TEARDOWN, PLAY, PAUSE, GET_PARAMETER, SET_PARAMETER\r\n",
                )

    def _read_next_message(self) -> str:
        while True:
            idx = self.rx.find("\r\n\r\n")
            if idx >= 0:
                head = self.rx[:idx]
                length = self._parse_content_length(head)
                total = idx + 4 + length
                if len(self.rx) >= total:
                    msg = self.rx[:total]
                    self.rx = self.rx[total:]
                    return msg
            chunk = self.sock.recv(4096)
            if not chunk:
                raise OSError("RTSP EOF")
            self.rx += chunk.decode("utf-8", errors="replace")

    @staticmethod
    def _parse_content_length(head: str) -> int:
        for line in head.split("\r\n"):
            if ":" in line:
                k, v = line.split(":", 1)
                if k.strip().lower() == "content-length" and v.strip().isdigit():
                    return int(v.strip())
        return 0

    @staticmethod
    def _parse_cseq(msg: str) -> int:
        for line in msg.split("\r\n"):
            if ":" in line:
                k, v = line.split(":", 1)
                if k.strip().lower() == "cseq" and v.strip().isdigit():
                    return int(v.strip())
        return 0

    def _send_request(self, method: str, target: str, headers: str, body: str | None = None) -> None:
        seq = self.cseq
        self.cseq += 1
        body_bytes = b"" if not body else body.encode("utf-8")
        cl = f"Content-Length: {len(body_bytes)}\r\n" if body_bytes else ""
        msg = f"{method} {target} RTSP/1.0\r\nCSeq: {seq}\r\n{headers}{cl}\r\n".encode("utf-8") + body_bytes
        self.sock.sendall(msg)

    def _send_response(self, seq: int, headers: str) -> None:
        msg = f"RTSP/1.0 200 OK\r\nCSeq: {seq}\r\n{headers}\r\n".encode("utf-8")
        self.sock.sendall(msg)


def detect_pulse_monitor() -> str | None:
    if not shutil.which("pactl"):
        return None
    try:
        sink = subprocess.check_output(["pactl", "get-default-sink"], text=True, stderr=subprocess.DEVNULL, timeout=2).strip()
        if sink:
            return sink + ".monitor"
    except Exception:
        pass
    return "default"


def detect_x11_resolution() -> tuple[int, int]:
    if shutil.which("xrandr"):
        try:
            out = subprocess.check_output(["xrandr", "--current"], text=True, stderr=subprocess.DEVNULL, timeout=2)
            m = re.search(r"current\s+(\d+)\s+x\s+(\d+)", out)
            if m:
                return int(m.group(1)), int(m.group(2))
        except Exception:
            pass
    return 1920, 1080


def pick_ffmpeg_encoder(codec: str) -> str:
    hevc = codec == "hevc"
    candidates = ["hevc_vaapi", "hevc_nvenc", "hevc_qsv", "libx265"] if hevc else ["h264_vaapi", "h264_nvenc", "h264_qsv", "libx264"]
    for enc in candidates:
        extra = ["-vaapi_device", "/dev/dri/renderD128", "-vf", "format=nv12,hwupload"] if enc.endswith("_vaapi") else []
        if enc.endswith("_vaapi") and not Path("/dev/dri/renderD128").exists():
            continue
        cmd = ["ffmpeg", "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i", "testsrc=size=320x240:rate=30", "-t", "0.1", *extra, "-c:v", enc, "-f", "null", "-"]
        try:
            r = subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=4)
            if r.returncode == 0:
                return enc
        except Exception:
            continue
    return "libx264"


def build_x11_ffmpeg_cmd(tv_ip: str, rtp_port: int, fps: int, bitrate_mbps: int, codec: str, audio: bool, display: str, res: tuple[int, int], encoder: str, pulse_src: str | None) -> list[str]:
    w, h = res
    cmd = ["ffmpeg", "-hide_banner", "-loglevel", "warning"]
    cmd += ["-f", "x11grab", "-framerate", str(fps), "-video_size", f"{w}x{h}", "-i", display]
    use_audio = audio and pulse_src is not None
    if use_audio:
        cmd += ["-f", "pulse", "-i", pulse_src]

    vf = "scale=1920:1080:force_original_aspect_ratio=decrease,pad=1920:1080:(ow-iw)/2:(oh-ih)/2,format=nv12"
    if encoder.endswith("_vaapi"):
        cmd = ["ffmpeg", "-hide_banner", "-loglevel", "warning", "-vaapi_device", "/dev/dri/renderD128"] + cmd[4:]
        vf += ",hwupload"
    cmd += ["-vf", vf]

    if encoder == "libx264":
        cmd += ["-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency", "-bf", "0"]
    elif encoder == "libx265":
        cmd += ["-c:v", "libx265", "-preset", "ultrafast", "-tune", "zerolatency"]
    else:
        cmd += ["-c:v", encoder, "-bf", "0"]

    cmd += [
        "-b:v", f"{bitrate_mbps}M",
        "-maxrate", f"{bitrate_mbps}M",
        "-bufsize", f"{max(2, bitrate_mbps // 2)}M",
        "-g", str(fps),
    ]
    if use_audio:
        cmd += ["-c:a", "aac", "-b:a", "192k", "-ar", "48000", "-ac", "2"]
    cmd += ["-f", "rtp_mpegts", "-mpegts_flags", "+resend_headers", f"rtp://{tv_ip}:{rtp_port}?pkt_size=1316"]
    return cmd


def start_wayland_gstreamer(tv_ip: str, rtp_port: int, fps: int, bitrate_mbps: int, audio: bool, pulse_src: str | None) -> tuple[subprocess.Popen, object]:
    """Uses XDG Desktop Portal ScreenCast + PipeWire + GStreamer for Wayland compositors."""
    try:
        import gi
        gi.require_version("Gio", "2.0")
        gi.require_version("GLib", "2.0")
        from gi.repository import Gio, GLib
    except Exception as exc:
        raise RuntimeError(
            "Wayland casting requires PyGObject (python3-gi) and GStreamer (gstreamer1.0-plugins-bad/ugly, pipewire). "
            f"Import error: {exc}"
        ) from exc

    if not shutil.which("gst-launch-1.0"):
        raise RuntimeError("gst-launch-1.0 not found. Install GStreamer tools (gst-launch-1.0 + pipewiresrc + x264enc/vaapih264enc).")

    bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
    portal = Gio.DBusProxy.new_sync(
        bus, Gio.DBusProxyFlags.NONE, None,
        "org.freedesktop.portal.Desktop",
        "/org/freedesktop/portal/desktop",
        "org.freedesktop.portal.ScreenCast",
        None,
    )

    loop = GLib.MainLoop()
    result_box: dict[str, object] = {}
    sender_name = bus.get_unique_name().lstrip(":").replace(".", "_")

    def call_portal(method: str, params: GLib.Variant, token: str) -> dict:
        req_path = f"/org/freedesktop/portal/desktop/request/{sender_name}/{token}"
        box: dict[str, dict] = {}

        def on_resp(_conn, _sender, _path, _iface, _sig, parameters, _user=None):
            code, results = parameters.unpack()
            box["code"] = code
            box["results"] = results
            loop.quit()

        sub = bus.signal_subscribe(
            "org.freedesktop.portal.Desktop",
            "org.freedesktop.portal.Request",
            "Response",
            req_path,
            None,
            Gio.DBusSignalFlags.NO_MATCH_RULE,
            on_resp,
        )
        try:
            portal.call_sync(method, params, Gio.DBusCallFlags.NONE, -1, None)
            loop.run()
        finally:
            bus.signal_unsubscribe(sub)
        if box.get("code", 1) != 0:
            raise RuntimeError(f"ScreenCast portal {method} canceled or failed (code={box.get('code')})")
        return box["results"]

    t1 = f"miratv_s_{os.getpid()}"
    s_res = call_portal("CreateSession", GLib.Variant("(a{sv})", ({
        "handle_token": GLib.Variant("s", t1),
        "session_handle_token": GLib.Variant("s", f"miratv_{os.getpid()}"),
    },)), t1)
    session_handle = s_res["session_handle"]

    t2 = f"miratv_src_{os.getpid()}"
    call_portal("SelectSources", GLib.Variant("(oa{sv})", (session_handle, {
        "handle_token": GLib.Variant("s", t2),
        "types": GLib.Variant("u", 1),  # Monitor
        "multiple": GLib.Variant("b", False),
        "cursor_mode": GLib.Variant("u", 2),  # Embedded cursor
    })), t2)

    t3 = f"miratv_go_{os.getpid()}"
    start_res = call_portal("Start", GLib.Variant("(osa{sv})", (session_handle, "", {
        "handle_token": GLib.Variant("s", t3),
    })), t3)
    streams = start_res.get("streams") or []
    if not streams:
        raise RuntimeError("No PipeWire stream returned by ScreenCast portal")
    node_id = streams[0][0]

    fd_res, fd_list = portal.call_with_unix_fd_list_sync(
        "OpenPipeWireRemote",
        GLib.Variant("(oa{sv})", (session_handle, {})),
        Gio.DBusCallFlags.NONE,
        -1,
        None,
        None,
    )
    pw_fd = fd_list.get(fd_res.unpack()[0])
    os.set_inheritable(pw_fd, True)

    gst_cmd = [
        "gst-launch-1.0", "-q",
        "pipewiresrc", f"fd={pw_fd}", f"path={node_id}", "do-timestamp=true", "keepalive-time=1000",
        "!", "videoconvert",
        "!", "videoscale",
        "!", f"video/x-raw,width=1920,height=1080,framerate={fps}/1,pixel-aspect-ratio=1/1",
        "!", "x264enc", "tune=zerolatency", "speed-preset=ultrafast", f"bitrate={bitrate_mbps * 1000}", f"key-int-max={fps}",
        "!", "video/x-h264,stream-format=byte-stream",
        "!", "queue",
        "!", "mux.",
    ]
    if audio and pulse_src:
        gst_cmd += [
            "pulsesrc", f"device={pulse_src}", "!", "audioconvert", "!", "audioresample",
            "!", "audio/x-raw,rate=48000,channels=2",
            "!", "avenc_aac", "bitrate=192000",
            "!", "aacparse",
            "!", "queue",
            "!", "mux.",
        ]
    gst_cmd += [
        "mpegtsmux", "name=mux",
        "!", "rtpmp2tpay",
        "!", "udpsink", f"host={tv_ip}", f"port={rtp_port}", "sync=false", "async=false",
    ]
    proc = subprocess.Popen(gst_cmd, pass_fds=(pw_fd,))
    os.close(pw_fd)
    return proc, result_box


def main() -> int:
    parser = argparse.ArgumentParser(description="MiraTV Linux Miracast LAN Sender (X11 & Wayland)")
    parser.add_argument("--ip", default="", help="TV IP address (auto-discovered if omitted)")
    parser.add_argument("--fps", type=int, default=60, help="Target FPS (default: 60)")
    parser.add_argument("--bitrate", type=int, default=12, help="Video bitrate in Mbps (default: 12)")
    parser.add_argument("--codec", choices=["h264", "hevc"], default="h264", help="Video codec on X11 (default: h264)")
    parser.add_argument("--no-audio", action="store_true", help="Disable system audio capture")
    parser.add_argument("--backend", choices=["auto", "x11", "wayland"], default="auto", help="Capture backend")
    args = parser.parse_args()

    tv_ip = args.ip.strip() or discover_tv_ip()
    if not tv_ip:
        print("[MiraTV] Could not auto-discover MiraTV on LAN. Pass --ip <TV_IP>.", file=sys.stderr)
        return 1

    print(f"[MiraTV] Target TV: {tv_ip} (fps={args.fps}, bitrate={args.bitrate}M, audio={not args.no_audio})")

    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.settimeout(6.0)
    try:
        sock.connect((tv_ip, RTSP_PORT))
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    except OSError as exc:
        print(f"[MiraTV] Could not connect to {tv_ip}:{RTSP_PORT}: {exc}", file=sys.stderr)
        return 2

    local_ip = sock.getsockname()[0]
    session = RtspSession(sock, local_ip)
    try:
        rtp_port = session.negotiate()
    except Exception as exc:
        print(f"[MiraTV] RTSP negotiation failed: {exc}", file=sys.stderr)
        sock.close()
        return 3

    print(f"[MiraTV] Negotiated WFD stream -> rtp://{tv_ip}:{rtp_port}")
    backend = args.backend
    if backend == "auto":
        session_type = os.environ.get("XDG_SESSION_TYPE", "").lower()
        backend = "wayland" if session_type == "wayland" or (os.environ.get("WAYLAND_DISPLAY") and not os.environ.get("DISPLAY")) else "x11"

    pulse_src = None if args.no_audio else detect_pulse_monitor()
    proc: subprocess.Popen | None = None
    stop_event = threading.Event()

    def on_sig(_sig, _frame) -> None:
        stop_event.set()

    signal.signal(signal.SIGINT, on_sig)
    signal.signal(signal.SIGTERM, on_sig)

    try:
        if backend == "wayland":
            print("[MiraTV] Starting Wayland ScreenCast Portal + PipeWire stream...")
            proc, _ = start_wayland_gstreamer(tv_ip, rtp_port, args.fps, args.bitrate, not args.no_audio, pulse_src)
        else:
            if not shutil.which("ffmpeg"):
                print("[MiraTV] ffmpeg not found in PATH.", file=sys.stderr)
                return 4
            display = os.environ.get("DISPLAY", ":0")
            res = detect_x11_resolution()
            encoder = pick_ffmpeg_encoder(args.codec)
            print(f"[MiraTV] Starting X11 capture ({res[0]}x{res[1]}, encoder={encoder})...")
            cmd = build_x11_ffmpeg_cmd(tv_ip, rtp_port, args.fps, args.bitrate, args.codec, not args.no_audio, display, res, encoder, pulse_src)
            proc = subprocess.Popen(cmd, stdin=subprocess.PIPE)

        print("[MiraTV] Streaming live! Press Ctrl+C (or Back on TV remote) to stop.")
        ctrl_thread = threading.Thread(target=session.pump_until_stopped, args=(stop_event,), daemon=True)
        ctrl_thread.start()

        while not stop_event.is_set() and not session.teardown_received:
            if proc.poll() is not None:
                break
            time.sleep(0.2)
    finally:
        stop_event.set()
        if proc and proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout=2)
            except subprocess.TimeoutExpired:
                proc.kill()
        session.send_teardown()
        sock.close()
        print("[MiraTV] Stopped.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
