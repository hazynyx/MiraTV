package com.hazynyx.miratvsender;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Discovers MiraTV receivers on the local Wi-Fi LAN via:
 * 1) Cached IP check on port 7250 (instant),
 * 2) NsdManager _miratv._tcp mDNS discovery (with friendly name),
 * 3) Parallel /24 TCP port 7250 probe fallback.
 */
final class TvDiscovery {
    private static final int MICE_PORT = 7250;

    static final class Device {
        final String name;
        final String ip;

        Device(String name, String ip) {
            this.name = name;
            this.ip = ip;
        }
    }

    interface NearbyListener {
        void onDeviceFound(Device device);
        void onScanFinished();
    }

    static final class DiscoverySession {
        private final AtomicBoolean stopped = new AtomicBoolean(false);
        private volatile NsdManager nsd;
        private volatile NsdManager.DiscoveryListener nsdListener;
        private volatile ExecutorService probePool;
        private volatile Thread worker;

        void stop() {
            if (!stopped.compareAndSet(false, true)) return;
            if (nsd != null && nsdListener != null) {
                try { nsd.stopServiceDiscovery(nsdListener); } catch (Exception ignored) { }
            }
            if (probePool != null) probePool.shutdownNow();
            if (worker != null) worker.interrupt();
        }

        boolean isStopped() { return stopped.get(); }
    }

    private TvDiscovery() { }

    static String findTvIp(Context ctx, String preferredIp) {
        if (preferredIp != null && !preferredIp.trim().isEmpty() && isPortOpen(preferredIp.trim(), 400)) {
            return preferredIp.trim();
        }
        String mdns = discoverViaNsd(ctx, 2000);
        if (mdns != null) return mdns;
        return probeSubnet();
    }

    static DiscoverySession discoverNearby(
            final Context ctx,
            final String preferredIp,
            final String preferredName,
            final NearbyListener listener) {
        final DiscoverySession session = new DiscoverySession();
        final ConcurrentHashMap<String, String> seen = new ConcurrentHashMap<String, String>();

        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                if (preferredIp != null && !preferredIp.trim().isEmpty()) {
                    String ip = preferredIp.trim();
                    if (isPortOpen(ip, 400) && !session.isStopped()) {
                        String name = (preferredName != null && !preferredName.trim().isEmpty())
                                ? preferredName.trim() : "MiraTV";
                        seen.put(ip, name);
                        listener.onDeviceFound(new Device(name, ip));
                    }
                }

                if (session.isStopped()) return;

                final NsdManager nsd = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
                final BlockingQueue<NsdServiceInfo> queue = new LinkedBlockingQueue<NsdServiceInfo>();
                if (nsd != null) {
                    session.nsd = nsd;
                    NsdManager.DiscoveryListener dl = new NsdManager.DiscoveryListener() {
                        @Override public void onDiscoveryStarted(String regType) { }
                        @Override public void onServiceFound(NsdServiceInfo info) {
                            if (!session.isStopped()) queue.offer(info);
                        }
                        @Override public void onServiceLost(NsdServiceInfo info) { }
                        @Override public void onDiscoveryStopped(String serviceType) { }
                        @Override public void onStartDiscoveryFailed(String serviceType, int err) { }
                        @Override public void onStopDiscoveryFailed(String serviceType, int err) { }
                    };
                    session.nsdListener = dl;
                    try {
                        nsd.discoverServices("_miratv._tcp.", NsdManager.PROTOCOL_DNS_SD, dl);
                    } catch (Exception ignored) { }
                }

                // Resolve mDNS discoveries sequentially on a helper thread so multiple TVs never collide
                Thread resolver = new Thread(new Runnable() {
                    @Override public void run() {
                        while (!session.isStopped() && nsd != null) {
                            try {
                                NsdServiceInfo info = queue.poll(300, TimeUnit.MILLISECONDS);
                                if (info == null) continue;
                                final CountDownLatch one = new CountDownLatch(1);
                                nsd.resolveService(info, new NsdManager.ResolveListener() {
                                    @Override public void onResolveFailed(NsdServiceInfo si, int err) { one.countDown(); }
                                    @Override public void onServiceResolved(NsdServiceInfo si) {
                                        InetAddress host = si.getHost();
                                        if (host instanceof Inet4Address && !session.isStopped()) {
                                            String ip = host.getHostAddress();
                                            String name = friendlyNameFromNsd(si);
                                            String prev = seen.put(ip, name);
                                            if (prev == null || !prev.equals(name)) {
                                                listener.onDeviceFound(new Device(name, ip));
                                            }
                                        }
                                        one.countDown();
                                    }
                                });
                                one.await(1500, TimeUnit.MILLISECONDS);
                            } catch (InterruptedException e) {
                                break;
                            } catch (Exception ignored) { }
                        }
                    }
                }, "nsd-resolve");
                resolver.setDaemon(true);
                resolver.start();

                // Parallel /24 TCP 7250 fallback probe
                String localIp = localLanIpv4();
                if (localIp != null && !session.isStopped()) {
                    int dot = localIp.lastIndexOf('.');
                    if (dot > 0) {
                        final String prefix = localIp.substring(0, dot + 1);
                        ExecutorService pool = Executors.newFixedThreadPool(48);
                        session.probePool = pool;
                        for (int i = 2; i < 255; i++) {
                            final String candidate = prefix + i;
                            if (candidate.equals(localIp)) continue;
                            pool.execute(new Runnable() {
                                @Override public void run() {
                                    if (session.isStopped() || seen.containsKey(candidate)) return;
                                    if (isPortOpen(candidate, 350) && !session.isStopped()) {
                                        if (seen.putIfAbsent(candidate, "MiraTV") == null) {
                                            listener.onDeviceFound(new Device("MiraTV", candidate));
                                        }
                                    }
                                }
                            });
                        }
                        pool.shutdown();
                        try { pool.awaitTermination(2400, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) { }
                    }
                } else {
                    try { Thread.sleep(2000); } catch (InterruptedException ignored) { }
                }

                session.stop();
                resolver.interrupt();
                listener.onScanFinished();
            }
        }, "tv-nearby");
        session.worker = t;
        t.start();
        return session;
    }

    static String friendlyNameFromNsd(NsdServiceInfo si) {
        if (si != null) {
            Map<String, byte[]> attrs = si.getAttributes();
            if (attrs != null) {
                byte[] fn = attrs.get("fn");
                if (fn != null && fn.length > 0) {
                    String s = new String(fn, StandardCharsets.UTF_8).trim();
                    if (!s.isEmpty()) return s;
                }
            }
            return cleanServiceName(si.getServiceName());
        }
        return "MiraTV";
    }

    static String cleanServiceName(String serviceName) {
        if (serviceName == null) return "MiraTV";
        String s = serviceName.trim();
        if (s.startsWith("MiraTV-")) s = s.substring(7).trim();
        return s.isEmpty() ? "MiraTV" : s;
    }

    private static String discoverViaNsd(Context ctx, long timeoutMs) {
        final NsdManager nsd = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
        if (nsd == null) return null;
        final AtomicReference<String> found = new AtomicReference<String>();
        final AtomicBoolean resolving = new AtomicBoolean(false);
        final CountDownLatch latch = new CountDownLatch(1);
        final NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
            @Override public void onDiscoveryStarted(String regType) { }
            @Override public void onServiceFound(NsdServiceInfo info) {
                if (found.get() != null || !resolving.compareAndSet(false, true)) return;
                nsd.resolveService(info, new NsdManager.ResolveListener() {
                    @Override public void onResolveFailed(NsdServiceInfo si, int err) { resolving.set(false); }
                    @Override public void onServiceResolved(NsdServiceInfo si) {
                        InetAddress host = si.getHost();
                        if (host instanceof Inet4Address) {
                            found.compareAndSet(null, host.getHostAddress());
                            latch.countDown();
                        } else {
                            resolving.set(false);
                        }
                    }
                });
            }
            @Override public void onServiceLost(NsdServiceInfo info) { }
            @Override public void onDiscoveryStopped(String serviceType) { }
            @Override public void onStartDiscoveryFailed(String serviceType, int err) { latch.countDown(); }
            @Override public void onStopDiscoveryFailed(String serviceType, int err) { }
        };
        try {
            nsd.discoverServices("_miratv._tcp.", NsdManager.PROTOCOL_DNS_SD, listener);
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
        } finally {
            try { nsd.stopServiceDiscovery(listener); } catch (Exception ignored) { }
        }
        return found.get();
    }

    private static String probeSubnet() {
        String localIp = localLanIpv4();
        if (localIp == null) return null;
        int dot = localIp.lastIndexOf('.');
        if (dot < 0) return null;
        final String prefix = localIp.substring(0, dot + 1);
        final AtomicReference<String> found = new AtomicReference<String>();
        ExecutorService pool = Executors.newFixedThreadPool(48);
        for (int i = 2; i < 255; i++) {
            final String candidate = prefix + i;
            if (candidate.equals(localIp)) continue;
            pool.execute(new Runnable() {
                @Override public void run() {
                    if (found.get() == null && isPortOpen(candidate, 350)) {
                        found.compareAndSet(null, candidate);
                    }
                }
            });
        }
        pool.shutdown();
        try { pool.awaitTermination(2500, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) { }
        return found.get();
    }

    static boolean isPortOpen(String ip, int timeoutMs) {
        Socket s = null;
        try {
            s = new Socket();
            s.connect(new InetSocketAddress(ip, MICE_PORT), timeoutMs);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (s != null) try { s.close(); } catch (Exception ignored) { }
        }
    }

    private static String localLanIpv4() {
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (!(addr instanceof Inet4Address)) continue;
                    byte[] b = addr.getAddress();
                    if ((b[0] & 0xFF) == 169 && (b[1] & 0xFF) == 254) continue;
                    return addr.getHostAddress();
                }
            }
        } catch (Exception ignored) { }
        return null;
    }
}
