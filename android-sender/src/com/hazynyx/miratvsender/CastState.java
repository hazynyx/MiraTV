package com.hazynyx.miratvsender;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Shared runtime state and lightweight preferences for MiraTV Cast.
 */
final class CastState {
    static final String ACTION_STATE_CHANGED = "com.hazynyx.miratvsender.STATE_CHANGED";

    static final int IDLE = 0;
    static final int CONNECTING = 1;
    static final int CASTING = 2;
    static final int ERROR = 3;

    private static volatile int state = IDLE;
    private static volatile String targetIp = "";
    private static volatile String errorText = "";

    private CastState() { }

    static int getState() { return state; }
    static String getTargetIp() { return targetIp; }
    static String getErrorText() { return errorText; }

    static void update(Context ctx, int nextState, String ip, String err) {
        state = nextState;
        if (ip != null) targetIp = ip;
        errorText = err == null ? "" : err;
        if (ctx != null) {
            ctx.sendBroadcast(new android.content.Intent(ACTION_STATE_CHANGED).setPackage(ctx.getPackageName()));
            MiraTileService.requestRefresh(ctx);
        }
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("miratv_sender", Context.MODE_PRIVATE);
    }

    static String savedIp(Context ctx) { return prefs(ctx).getString("tv_ip", ""); }
    static void saveIp(Context ctx, String ip) { prefs(ctx).edit().putString("tv_ip", ip == null ? "" : ip.trim()).apply(); }

    static String savedName(Context ctx) { return prefs(ctx).getString("tv_name", ""); }
    static void saveName(Context ctx, String name) { prefs(ctx).edit().putString("tv_name", name == null ? "" : name.trim()).apply(); }

    static boolean is1080p(Context ctx) { return prefs(ctx).getBoolean("hd_1080p", true); }
    static void set1080p(Context ctx, boolean v) { prefs(ctx).edit().putBoolean("hd_1080p", v).apply(); }

    static boolean isAudioEnabled(Context ctx) { return prefs(ctx).getBoolean("audio", true); }
    static void setAudioEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean("audio", v).apply(); }
}
