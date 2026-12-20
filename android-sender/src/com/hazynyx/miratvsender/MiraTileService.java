package com.hazynyx.miratvsender;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * Quick Settings panel tile ("MiraTV") for one-tap screen casting from the notification shade.
 */
public final class MiraTileService extends TileService {
    static void requestRefresh(Context ctx) {
        try {
            requestListeningState(ctx, new ComponentName(ctx, MiraTileService.class));
        } catch (Exception ignored) { }
    }

    @Override public void onStartListening() {
        super.onStartListening();
        updateTile();
    }

    @Override public void onClick() {
        super.onClick();
        int st = CastState.getState();
        if (st == CastState.CASTING || st == CastState.CONNECTING) {
            CastService.stopCasting(this);
        } else {
            Intent i = new Intent(this, CastRequestActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (Build.VERSION.SDK_INT >= 34) {
                PendingIntent pi = PendingIntent.getActivity(
                        this, 0, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                startActivityAndCollapse(pi);
            } else {
                startActivityAndCollapse(i);
            }
        }
        updateTile();
    }

    private void updateTile() {
        Tile tile = getQsTile();
        if (tile == null) return;
        int st = CastState.getState();
        String ip = CastState.getTargetIp();
        if (st == CastState.CASTING) {
            tile.setState(Tile.STATE_ACTIVE);
            if (Build.VERSION.SDK_INT >= 29) tile.setSubtitle(ip.isEmpty() ? "Live" : ip);
        } else if (st == CastState.CONNECTING) {
            tile.setState(Tile.STATE_ACTIVE);
            if (Build.VERSION.SDK_INT >= 29) tile.setSubtitle("Connecting…");
        } else {
            tile.setState(Tile.STATE_INACTIVE);
            String saved = CastState.savedIp(this);
            if (Build.VERSION.SDK_INT >= 29) tile.setSubtitle(saved.isEmpty() ? "Tap to cast" : saved);
        }
        tile.updateTile();
    }
}
