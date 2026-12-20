package com.hazynyx.miratvsender;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Minimal WFD RTSP Source client connecting outbound to MiraTV Sink on TCP port 7236.
 * Negotiates M1..M7 + SETUP + PLAY, returns the negotiated UDP RTP port, and listens for
 * wfd_idr_request or TEARDOWN while streaming.
 */
final class RtspSourceClient {
    static final int RTSP_PORT = 7236;

    interface Callbacks {
        void onKeyframeRequested();
        void onRemoteTeardown();
    }

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final String localIp;
    private final StringBuilder rx = new StringBuilder();
    private int cseq = 1;
    private int rtpPort = 19000;
    private volatile boolean closed;
    private volatile Thread keepaliveThread;

    private RtspSourceClient(Socket socket) throws IOException {
        this.socket = socket;
        this.in = socket.getInputStream();
        this.out = socket.getOutputStream();
        this.localIp = socket.getLocalAddress().getHostAddress();
    }

    static RtspSourceClient connect(String tvIp, int timeoutMs) throws IOException {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(tvIp, RTSP_PORT), timeoutMs);
        s.setTcpNoDelay(true);
        s.setSoTimeout(8000);
        return new RtspSourceClient(s);
    }

    int negotiate() throws IOException {
        sendRequest("OPTIONS", "*", "Require: org.wfa.wfd1.0\r\n", null);
        readUntilStatus200();
        readIncomingOptions();

        String m3 = "wfd_video_formats\r\nwfd_audio_codecs\r\nwfd_client_rtp_ports\r\nwfd_connector_type\r\nwfd_display_edid\r\n";
        sendRequest("GET_PARAMETER", "rtsp://localhost/wfd1.0", "Content-Type: text/parameters\r\n", m3);
        String m3Resp = readUntilStatus200();
        parseRtpPort(m3Resp);

        String url = "rtsp://" + localIp + "/wfd1.0/streamid=0";
        String m4 = "wfd_video_formats: 00 00 02 10 0001ffff 00000000 00000000 00 0000 0000 00 none none\r\n"
                + "wfd_audio_codecs: AAC 00000001 00\r\n"
                + "wfd_presentation_URL: " + url + " none\r\n"
                + "wfd_client_rtp_ports: RTP/AVP/UDP;unicast " + rtpPort + " 0 mode=play\r\n";
        sendRequest("SET_PARAMETER", "rtsp://localhost/wfd1.0", "Content-Type: text/parameters\r\n", m4);
        readUntilStatus200();

        sendRequest("SET_PARAMETER", "rtsp://localhost/wfd1.0", "Content-Type: text/parameters\r\n", "wfd_trigger_method: SETUP\r\n");
        readUntilStatus200();

        String setup = readNextMessage();
        if (!setup.startsWith("SETUP ")) throw new IOException("Expected SETUP, got: " + firstLine(setup));
        sendResponse(parseCSeq(setup),
                "Session: 12345678;timeout=60\r\n"
                + "Transport: RTP/AVP/UDP;unicast;client_port=" + rtpPort + ";server_port=19002-19003\r\n");

        String play = readNextMessage();
        if (!play.startsWith("PLAY ")) throw new IOException("Expected PLAY, got: " + firstLine(play));
        sendResponse(parseCSeq(play), "Session: 12345678\r\n");
        socket.setSoTimeout(0);
        return rtpPort;
    }

    void startControlLoop(final Callbacks cb) {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    while (!closed) {
                        String msg = readNextMessage();
                        int seq = parseCSeq(msg);
                        if (msg.startsWith("TEARDOWN ")) {
                            sendResponse(seq, "");
                            if (cb != null) cb.onRemoteTeardown();
                            break;
                        } else if (msg.startsWith("SET_PARAMETER ")) {
                            sendResponse(seq, "");
                            if (msg.contains("wfd_idr_request") && cb != null) cb.onKeyframeRequested();
                        } else if (!msg.startsWith("RTSP/")) {
                            sendResponse(seq, "");
                        }
                    }
                } catch (IOException ignored) {
                    if (!closed && cb != null) cb.onRemoteTeardown();
                }
            }
        }, "rtsp-ctrl");
        t.setDaemon(true);
        t.start();

        Thread ka = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    while (!closed) {
                        Thread.sleep(20000);
                        if (closed) break;
                        sendRequest("GET_PARAMETER", "rtsp://localhost/wfd1.0", "Session: 12345678\r\n", null);
                    }
                } catch (InterruptedException ignored) {
                } catch (IOException ignored) {
                    if (!closed && cb != null) cb.onRemoteTeardown();
                }
            }
        }, "rtsp-keepalive");
        keepaliveThread = ka;
        ka.setDaemon(true);
        ka.start();
    }

    synchronized void close() {
        if (closed) return;
        closed = true;
        if (keepaliveThread != null) keepaliveThread.interrupt();
        try {
            sendRequest("TEARDOWN", "rtsp://" + localIp + "/wfd1.0/streamid=0", "Session: 12345678\r\n", null);
        } catch (IOException ignored) { }
        try { socket.close(); } catch (IOException ignored) { }
    }

    private void readIncomingOptions() throws IOException {
        for (int i = 0; i < 4; i++) {
            String msg = readNextMessage();
            if (msg.startsWith("OPTIONS ")) {
                sendResponse(parseCSeq(msg),
                        "Public: org.wfa.wfd1.0, SETUP, TEARDOWN, PLAY, PAUSE, GET_PARAMETER, SET_PARAMETER\r\n");
                return;
            }
        }
    }

    private String readUntilStatus200() throws IOException {
        while (true) {
            String msg = readNextMessage();
            if (msg.startsWith("RTSP/1.0 200")) return msg;
            if (msg.startsWith("OPTIONS ")) {
                sendResponse(parseCSeq(msg),
                        "Public: org.wfa.wfd1.0, SETUP, TEARDOWN, PLAY, PAUSE, GET_PARAMETER, SET_PARAMETER\r\n");
            }
        }
    }

    private void parseRtpPort(String msg) {
        for (String line : msg.split("\r\n")) {
            if (line.regionMatches(true, 0, "wfd_client_rtp_ports:", 0, 21)) {
                String[] parts = line.substring(21).trim().split("\\s+");
                if (parts.length >= 2) {
                    try {
                        int p = Integer.parseInt(parts[1]);
                        if (p > 0) rtpPort = p;
                    } catch (NumberFormatException ignored) { }
                }
            }
        }
    }

    private String readNextMessage() throws IOException {
        byte[] buf = new byte[4096];
        while (true) {
            String cur = rx.toString();
            int idx = cur.indexOf("\r\n\r\n");
            if (idx >= 0) {
                String head = cur.substring(0, idx);
                int len = parseContentLength(head);
                int total = idx + 4 + len;
                if (cur.length() >= total) {
                    String full = cur.substring(0, total);
                    rx.delete(0, total);
                    return full;
                }
            }
            int n = in.read(buf);
            if (n < 0) throw new IOException("RTSP EOF");
            rx.append(new String(buf, 0, n, StandardCharsets.UTF_8));
        }
    }

    private static int parseContentLength(String head) {
        for (String line : head.split("\r\n")) {
            int c = line.indexOf(':');
            if (c > 0 && line.substring(0, c).trim().equalsIgnoreCase("Content-Length")) {
                try { return Integer.parseInt(line.substring(c + 1).trim()); } catch (NumberFormatException ignored) { }
            }
        }
        return 0;
    }

    private static int parseCSeq(String msg) {
        for (String line : msg.split("\r\n")) {
            int c = line.indexOf(':');
            if (c > 0 && line.substring(0, c).trim().equalsIgnoreCase("CSeq")) {
                try { return Integer.parseInt(line.substring(c + 1).trim()); } catch (NumberFormatException ignored) { }
            }
        }
        return 0;
    }

    private static String firstLine(String msg) {
        int i = msg.indexOf('\r');
        return i < 0 ? msg : msg.substring(0, i);
    }

    private synchronized void sendRequest(String method, String target, String headers, String body) throws IOException {
        int seq = cseq++;
        byte[] b = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        String h = method + " " + target + " RTSP/1.0\r\nCSeq: " + seq + "\r\n" + headers
                + (b.length > 0 ? "Content-Length: " + b.length + "\r\n" : "") + "\r\n";
        out.write(h.getBytes(StandardCharsets.UTF_8));
        if (b.length > 0) out.write(b);
        out.flush();
    }

    private synchronized void sendResponse(int seq, String headers) throws IOException {
        String h = "RTSP/1.0 200 OK\r\nCSeq: " + seq + "\r\n" + headers + "\r\n";
        out.write(h.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
