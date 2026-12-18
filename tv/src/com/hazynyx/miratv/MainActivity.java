package com.hazynyx.miratv;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pInfo;
import android.net.wifi.p2p.WifiP2pManager;
import android.net.wifi.p2p.WifiP2pWfdInfo;
import android.os.Bundle;
import android.os.Handler;
import android.util.Log;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * MiraTV Miracast Receiver for Android TV:
 * 1) Wi-Fi Direct Sink (Samsung DeX, Smart View, Android Miracast, plus opportunistic WFD IE).
 * 2) LAN Miracast MS-MICE Sink (TCP 7250 + mDNS + WFD RTSP 7236) for Windows 11 MiraTV-Sender
 *    over Ethernet or Wi-Fi without Chrome or root.
 */
public class MainActivity extends Activity {
    private static final String TAG = "MiraTV";
    private static final int REQ_LOCATION = 1;
    private static final int RTSP_PORT = 7236;

    static final int INK = 0xFFFFFFFF;
    static final int INK_SOFT = 0xB3FFFFFF;
    static final int INK_FAINT = 0x66FFFFFF;
    static final int OK_GREEN = 0xFF6BDB8B;
    static final int BUSY_AMBER = 0xFFFFC069;

    private WifiP2pManager p2p;
    private WifiP2pManager.Channel channel;
    private boolean wanted = true;
    private volatile boolean sinkBusy;
    private volatile boolean connecting;
    private String deviceName = "";
    private String lanIp = "";
    private String connectedPeerName = "";

    private MiceServer miceServer;
    private volatile java.net.ServerSocket directRtspServer;
    private NsdManager nsdManager;
    private NsdManager.RegistrationListener miratvNsdListener;
    private NsdManager.RegistrationListener miceNsdListener;
    private volatile RtspSink activeSink;

    private TextView statusText, nameText, fiveText;
    private Button fiveButton;
    private View statusDot;
    private Button button;
    private TextureView surfaceView;
    private volatile Surface surface;
    private View ui;
    private final Handler handler = new Handler();
    private WifiManager.WifiLock wifiLock;
    private WifiManager.MulticastLock multicastLock;

    private final Runnable rediscover = new Runnable() {
        @Override public void run() { if (wanted && !sinkBusy) startP2p(); }
    };

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(a)) {
                onGroup();
            } else if (WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION.equals(a)) {
                WifiP2pDevice d = i.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE);
                if (d != null) deviceName = d.deviceName;
            }
            refresh();
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        p2p = (WifiP2pManager) getSystemService(Context.WIFI_P2P_SERVICE);
        nsdManager = (NsdManager) getSystemService(Context.NSD_SERVICE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setPadding(dp(64), dp(28), dp(64), dp(28));
        root.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[] { 0xFF0B0D1A, 0xFF1B1840 }));

        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.app_icon);
        mark.setClipToOutline(true);
        mark.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override public void getOutline(View v, android.graphics.Outline o) {
                o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(16));
            }
        });
        root.addView(mark, new LinearLayout.LayoutParams(dp(64), dp(64)));

        TextView title = text(34, INK, "sans-serif-light");
        title.setText(R.string.app_name);
        root.addView(title, margin(12));

        TextView subtitle = text(16, INK_SOFT, "sans-serif");
        subtitle.setText(R.string.subtitle);
        root.addView(subtitle, margin(4));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(dp(32), dp(18), dp(32), dp(18));
        card.setBackground(rounded(0x1AFFFFFF, dp(24), 0));

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        statusDot = new View(this);
        row.addView(statusDot, new LinearLayout.LayoutParams(dp(12), dp(12)));
        statusText = text(22, INK, "sans-serif-medium");
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sp.leftMargin = dp(14);
        row.addView(statusText, sp);
        card.addView(row);

        nameText = text(15, INK_SOFT, "sans-serif");
        card.addView(nameText, margin(6));

        TextView steps = text(14, INK_FAINT, "sans-serif");
        steps.setText(R.string.steps);
        steps.setMaxWidth(dp(560));
        card.addView(steps, margin(10));
        fiveText = text(14, BUSY_AMBER, "sans-serif-medium");
        card.addView(fiveText, margin(8));

        root.addView(card, margin(18));

        button = pill();
        button.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggle(); }
        });
        fiveButton = pill();
        fiveButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showFiveGuide(); }
        });
        Button helpButton = pill();
        helpButton.setText(R.string.btn_help);
        helpButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                showGuide(Guide.help(MainActivity.this, new Runnable() {
                    @Override public void run() { closeGuide(); }
                }));
            }
        });
        LinearLayout buttons = new LinearLayout(this);
        buttons.setGravity(Gravity.CENTER);
        buttons.addView(button);
        LinearLayout.LayoutParams fp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        fp.leftMargin = dp(16);
        buttons.addView(fiveButton, fp);
        buttons.addView(helpButton, fp);
        root.addView(buttons, margin(16));

        TextView back = text(12, INK_FAINT, "sans-serif");
        back.setText(R.string.back_hint);
        root.addView(back, margin(10));

        surfaceView = new TextureView(this);
        surfaceView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) { surface = new Surface(st); }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) { }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) { surface = null; return true; }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture st) { }
        });
        ui = root;
        FrameLayout frame = new FrameLayout(this);
        guideHost = frame;
        frame.addView(surfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        frame.addView(root, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(frame);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        button.requestFocus();

        disarmFiveGhz();
        refresh();
    }

    @Override protected void onResume() {
        super.onResume();
        IntentFilter f = new IntentFilter();
        f.addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION);
        f.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        registerReceiver(receiver, f);

        WifiManager wm = getApplicationContext().getSystemService(WifiManager.class);
        if (wm != null) {
            if (wifiLock == null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, TAG);
                wifiLock.setReferenceCounted(false);
            }
            wifiLock.acquire();
            if (multicastLock == null) {
                multicastLock = wm.createMulticastLock(TAG + "_mdns");
                multicastLock.setReferenceCounted(false);
            }
            multicastLock.acquire();
        }
        resumed = true;
        String ip = MiceServer.localLanIpv4();
        lanIp = ip == null ? "" : ip;
        if (wanted && wifiPrepared) {
            startLanMice();
            startP2p();
        }
        refresh();
    }

    @Override protected void onStop() {
        if (!preparing) disarmFiveGhz();
        super.onStop();
    }

    @Override protected void onPause() {
        resumed = false;
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        unregisterReceiver(receiver);
        handler.removeCallbacks(rediscover);
        stopSession();
        stopLanMice();
        releaseP2p();
        super.onPause();
    }

    // ---- LAN MS-MICE Sink ----

    private void startLanMice() {
        String ip = MiceServer.localLanIpv4();
        lanIp = ip == null ? "" : ip;
        if (miceServer == null) {
            miceServer = new MiceServer(new MiceServer.Listener() {
                @Override public void onSourceReady(final InetAddress sourceAddress, final MiceServer.SourceReadyInfo info) {
                    note("MS-MICE SOURCE_READY from " + sourceAddress.getHostAddress()
                            + " (" + info.friendlyName + ") rtspPort=" + info.rtspPort);
                    if (!wanted) return;
                    if (sinkBusy) {
                        stopSession();
                    }
                    sinkBusy = true;
                    connecting = true;
                    connectedPeerName = info.friendlyName == null ? "" : info.friendlyName;
                    refresh();
                    new Thread(new Runnable() {
                        @Override public void run() {
                            try {
                                runLanRtspSession(sourceAddress, info.rtspPort);
                            } finally {
                                sinkBusy = false;
                                connecting = false;
                                connectedPeerName = "";
                                refresh();
                            }
                        }
                    }, "lan-rtsp").start();
                }

                @Override public void onStopProjection(InetAddress sourceAddress) {
                    note("MS-MICE STOP_PROJECTION from " + sourceAddress.getHostAddress());
                    stopSession();
                }

                @Override public void onLog(String message) {
                    note(message);
                }
            });
            try {
                miceServer.start();
                startDirectRtspListener();
                registerMdns();
            } catch (IOException e) {
                note("MS-MICE start failed: " + e.getMessage());
            }
        }
    }

    private void startDirectRtspListener() {
        if (directRtspServer != null) return;
        try {
            final java.net.ServerSocket srv = new java.net.ServerSocket();
            srv.setReuseAddress(true);
            srv.bind(new InetSocketAddress(RTSP_PORT));
            directRtspServer = srv;
            new Thread(new Runnable() {
                @Override public void run() {
                    note("Direct WFD RTSP listening on TCP " + RTSP_PORT);
                    while (wanted && !srv.isClosed()) {
                        try {
                            final Socket client = srv.accept();
                            if (!MiceServer.isLocalLanAddress(client.getInetAddress())) {
                                try { client.close(); } catch (IOException ignored) { }
                                continue;
                            }
                            if (sinkBusy) stopSession();
                            sinkBusy = true;
                            connecting = true;
                            refresh();
                            new Thread(new Runnable() {
                                @Override public void run() {
                                    try {
                                        runRtspOnSocket(client);
                                    } finally {
                                        sinkBusy = false;
                                        connecting = false;
                                        connectedPeerName = "";
                                        refresh();
                                    }
                                }
                            }, "direct-rtsp").start();
                        } catch (IOException e) {
                            if (wanted && !srv.isClosed()) note("Direct RTSP accept: " + e.getMessage());
                        }
                    }
                }
            }, "direct-rtsp-accept").start();
        } catch (IOException e) {
            note("Direct RTSP listen failed: " + e.getMessage());
        }
    }

    private void stopLanMice() {
        unregisterMdns();
        if (directRtspServer != null) {
            try { directRtspServer.close(); } catch (IOException ignored) { }
            directRtspServer = null;
        }
        if (miceServer != null) {
            miceServer.stop();
            miceServer = null;
        }
    }

    private void registerMdns() {
        if (nsdManager == null) return;
        final String svcName = "MiraTV-" + android.os.Build.MODEL.replaceAll("[^A-Za-z0-9_-]", "");
        NsdServiceInfo miratv = new NsdServiceInfo();
        miratv.setServiceName(svcName);
        miratv.setServiceType("_miratv._tcp.");
        miratv.setPort(MiceServer.MICE_PORT);
        miratv.setAttribute("fn", android.os.Build.MODEL);
        miratv.setAttribute("rtsp", String.valueOf(RTSP_PORT));
        miratvNsdListener = new NsdManager.RegistrationListener() {
            @Override public void onRegistrationFailed(NsdServiceInfo s, int e) { note("mDNS _miratv fail " + e); }
            @Override public void onUnregistrationFailed(NsdServiceInfo s, int e) { }
            @Override public void onServiceRegistered(NsdServiceInfo s) { note("mDNS registered: " + s.getServiceName() + "._miratv._tcp"); }
            @Override public void onServiceUnregistered(NsdServiceInfo s) { }
        };
        try { nsdManager.registerService(miratv, NsdManager.PROTOCOL_DNS_SD, miratvNsdListener); } catch (Exception ignored) { }

        NsdServiceInfo display = new NsdServiceInfo();
        display.setServiceName(svcName);
        display.setServiceType("_display._tcp.");
        display.setPort(MiceServer.MICE_PORT);
        display.setAttribute("container_id", "{" + UUID.nameUUIDFromBytes("MiraTV".getBytes()).toString().toUpperCase() + "}");
        miceNsdListener = new NsdManager.RegistrationListener() {
            @Override public void onRegistrationFailed(NsdServiceInfo s, int e) { }
            @Override public void onUnregistrationFailed(NsdServiceInfo s, int e) { }
            @Override public void onServiceRegistered(NsdServiceInfo s) { note("mDNS registered: " + s.getServiceName() + "._display._tcp"); }
            @Override public void onServiceUnregistered(NsdServiceInfo s) { }
        };
        try { nsdManager.registerService(display, NsdManager.PROTOCOL_DNS_SD, miceNsdListener); } catch (Exception ignored) { }
    }

    private void unregisterMdns() {
        if (nsdManager == null) return;
        if (miratvNsdListener != null) {
            try { nsdManager.unregisterService(miratvNsdListener); } catch (Exception ignored) { }
            miratvNsdListener = null;
        }
        if (miceNsdListener != null) {
            try { nsdManager.unregisterService(miceNsdListener); } catch (Exception ignored) { }
            miceNsdListener = null;
        }
    }

    private void runLanRtspSession(InetAddress sourceAddress, int rtspPort) {
        long deadline = System.currentTimeMillis() + 10000;
        Socket s = null;
        while (s == null && wanted && System.currentTimeMillis() < deadline) {
            try {
                Socket attempt = new Socket();
                attempt.connect(new InetSocketAddress(sourceAddress, rtspPort), 1500);
                s = attempt;
            } catch (IOException e) {
                try { Thread.sleep(250); } catch (InterruptedException ie) { return; }
            }
        }
        if (s == null) {
            note("LAN RTSP source did not answer on " + sourceAddress.getHostAddress() + ":" + rtspPort);
            return;
        }
        runRtspOnSocket(s);
    }

    private void runRtspOnSocket(Socket s) {
        note("connected to RTSP source " + s.getInetAddress().getHostAddress());
        RtspSink.Log logger = new RtspSink.Log() {
            @Override public void note(String m) { MainActivity.this.note(m); }
        };
        for (int w = 0; w < 30 && surface == null; w++) {
            try { Thread.sleep(100); } catch (InterruptedException e) {
                try { s.close(); } catch (IOException ignored) { }
                return;
            }
        }
        TsPlayer player = new TsPlayer(surface, logger, new Runnable() {
            @Override public void run() { setUiVisible(false); }
        });
        RtspSink sink = new RtspSink(s, logger, player);
        activeSink = sink;
        try {
            sink.run();
        } finally {
            activeSink = null;
            player.release();
            setUiVisible(true);
        }
    }

    private void stopSession() {
        RtspSink sink = activeSink;
        if (sink != null) {
            sink.close();
            activeSink = null;
        }
    }

    // ---- Wi-Fi Direct Sink ----

    private void onGroup() {
        if (p2p == null || channel == null || sinkBusy) return;
        try {
            p2p.requestConnectionInfo(channel, new WifiP2pManager.ConnectionInfoListener() {
                @Override public void onConnectionInfoAvailable(final WifiP2pInfo info) {
                    if (!info.groupFormed || sinkBusy) return;
                    sinkBusy = true;
                    refresh();
                    final String go = info.groupOwnerAddress == null ? null : info.groupOwnerAddress.getHostAddress();
                    note("P2P group formed, owner=" + info.isGroupOwner);
                    new Thread(new Runnable() {
                        @Override public void run() {
                            try { connectToP2pSource(info.isGroupOwner, go); }
                            finally {
                                sinkBusy = false;
                                connecting = false;
                                refresh();
                                handler.postDelayed(rediscover, 2000);
                            }
                        }
                    }, "p2p-rtsp").start();
                }
            });
        } catch (SecurityException ignored) { }
    }

    private Socket tryConnect(String host, int timeoutMs) {
        Socket s = null;
        try {
            s = new Socket();
            s.connect(new InetSocketAddress(host, RTSP_PORT), timeoutMs);
            return s;
        } catch (IOException e) {
            if (s != null) try { s.close(); } catch (IOException ignored) { }
            return null;
        }
    }

    private Socket findSource(boolean weAreOwner, String go) {
        if (!weAreOwner && go != null) return tryConnect(go, 1500);
        if (go == null || go.lastIndexOf('.') < 0) return null;
        final String prefix = go.substring(0, go.lastIndexOf('.') + 1);
        final AtomicReference<Socket> found = new AtomicReference<Socket>();
        ExecutorService pool = Executors.newFixedThreadPool(64);
        for (int i = 2; i < 255; i++) {
            final String host = prefix + i;
            pool.execute(new Runnable() {
                @Override public void run() {
                    if (found.get() != null) return;
                    Socket s = tryConnect(host, 1500);
                    if (s == null) return;
                    if (!found.compareAndSet(null, s)) try { s.close(); } catch (IOException ignored) { }
                }
            });
        }
        pool.shutdown();
        try { pool.awaitTermination(8, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        return found.get();
    }

    private boolean waitForClient(long ms) {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end && wanted) {
            final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
            final boolean[] has = new boolean[1];
            try {
                if (channel == null) return false;
                p2p.requestGroupInfo(channel, new WifiP2pManager.GroupInfoListener() {
                    @Override public void onGroupInfoAvailable(android.net.wifi.p2p.WifiP2pGroup g) {
                        has[0] = g != null && g.getClientList() != null && !g.getClientList().isEmpty();
                        done.countDown();
                    }
                });
                done.await(2, TimeUnit.SECONDS);
            } catch (Exception e) { return false; }
            if (has[0]) return true;
            try { Thread.sleep(700); } catch (InterruptedException e) { return false; }
        }
        return false;
    }

    private void connectToP2pSource(boolean weAreOwner, String go) {
        if (weAreOwner && !waitForClient(600000)) {
            note("no peer joined P2P group");
            return;
        }
        connecting = true;
        refresh();
        long end = System.currentTimeMillis() + 28000;
        while (System.currentTimeMillis() < end && wanted) {
            Socket s = findSource(weAreOwner, go);
            if (s != null) {
                runRtspOnSocket(s);
                return;
            }
            try { Thread.sleep(500); } catch (InterruptedException e) { return; }
        }
        note("gave up: P2P peer never opened RTSP 7236");
    }

    private void toggle() {
        if (wanted) {
            wanted = false;
            handler.removeCallbacks(rediscover);
            stopSession();
            stopLanMice();
            releaseP2p();
            disarmFiveGhz();
        } else {
            wanted = true;
            startLanMice();
            startP2p();
        }
        refresh();
    }

    private void startP2p() {
        if (!wifiPrepared || p2p == null || !getPackageManager().hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)) {
            return;
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] { Manifest.permission.ACCESS_FINE_LOCATION }, REQ_LOCATION);
            return;
        }
        if (channel == null) channel = p2p.initialize(this, getMainLooper(), null);
        try {
            p2p.removeGroup(channel, null);
            trySetWfdInfo();
            p2p.requestDeviceInfo(channel, new WifiP2pManager.DeviceInfoListener() {
                @Override public void onDeviceInfoAvailable(WifiP2pDevice d) {
                    if (d != null && d.deviceName != null && !d.deviceName.isEmpty()) {
                        deviceName = d.deviceName;
                        refresh();
                    }
                }
            });
            p2p.discoverPeers(channel, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() {
                    refresh();
                    handler.removeCallbacks(rediscover);
                    handler.postDelayed(rediscover, 60000);
                }
                @Override public void onFailure(int reason) {
                    note("discoverPeers failed reason=" + reason);
                }
            });
        } catch (SecurityException e) {
            note("Wi-Fi Direct permission denied (LAN mode still active)");
        }
    }

    /** Opportunistically advertises WFD Primary Sink IE when granted CONFIGURE_WIFI_DISPLAY. */
    private void trySetWfdInfo() {
        try {
            WifiP2pWfdInfo wfd = new WifiP2pWfdInfo();
            wfd.setEnabled(true);
            wfd.setDeviceType(WifiP2pWfdInfo.DEVICE_TYPE_PRIMARY_SINK);
            wfd.setSessionAvailable(true);
            wfd.setControlPort(RTSP_PORT);
            wfd.setMaxThroughput(50);
            Method m = WifiP2pManager.class.getMethod(
                    "setWfdInfo", WifiP2pManager.Channel.class, WifiP2pWfdInfo.class, WifiP2pManager.ActionListener.class);
            m.invoke(p2p, channel, wfd, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() { note("setWfdInfo enabled (Win+K ready)"); }
                @Override public void onFailure(int r) { note("setWfdInfo failed reason=" + r); }
            });
        } catch (Throwable ignored) {
            // Expected on unrooted stock firmware without CONFIGURE_WIFI_DISPLAY
        }
    }

    private void releaseP2p() {
        if (channel == null) return;
        try {
            p2p.stopPeerDiscovery(channel, null);
            p2p.removeGroup(channel, null);
        } catch (SecurityException ignored) { }
        channel.close();
        channel = null;
    }

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        if (code != REQ_LOCATION) return;
        if (r.length > 0 && r[0] == PackageManager.PERMISSION_GRANTED) {
            if (wanted) startP2p();
            refresh();
        } else {
            Toast.makeText(this, R.string.no_permission, Toast.LENGTH_LONG).show();
            refresh();
        }
    }

    // ---- 5 GHz country helper ----

    private boolean fiveGhzWanted() {
        return getSharedPreferences("miratv", MODE_PRIVATE).getBoolean("fiveGhz", false);
    }

    private FrameLayout guideHost;
    private View guide;

    private void showGuide(View v) {
        closeGuide();
        guide = v;
        guideHost.addView(v, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        ui.setVisibility(View.INVISIBLE);
        Object first = v.getTag();
        if (first instanceof View) ((View) first).requestFocus();
    }

    private void closeGuide() {
        View g = guide;
        guide = null;
        if (g != null && guideHost != null) {
            guideHost.removeView(g);
            ui.setVisibility(View.VISIBLE);
            fiveButton.requestFocus();
        }
    }

    private void showFiveGuide() {
        showGuide(Guide.five(this, fiveGhzWanted(), new Runnable() {
            @Override public void run() {
                toggleFiveGhz();
                closeGuide();
            }
        }, new Runnable() {
            @Override public void run() { closeGuide(); }
        }));
    }

    @Override public void onBackPressed() {
        if (guide != null) {
            closeGuide();
        } else if (activeSink != null) {
            stopSession();
        } else {
            super.onBackPressed();
        }
    }

    private void toggleFiveGhz() {
        boolean on = !fiveGhzWanted();
        getSharedPreferences("miratv", MODE_PRIVATE).edit().putBoolean("fiveGhz", on).apply();
        if (on) {
            handler.removeCallbacks(rediscover);
            releaseP2p();
            wifiPrepared = false;
            if (!preparing) prepareWifi();
        } else {
            disarmFiveGhz();
        }
        refresh();
    }

    private void disarmFiveGhz() {
        SharedPreferences sp = getSharedPreferences("miratv", MODE_PRIVATE);
        if (sp.getBoolean("fiveGhz", false)) sp.edit().putBoolean("fiveGhz", false).apply();
        SelfAdb.deleteKey(new java.io.File(getFilesDir(), "adbkey.pk8"));
        fiveState = 5;
    }

    private volatile boolean wifiPrepared = true, preparing, resumed;
    private volatile int fiveState;

    private void prepareWifi() {
        preparing = true;
        new Thread(new Runnable() {
            @Override public void run() {
                try { prepare5Ghz(); }
                catch (Exception e) { note("5 GHz setup: " + e); }
                finally {
                    wifiPrepared = true;
                    preparing = false;
                    if (!resumed) disarmFiveGhz();
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (wanted && resumed) startP2p();
                            refresh();
                        }
                    });
                }
            }
        }).start();
    }

    private void prepare5Ghz() throws Exception {
        if (!fiveGhzWanted()) { fiveState = 5; refresh(); return; }
        String cc = CountryCode.normalise(getResources().getConfiguration().getLocales().get(0).getCountry());
        if (cc == null) { note("no country in TV language"); return; }
        SelfAdb adb = null;
        try {
            fiveState = 1;
            refresh();
            adb = SelfAdb.connect(new java.io.File(getFilesDir(), "adbkey.pk8"), 45000);
            String now = adb.shell("cmd wifi get-country-code");
            if (now.contains("= " + cc)) { fiveState = 4; note("Wi-Fi country is already " + cc); return; }
            adb.shell("am broadcast -a android.telephony.action.NETWORK_COUNTRY_CHANGED"
                    + " --es android.telephony.extra.NETWORK_COUNTRY " + cc.toLowerCase(java.util.Locale.ROOT)
                    + " --ei android.telephony.extra.SLOT_INDEX 0");
            Thread.sleep(2000);
            adb.shell("cmd wifi set-wifi-enabled disabled");
            Thread.sleep(5000);
            adb.shell("cmd wifi set-wifi-enabled enabled");
            for (int i = 0; i < 20; i++) {
                Thread.sleep(2000);
                if (adb.shell("cmd wifi status").contains("is connected")) break;
            }
            String driver = adb.shell("dumpsys wifi | grep mDriverCountryCode");
            fiveState = driver.contains(cc) ? 4 : 0;
        } catch (java.net.ConnectException e) {
            fiveState = 2;
        } catch (java.net.SocketTimeoutException e) {
            fiveState = 3;
        } finally {
            if (adb != null) adb.close();
        }
    }

    // ---- UI helpers ----

    private void refresh() {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (statusText == null) return;
                int text, color;
                if (!wanted) { text = R.string.status_off; color = INK_FAINT; }
                else if (connecting) { text = R.string.status_connecting; color = BUSY_AMBER; }
                else { text = R.string.status_wait; color = OK_GREEN; }
                statusText.setText(text);
                int five = fiveState;
                fiveText.setVisibility(five == 0 ? View.GONE : View.VISIBLE);
                fiveText.setText(five == 1 ? R.string.five_wait : five == 2 ? R.string.five_usb
                        : five == 3 ? R.string.five_allow : five == 5 ? R.string.five_off : R.string.five_ok);
                fiveButton.setText(fiveGhzWanted() ? R.string.btn_5g_on : R.string.btn_5g_off);
                fiveText.setTextColor(five == 4 ? OK_GREEN : five == 5 ? INK_FAINT : BUSY_AMBER);
                statusDot.setBackground(rounded(color, dp(6), 0));
                button.setText(wanted ? R.string.btn_stop : R.string.btn_start);

                String endpoint = lanIp.isEmpty() ? ("port " + MiceServer.MICE_PORT) : (lanIp + ":" + MiceServer.MICE_PORT);
                if (!deviceName.isEmpty()) {
                    nameText.setText(getString(R.string.tv_name, deviceName, endpoint));
                } else {
                    nameText.setText(getString(R.string.tv_name_unknown, endpoint));
                }
            }
        });
    }

    private void setUiVisible(final boolean visible) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (!visible) closeGuide();
                ui.setVisibility(visible ? View.VISIBLE : View.GONE);
            }
        });
    }

    private void note(String s) {
        Log.i(TAG, s);
    }

    Button pill() {
        final Button b = new Button(this);
        b.setTextSize(18);
        b.setAllCaps(false);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setPadding(dp(36), dp(4), dp(36), dp(4));
        b.setStateListAnimator(null);
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[] { android.R.attr.state_focused }, rounded(0xFFFFFFFF, dp(40), 0));
        bg.addState(new int[0], rounded(0x33FFFFFF, dp(40), 0));
        b.setBackground(bg);
        b.setTextColor(INK);
        b.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override public void onFocusChange(View v, boolean focused) {
                b.setTextColor(focused ? 0xFF14142B : INK);
            }
        });
        return b;
    }

    static GradientDrawable rounded(int color, int radius, int strokeColor) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radius);
        if (strokeColor != 0) g.setStroke(2, strokeColor);
        return g;
    }

    TextView text(int sp, int color, String family) {
        TextView t = new TextView(this);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        t.setTypeface(Typeface.create(family, Typeface.NORMAL));
        return t;
    }

    LinearLayout.LayoutParams margin(int topDp, boolean fullWidth) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                fullWidth ? LinearLayout.LayoutParams.MATCH_PARENT : LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(topDp);
        if (!fullWidth) p.gravity = Gravity.CENTER_HORIZONTAL;
        return p;
    }

    private LinearLayout.LayoutParams margin(int topDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(topDp);
        p.gravity = Gravity.CENTER_HORIZONTAL;
        return p;
    }

    int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
