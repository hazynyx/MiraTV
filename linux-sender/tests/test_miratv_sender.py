import importlib.util
import socket
import threading
import unittest
from pathlib import Path

MODULE_PATH = Path(__file__).resolve().parents[1] / "miratv-sender.py"
SPEC = importlib.util.spec_from_file_location("miratv_sender", MODULE_PATH)
miratv_sender = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(miratv_sender)


class LinuxSenderTests(unittest.TestCase):
    def test_is_rfc1918_ipv4(self) -> None:
        self.assertTrue(miratv_sender.is_rfc1918_ipv4("192.168.1.128"))
        self.assertTrue(miratv_sender.is_rfc1918_ipv4("10.0.0.5"))
        self.assertTrue(miratv_sender.is_rfc1918_ipv4("172.16.4.2"))
        self.assertFalse(miratv_sender.is_rfc1918_ipv4("169.254.1.2"))
        self.assertFalse(miratv_sender.is_rfc1918_ipv4("8.8.8.8"))
        self.assertFalse(miratv_sender.is_rfc1918_ipv4("not.an.ip"))

    def test_build_mdns_ptr_query(self) -> None:
        pkt = miratv_sender.build_mdns_ptr_query("_miratv._tcp.local.")
        self.assertIn(b"\x07_miratv\x04_tcp\x05local\x00", pkt)
        self.assertTrue(pkt.endswith(b"\x00\x0c\x00\x01"))

    def test_build_x11_ffmpeg_cmd(self) -> None:
        cmd = miratv_sender.build_x11_ffmpeg_cmd(
            "192.168.1.128", 19000, 60, 12, "h264", True, ":0", (1920, 1080), "libx264", "default.monitor"
        )
        self.assertIn("x11grab", cmd)
        self.assertIn("pulse", cmd)
        self.assertIn("rtp_mpegts", cmd)
        self.assertIn("rtp://192.168.1.128:19000?pkt_size=1316", cmd)

    def test_rtsp_negotiate_loopback(self) -> None:
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.bind(("127.0.0.1", 0))
        srv.listen(1)
        port = srv.getsockname()[1]

        def mock_sink() -> None:
            conn, _ = srv.accept()
            conn.settimeout(5.0)
            rx = ""
            with conn:
                def recv_msg() -> str:
                    nonlocal rx
                    while True:
                        idx = rx.find("\r\n\r\n")
                        if idx >= 0:
                            head = rx[:idx]
                            cl = 0
                            for line in head.split("\r\n"):
                                if ":" in line:
                                    k, v = line.split(":", 1)
                                    if k.strip().lower() == "content-length" and v.strip().isdigit():
                                        cl = int(v.strip())
                            total = idx + 4 + cl
                            if len(rx) >= total:
                                msg = rx[:total]
                                rx = rx[total:]
                                return msg
                        chunk = conn.recv(4096)
                        if not chunk:
                            raise EOFError("unexpected EOF in mock_sink")
                        rx += chunk.decode("utf-8")

                def cseq(msg: str) -> str:
                    for line in msg.split("\r\n"):
                        if line.lower().startswith("cseq:"):
                            return line.split(":", 1)[1].strip()
                    return "0"

                m1 = recv_msg()
                self.assertTrue(m1.startswith("OPTIONS "))
                conn.sendall(f"RTSP/1.0 200 OK\r\nCSeq: {cseq(m1)}\r\n\r\n".encode())
                conn.sendall(b"OPTIONS * RTSP/1.0\r\nCSeq: 101\r\n\r\n")
                m2_resp = recv_msg()
                self.assertTrue(m2_resp.startswith("RTSP/1.0 200"))

                m3 = recv_msg()
                self.assertTrue(m3.startswith("GET_PARAMETER "))
                body = "wfd_client_rtp_ports: RTP/AVP/UDP;unicast 19444 0 mode=play\r\n"
                conn.sendall(
                    f"RTSP/1.0 200 OK\r\nCSeq: {cseq(m3)}\r\nContent-Length: {len(body)}\r\n\r\n{body}".encode()
                )

                m4 = recv_msg()
                self.assertTrue(m4.startswith("SET_PARAMETER "))
                conn.sendall(f"RTSP/1.0 200 OK\r\nCSeq: {cseq(m4)}\r\n\r\n".encode())

                m5 = recv_msg()
                self.assertTrue(m5.startswith("SET_PARAMETER "))
                conn.sendall(f"RTSP/1.0 200 OK\r\nCSeq: {cseq(m5)}\r\n\r\n".encode())

                conn.sendall(b"SETUP rtsp://127.0.0.1/wfd1.0/streamid=0 RTSP/1.0\r\nCSeq: 102\r\n\r\n")
                setup_resp = recv_msg()
                self.assertTrue(setup_resp.startswith("RTSP/1.0 200"))

                conn.sendall(b"PLAY rtsp://127.0.0.1/wfd1.0/streamid=0 RTSP/1.0\r\nCSeq: 103\r\n\r\n")
                play_resp = recv_msg()
                self.assertTrue(play_resp.startswith("RTSP/1.0 200"))

        t = threading.Thread(target=mock_sink, daemon=True)
        t.start()

        cli = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        cli.settimeout(5.0)
        cli.connect(("127.0.0.1", port))
        try:
            sess = miratv_sender.RtspSession(cli, "127.0.0.1")
            rtp_port = sess.negotiate()
            self.assertEqual(rtp_port, 19444)
        finally:
            cli.close()
            t.join(timeout=5.0)
            srv.close()


if __name__ == "__main__":
    unittest.main()
