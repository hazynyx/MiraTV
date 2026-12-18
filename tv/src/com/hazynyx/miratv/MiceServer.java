package com.hazynyx.miratv;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Enumeration;

/**
 * [MS-MICE] (Miracast over Infrastructure Connection Establishment) TCP control listener on port
 * 7250. Allows Windows 11 / LAN Miracast senders to trigger a standard WFD RTSP session back to
 * the sender's RTSP port (7236) over Ethernet or Wi-Fi without needing Wi-Fi Direct WFD IEs.
 */
final class MiceServer {
    static final int MICE_PORT = 7250;
    static final int DEFAULT_RTSP_PORT = 7236;
    static final int CMD_SOURCE_READY = 0x01;
    static final int CMD_STOP_PROJECTION = 0x02;
    private static final int MAX_MESSAGE_BYTES = 16 * 1024;

    interface Listener {
        void onSourceReady(InetAddress sourceAddress, SourceReadyInfo info);
        void onStopProjection(InetAddress sourceAddress);
        void onLog(String message);
    }

    static final class SourceReadyInfo {
        final String friendlyName;
        final int rtspPort;
        final byte[] sourceId;

        SourceReadyInfo(String friendlyName, int rtspPort, byte[] sourceId) {
            this.friendlyName = friendlyName;
            this.rtspPort = rtspPort;
            this.sourceId = sourceId;
        }
    }

    static final class MiceFrame {
        final int version;
        final int command;
        final SourceReadyInfo sourceReady;

        MiceFrame(int version, int command, SourceReadyInfo sourceReady) {
            this.version = version;
            this.command = command;
            this.sourceReady = sourceReady;
        }
    }

    private final Listener listener;
    private volatile boolean running;
    private ServerSocket serverSocket;
    private Thread acceptThread;

    MiceServer(Listener listener) {
        this.listener = listener;
    }

    synchronized void start() throws IOException {
        if (running) return;
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(MICE_PORT));
        running = true;
        acceptThread = new Thread(new Runnable() {
            @Override public void run() { acceptLoop(); }
        }, "mice-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        listener.onLog("MS-MICE listening on TCP " + MICE_PORT);
    }

    synchronized void stop() {
        running = false;
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (IOException ignored) { }
            serverSocket = null;
        }
    }

    private void acceptLoop() {
        while (running) {
            ServerSocket srv = serverSocket;
            if (srv == null || srv.isClosed()) break;
            try {
                final Socket client = srv.accept();
                Thread t = new Thread(new Runnable() {
                    @Override public void run() { handleClient(client); }
                }, "mice-client");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (running) listener.onLog("MS-MICE accept: " + e.getMessage());
            }
        }
    }

    private void handleClient(Socket client) {
        InetAddress peer = client.getInetAddress();
        if (!isLocalLanAddress(peer)) {
            listener.onLog("MS-MICE rejected non-LAN peer: " + peer);
            try { client.close(); } catch (IOException ignored) { }
            return;
        }
        try {
            client.setSoTimeout(30000);
            InputStream in = client.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] tmp = new byte[4096];
            int n;
            while (running && (n = in.read(tmp)) > 0) {
                buf.write(tmp, 0, n);
                if (buf.size() > MAX_MESSAGE_BYTES * 2) {
                    throw new IOException("MS-MICE buffer overflow");
                }
                byte[] all = buf.toByteArray();
                int off = 0;
                while (off + 2 <= all.length) {
                    int msgSize = ((all[off] & 0xFF) << 8) | (all[off + 1] & 0xFF);
                    if (msgSize < 4 || msgSize > MAX_MESSAGE_BYTES) {
                        throw new IOException("Invalid MS-MICE message size: " + msgSize);
                    }
                    if (off + msgSize > all.length) break;
                    MiceFrame frame = parseFrame(all, off, msgSize);
                    off += msgSize;
                    if (frame.command == CMD_SOURCE_READY && frame.sourceReady != null) {
                        listener.onSourceReady(peer, frame.sourceReady);
                    } else if (frame.command == CMD_STOP_PROJECTION) {
                        listener.onStopProjection(peer);
                    }
                }
                buf.reset();
                if (off < all.length) buf.write(all, off, all.length - off);
            }
        } catch (IOException e) {
            if (running) listener.onLog("MS-MICE client closed: " + e.getMessage());
        } finally {
            try { client.close(); } catch (IOException ignored) { }
        }
    }

    /** Parses one complete [MS-MICE] frame. Pure Java for unit testing. */
    static MiceFrame parseFrame(byte[] data, int offset, int length) throws IOException {
        if (data == null || offset < 0 || length < 4 || offset + length > data.length) {
            throw new IOException("Truncated MS-MICE frame");
        }
        int size = ((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF);
        if (size != length) {
            throw new IOException("MS-MICE size mismatch: " + size + " vs " + length);
        }
        int version = data[offset + 2] & 0xFF;
        int command = data[offset + 3] & 0xFF;
        if (command != CMD_SOURCE_READY) {
            return new MiceFrame(version, command, null);
        }

        String friendlyName = "";
        int rtspPort = DEFAULT_RTSP_PORT;
        byte[] sourceId = null;

        int pos = offset + 4;
        int end = offset + length;
        while (pos + 3 <= end) {
            int type = data[pos] & 0xFF;
            int tlvLen = ((data[pos + 1] & 0xFF) << 8) | (data[pos + 2] & 0xFF);
            pos += 3;
            if (pos + tlvLen > end) {
                throw new IOException("MS-MICE TLV exceeds frame bounds");
            }
            if (type == 0x00 && tlvLen > 0) {
                friendlyName = new String(data, pos, tlvLen, StandardCharsets.UTF_16LE).trim();
            } else if (type == 0x02 && tlvLen >= 2) {
                int port = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
                if (port > 0) rtspPort = port;
            } else if (type == 0x03 && tlvLen == 16) {
                sourceId = new byte[16];
                System.arraycopy(data, pos, sourceId, 0, 16);
            }
            pos += tlvLen;
        }
        return new MiceFrame(version, command, new SourceReadyInfo(friendlyName, rtspPort, sourceId));
    }

    /** Accepts RFC1918 private LAN and IPv4 link-local addresses only. */
    static boolean isLocalLanAddress(InetAddress addr) {
        if (addr == null) return false;
        if (addr.isLoopbackAddress() || addr.isLinkLocalAddress() || addr.isSiteLocalAddress()) {
            return true;
        }
        byte[] b = addr.getAddress();
        if (b.length == 4) {
            int b0 = b[0] & 0xFF;
            int b1 = b[1] & 0xFF;
            if (b0 == 10) return true;
            if (b0 == 172 && b1 >= 16 && b1 <= 31) return true;
            if (b0 == 192 && b1 == 168) return true;
            if (b0 == 169 && b1 == 254) return true;
        }
        return false;
    }

    /** Returns the TV's primary non-loopback IPv4 address (preferring eth0/wlan0 over p2p0). */
    static String localLanIpv4() {
        String fallback = null;
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces == null) return null;
            for (NetworkInterface nif : Collections.list(ifaces)) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName();
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (!(addr instanceof Inet4Address)) continue;
                    String ip = addr.getHostAddress();
                    if (name.startsWith("eth") || name.startsWith("wlan")) return ip;
                    if (fallback == null && !name.startsWith("p2p")) fallback = ip;
                }
            }
        } catch (Exception ignored) { }
        return fallback;
    }
}
