package com.hazynyx.miratvsender;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import java.net.DatagramSocket;
import java.net.InetAddress;

/**
 * Foreground MediaProjection service managing TV discovery, RTSP WFD session, and streaming.
 */
public final class CastService extends Service {
    private static final String TAG = "MiraTVCastService";
    private static final String CHANNEL_ID = "miratv_cast";
    private static final int NOTIF_ID = 7236;

    static final String ACTION_START = "com.hazynyx.miratvsender.START";
    static final String ACTION_STOP = "com.hazynyx.miratvsender.STOP";
    static final String EXTRA_RESULT_CODE = "result_code";
    static final String EXTRA_RESULT_DATA = "result_data";

    private volatile boolean running;
    private MediaProjection projection;
    private RtspSourceClient rtsp;
    private ScreenStreamer streamer;
    private DatagramSocket udpSocket;
    private WifiManager.WifiLock wifiLock;
    private PowerManager.WakeLock wakeLock;
    private Thread worker;

    static void startCasting(Context ctx, int resultCode, Intent data) {
        Intent i = new Intent(ctx, CastService.class).setAction(ACTION_START);
        i.putExtra(EXTRA_RESULT_CODE, resultCode);
        i.putExtra(EXTRA_RESULT_DATA, data);
        ctx.startForegroundService(i);
    }

    static void stopCasting(Context ctx) {
        Intent i = new Intent(ctx, CastService.class).setAction(ACTION_STOP);
        ctx.startService(i);
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            shutdown();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(intent.getAction())) {
            final int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED);
            final Intent data = intent.getParcelableExtra(EXTRA_RESULT_DATA);
            if (resultCode != Activity.RESULT_OK || data == null) {
                stopSelf();
                return START_NOT_STICKY;
            }
            shutdownSessionOnly();
            ensureNotificationChannel();
            Notification notif = buildNotification(getString(R.string.status_discovering));
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                startForeground(NOTIF_ID, notif);
            }
            acquireLocks();
            running = true;
            worker = new Thread(new Runnable() {
                @Override public void run() { runSession(resultCode, data); }
            }, "cast-session");
            worker.start();
        }
        return START_NOT_STICKY;
    }

    private void runSession(int resultCode, Intent data) {
        try {
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            if (mpm == null) throw new IllegalStateException("MediaProjectionManager unavailable");
            projection = mpm.getMediaProjection(resultCode, data);
            if (projection == null) throw new IllegalStateException("MediaProjection denied");
            projection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() {
                    if (running) {
                        shutdown();
                        stopSelf();
                    }
                }
            }, new Handler(Looper.getMainLooper()));

            CastState.update(this, CastState.CONNECTING, "", null);
            String tvIp = TvDiscovery.findTvIp(this, CastState.savedIp(this));
            if (!running) return;
            if (tvIp == null) {
                CastState.update(this, CastState.ERROR, "", "MiraTV not found on Wi-Fi");
                shutdown();
                stopSelf();
                return;
            }
            CastState.saveIp(this, tvIp);
            CastState.update(this, CastState.CONNECTING, tvIp, null);
            updateNotification(getString(R.string.status_connecting, tvIp));

            rtsp = RtspSourceClient.connect(tvIp, 5000);
            int rtpPort = rtsp.negotiate();
            if (!running) return;

            udpSocket = new DatagramSocket();
            boolean wantAudio = CastState.isAudioEnabled(this)
                    && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
            TsMuxer muxer = TsMuxer.udp(udpSocket, InetAddress.getByName(tvIp), rtpPort, wantAudio);

            streamer = new ScreenStreamer(this, projection, muxer, CastState.is1080p(this), wantAudio);
            streamer.start();

            rtsp.startControlLoop(new RtspSourceClient.Callbacks() {
                @Override public void onKeyframeRequested() {
                    if (streamer != null) streamer.requestKeyframe();
                }
                @Override public void onRemoteTeardown() {
                    if (running) {
                        shutdown();
                        stopSelf();
                    }
                }
            });

            CastState.update(this, CastState.CASTING, tvIp, null);
            updateNotification(getString(R.string.notif_text, tvIp));
        } catch (Exception e) {
            Log.e(TAG, "Cast failed", e);
            if (running) {
                CastState.update(this, CastState.ERROR, CastState.getTargetIp(), e.getMessage());
                shutdown();
                stopSelf();
            }
        }
    }

    private void shutdownSessionOnly() {
        running = false;
        if (streamer != null) { streamer.stop(); streamer = null; }
        if (rtsp != null) { rtsp.close(); rtsp = null; }
        if (udpSocket != null) { udpSocket.close(); udpSocket = null; }
        if (projection != null) {
            try { projection.stop(); } catch (Exception ignored) { }
            projection = null;
        }
    }

    private void shutdown() {
        shutdownSessionOnly();
        releaseLocks();
        stopForeground(true);
        if (CastState.getState() != CastState.ERROR) {
            CastState.update(this, CastState.IDLE, null, null);
        }
    }

    @Override public void onDestroy() {
        shutdown();
        super.onDestroy();
    }

    private void acquireLocks() {
        WifiManager wm = getApplicationContext().getSystemService(WifiManager.class);
        if (wm != null && wifiLock == null) {
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, TAG);
            wifiLock.setReferenceCounted(false);
            wifiLock.acquire();
        }
        PowerManager pm = getSystemService(PowerManager.class);
        if (pm != null && wakeLock == null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG + ":cast");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        }
    }

    private void releaseLocks() {
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
    }

    private void ensureNotificationChannel() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    private void updateNotification(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.notify(NOTIF_ID, buildNotification(text));
    }

    private Notification buildNotification(String text) {
        PendingIntent openApp = PendingIntent.getActivity(
                this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stopIntent = PendingIntent.getService(
                this, 1, new Intent(this, CastService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_cast_tile)
                .setContentTitle(getString(R.string.notif_title))
                .setContentText(text)
                .setContentIntent(openApp)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, getString(R.string.notif_stop), stopIntent).build())
                .build();
    }
}
