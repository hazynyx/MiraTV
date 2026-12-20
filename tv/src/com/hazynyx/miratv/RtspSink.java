package com.hazynyx.miratv;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * The sink side of a Miracast (Wi-Fi Display) RTSP session. Connects to the source on port 7236
 * (over Wi-Fi Direct or LAN MS-MICE), performs M1..M5 + SETUP + PLAY, and feeds MPEG-TS over RTP
 * (UDP or TCP) into {@link TsPlayer}.
 */
final class RtspSink {
    interface Log { void note(String message); }

    static final int RTP_PORT = 19000;
    private static final int ACCEPT_MS = 15000;

    private final Socket socket;
    private final Log log;
    private final InetAddress source;
    private final InetAddress local;
    private OutputStream out;
    private int cseq = 100;
    private final Map<Integer, String> pending = new HashMap<Integer, String>();
    private String url = "rtsp://localhost/wfd1.0/streamid=0";

    private DatagramSocket udp, rtcp;
    private ServerSocket tcpServer;
    private volatile Socket rtpSocket;
    private volatile boolean closed;
    private volatile long lastRtpMs;
    private boolean tcp;

    private volatile int srcSsrc;
    private volatile long extSeq, totalLost;
    private int lastSeq = -1, cycles;
    private long reportedSeq, reportedLost;

    private final TsPlayer player;

    RtspSink(Socket socket, Log log, TsPlayer player) {
        this.socket = socket;
        this.log = log;
        this.player = player;
        this.source = socket.getInetAddress();
        this.local = socket.getLocalAddress();
        if (player != null) player.setKeyframeRequest(new Runnable() {
            @Override public void run() { requestKeyframe(); }
        });
    }

    void close() {
        closed = true;
        closeTransport();
        try { socket.close(); } catch (IOException ignored) { }
    }

    void run() {
        try {
            socket.setSoTimeout(60000);
            InputStream in = socket.getInputStream();
            out = socket.getOutputStream();
            RtspText messages = new RtspText();
            byte[] buf = new byte[8192];
            while (!closed) {
                int n;
                try {
                    n = in.read(buf);
                } catch (SocketTimeoutException ste) {
                    long lastPkt = lastRtpMs;
                    if (lastPkt > 0 && System.currentTimeMillis() - lastPkt < 15000) {
                        request("GET_PARAMETER", url, null);
                        continue;
                    }
                    throw ste;
                }
                if (n <= 0) break;
                for (RtspText.Message m : messages.feed(buf, n)) {
                    if (!handle(m.head, m.body)) return;
                }
            }
            log.note("closed by source");
        } catch (IOException e) {
            if (!closed) log.note("session: " + e.getMessage());
        } catch (RuntimeException e) {
            log.note("session ended by a message it could not read: " + e);
        } finally {
            closed = true;
            closeTransport();
            try { socket.close(); } catch (IOException ignored) { }
        }
    }

    private boolean handle(String head, String body) throws IOException {
        String first = head.split("\r\n")[0];
        log.note("<< " + first + (body.isEmpty() ? "" : " [" + body.replace("\r\n", " ; ").trim() + "]"));
        int seq = RtspText.headerInt(head, "cseq");
        if (first.startsWith("RTSP/")) {
            onReply(seq, first, head);
            return true;
        }
        String method = first.split(" ")[0];
        if (method.equals("TEARDOWN")) {
            reply(seq, "", null);
            log.note("TEARDOWN received");
            return false;
        } else if (method.equals("OPTIONS")) {
            reply(seq, "Public: OPTIONS, GET_PARAMETER, PAUSE, PLAY, SETUP, SET_PARAMETER, TEARDOWN, org.wfa.wfd1.0\r\n"
                    + "User-Agent: " + WfdCaps.USER_AGENT + "\r\n", null);
            request("OPTIONS", "*", "Require: org.wfa.wfd1.0\r\nUser-Agent: " + WfdCaps.USER_AGENT + "\r\n");
        } else if (method.equals("GET_PARAMETER")) {
            reply(seq, "", body.trim().isEmpty() ? null : WfdCaps.describe(body, RTP_PORT));
        } else if (method.equals("SET_PARAMETER")) {
            reply(seq, "", null);
            for (String line : body.split("\r\n")) {
                if (line.startsWith("wfd_presentation_URL:")) {
                    String[] p = line.substring(21).trim().split(" ");
                    if (p.length > 0 && p[0].startsWith("rtsp://")) url = p[0];
                }
                if (line.startsWith("wfd_sec_rtp_transport:") && line.contains("TCP")) tcp = true;
            }
            if (body.contains("wfd_trigger_method: SETUP")) setup();
            if (body.contains("wfd_trigger_method: TEARDOWN")) return false;
        } else {
            reply(seq, "", null);
        }
        return true;
    }

    private void setup() throws IOException {
        closeTransport();
        if (tcp) {
            final ServerSocket server = new ServerSocket(RTP_PORT, 2, local);
            tcpServer = server;
            new Thread(new Runnable() {
                @Override public void run() { receiveTcp(server); }
            }).start();
            request("SETUP", url, "Transport: RTP/AVP/TCP;unicast;client_port=" + RTP_PORT + "\r\n");
            return;
        }
        udp = new DatagramSocket(new InetSocketAddress(local, RTP_PORT));
        startRtcp();
        new Thread(new Runnable() {
            @Override public void run() { receiveRtp(udp); }
        }).start();
        request("SETUP", url, "Transport: RTP/AVP/UDP;unicast;client_port=" + RTP_PORT + "\r\n");
    }

    private void onReply(int seq, String status, String head) throws IOException {
        String what;
        synchronized (pending) { what = pending.remove(seq); }
        if (what == null) return;
        if (!status.contains(" 200")) {
            log.note("!! " + what + " refused: " + status);
            return;
        }
        if (what.equals("SETUP")) {
            String session = RtspText.headerValue(head, "session");
            if (session == null) session = "";
            int semi = session.indexOf(';');
            if (semi >= 0) session = session.substring(0, semi);
            request("PLAY", url, "Session: " + session.trim() + "\r\n");
        } else if (what.equals("PLAY")) {
            log.note("PLAY accepted, waiting for picture on port " + RTP_PORT);
        }
    }

    private final class Pump {
        private final java.util.concurrent.LinkedBlockingQueue<byte[]> queue = new java.util.concurrent.LinkedBlockingQueue<byte[]>(4000);
        private final byte[] stop = new byte[0];
        private long packets, bytes, lost, dropped, maxGap, maxQueue;
        private volatile long failures;
        private long last = System.currentTimeMillis(), prev = last;
        private int expected = -1;

        Pump() {
            new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        while (true) {
                            byte[] pkt = queue.take();
                            if (pkt == stop) return;
                            try {
                                if (player != null) player.feedRtp(pkt, pkt.length);
                            } catch (RuntimeException e) {
                                if (failures++ < 3) log.note("a packet could not be decoded: " + e);
                            }
                        }
                    } catch (InterruptedException ignored) { }
                }
            }, "rtp-decode").start();
        }

        void packet(byte[] b, int len) {
            long now = System.currentTimeMillis();
            lastRtpMs = now;
            packets++;
            bytes += len;
            if (len >= 12) {
                int seq = ((b[2] & 0xFF) << 8) | (b[3] & 0xFF);
                srcSsrc = ((b[8] & 0xFF) << 24) | ((b[9] & 0xFF) << 16) | ((b[10] & 0xFF) << 8) | (b[11] & 0xFF);
                if (seq < lastSeq - 30000) cycles += 65536;
                lastSeq = seq;
                extSeq = cycles + seq;
                if (expected >= 0 && seq != expected) {
                    int missing = (seq - expected) & 0xFFFF;
                    if (missing < 1000) { lost += missing; totalLost = lost; }
                }
                expected = (seq + 1) & 0xFFFF;
            }
            maxGap = Math.max(maxGap, now - prev);
            prev = now;
            byte[] copy = java.util.Arrays.copyOf(b, len);
            if (!queue.offer(copy)) {
                queue.poll();
                queue.offer(copy);
                dropped++;
            }
            maxQueue = Math.max(maxQueue, queue.size());
            if (packets == 1) log.note("first RTP packet, " + len + " bytes");
            if (now - last >= 5000) {
                log.note("RTP: " + packets + " packets, lost " + lost + ", dropped " + dropped
                        + ", longest gap " + maxGap + " ms, queue max " + maxQueue);
                maxGap = 0;
                maxQueue = 0;
                last = now;
            }
        }

        void close() { queue.offer(stop); }
    }

    private void receiveRtp(final DatagramSocket s) {
        try { s.setReceiveBufferSize(4 << 20); } catch (java.net.SocketException ignored) { }
        Pump pump = new Pump();
        byte[] b = new byte[2048];
        try {
            while (!s.isClosed() && !closed) {
                DatagramPacket p = new DatagramPacket(b, b.length);
                s.receive(p);
                if (!source.equals(p.getAddress())) continue;
                pump.packet(b, p.getLength());
            }
        } catch (IOException ignored) {
        } finally {
            pump.close();
        }
    }

    private void receiveTcp(final ServerSocket server) {
        Pump pump = new Pump();
        Socket s = null;
        try {
            long deadline = System.currentTimeMillis() + ACCEPT_MS;
            while (s == null && !closed) {
                int left = (int) (deadline - System.currentTimeMillis());
                if (left <= 0) throw new SocketTimeoutException("the source did not connect for RTP");
                server.setSoTimeout(left);
                Socket c = server.accept();
                if (source.equals(c.getInetAddress())) s = c;
                else try { c.close(); } catch (IOException ignored) { }
            }
            if (s == null) return;
            rtpSocket = s;
            log.note("source connected for RTP over TCP");
            s.setReceiveBufferSize(4 << 20);
            s.setSoTimeout(30000);
            InputStream in = s.getInputStream();
            byte[] b = new byte[65536];
            boolean first = true;
            while (!closed) {
                int hi = in.read();
                int lo = in.read();
                if (hi < 0 || lo < 0) break;
                int len = (hi << 8) | lo;
                readFully(in, b, len);
                if (first) {
                    first = false;
                    log.note("first TCP frame, length " + len);
                }
                pump.packet(b, len);
            }
        } catch (IOException e) {
            if (!closed) log.note("RTP over TCP: " + e.getMessage());
        } finally {
            pump.close();
            if (s != null) try { s.close(); } catch (IOException ignored) { }
            try { server.close(); } catch (IOException ignored) { }
        }
    }

    private static void readFully(InputStream in, byte[] b, int len) throws IOException {
        int got = 0;
        while (got < len) {
            int n = in.read(b, got, len - got);
            if (n < 0) throw new IOException("stream ended inside a packet");
            got += n;
        }
    }

    private void startRtcp() {
        try {
            rtcp = new DatagramSocket(new InetSocketAddress(local, RTP_PORT + 1));
            new Thread(new Runnable() {
                @Override public void run() {
                    byte[] in = new byte[512];
                    while (rtcp != null && !rtcp.isClosed()) {
                        try {
                            Thread.sleep(1000);
                            if (srcSsrc != 0) sendRr();
                            rtcp.setSoTimeout(10);
                            try { rtcp.receive(new DatagramPacket(in, in.length)); } catch (IOException ignored) { }
                        } catch (Exception ignored) { }
                    }
                }
            }, "rtcp-rr").start();
        } catch (Exception ignored) { }
    }

    private void sendRr() {
        try {
            long ext = extSeq, lost = totalLost;
            long dExt = ext - reportedSeq, dLost = lost - reportedLost;
            reportedSeq = ext; reportedLost = lost;
            int frac = dExt > 0 && dLost > 0 ? Math.min(255, (int) (dLost * 256 / dExt)) : 0;
            byte[] rr = new byte[32];
            rr[0] = (byte) 0x81; rr[1] = (byte) 201; rr[3] = 7;
            rr[4] = 0x12; rr[5] = 0x34; rr[6] = 0x56; rr[7] = 0x78;
            int s = srcSsrc;
            rr[8] = (byte) (s >> 24); rr[9] = (byte) (s >> 16); rr[10] = (byte) (s >> 8); rr[11] = (byte) s;
            rr[12] = (byte) frac;
            rr[13] = (byte) (lost >> 16); rr[14] = (byte) (lost >> 8); rr[15] = (byte) lost;
            rr[16] = (byte) (ext >> 24); rr[17] = (byte) (ext >> 16); rr[18] = (byte) (ext >> 8); rr[19] = (byte) ext;
            if (rtcp != null && !rtcp.isClosed()) {
                rtcp.send(new DatagramPacket(rr, rr.length, source, RTP_PORT + 1));
            }
        } catch (Exception ignored) { }
    }

    private void closeTransport() {
        if (udp != null) { udp.close(); udp = null; }
        if (rtcp != null) { rtcp.close(); rtcp = null; }
        if (tcpServer != null) { try { tcpServer.close(); } catch (IOException ignored) { } tcpServer = null; }
        if (rtpSocket != null) { try { rtpSocket.close(); } catch (IOException ignored) { } rtpSocket = null; }
    }

    private synchronized void requestKeyframe() {
        if (out == null || closed) return;
        try {
            request("SET_PARAMETER", url, "Content-Type: text/parameters\r\n", "wfd_idr_request\r\n");
            log.note(">> IDR keyframe requested");
        } catch (IOException ignored) { }
    }

    private synchronized void reply(int seq, String headers, String body) throws IOException {
        byte[] b = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        String h = "RTSP/1.0 200 OK\r\nCSeq: " + seq + "\r\n" + headers
                + (b.length > 0 ? "Content-Type: text/parameters\r\nContent-Length: " + b.length + "\r\n" : "")
                + "\r\n";
        out.write(h.getBytes(StandardCharsets.UTF_8));
        if (b.length > 0) out.write(b);
        out.flush();
    }

    private synchronized void request(String method, String target, String headers) throws IOException {
        request(method, target, headers, null);
    }

    private synchronized void request(String method, String target, String headers, String body) throws IOException {
        int seq = ++cseq;
        synchronized (pending) { pending.put(seq, method); }
        byte[] b = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        String msg = method + " " + target + " RTSP/1.0\r\nCSeq: " + seq + "\r\n" + headers
                + (b.length > 0 ? "Content-Length: " + b.length + "\r\n" : "") + "\r\n";
        out.write(msg.getBytes(StandardCharsets.UTF_8));
        if (b.length > 0) out.write(b);
        out.flush();
        log.note(">> " + method + " " + target);
    }
}
