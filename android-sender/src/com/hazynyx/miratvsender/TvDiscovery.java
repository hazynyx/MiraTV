package com.hazynyx.miratvsender;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Discovers MiraTV on the local Wi-Fi LAN via:
 * 1) Cached IP check on port 7250 (instant),
 * 2) NsdManager _miratv._tcp mDNS discovery,
 * 3) Parallel /24 TCP port 7250 probe fallback.
 */
final class TvDiscovery {
    private static final int MICE_PORT = 7250;

    private TvDiscovery() { }

    static String findTvIp(Context ctx, String preferredIp) {
        if (preferredIp != null && !preferredIp.trim().isEmpty() && isPortOpen(preferredIp.trim(), 400)) {
            return preferredIp.trim();
        }
        String mdns = discoverViaNsd(ctx, 2000);
        if (mdns != null) return mdns;
        return probeSubnet();
    }

    private static String discoverViaNsd(Context ctx, long timeoutMs) {
        final NsdManager nsd = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
        if (nsd == null) return null;
        final AtomicReference<String> found = new AtomicReference<String>();
        final CountDownLatch latch = new CountDownLatch(1);
        final NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
            @Override public void onDiscoveryStarted(String regType) { }
            @Override public void onServiceFound(NsdServiceInfo info) {
                if (found.get() != null) return;
                nsd.resolveService(info, new NsdManager.ResolveListener() {
                    @Override public void onResolveFailed(NsdServiceInfo si, int err) { }
                    @Override public void onServiceResolved(NsdServiceInfo si) {
                        InetAddress host = si.getHost();
                        if (host instanceof Inet4Address) {
                            found.compareAndSet(null, host.getHostAddress());
                            latch.countDown();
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
