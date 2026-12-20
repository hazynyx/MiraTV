package com.hazynyx.miratvsender;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Shared UI controls (status, target TV IP + scan, quality/audio toggles, and primary cast button)
 * reused by both the full MainActivity and the Quick Settings CastRequestActivity overlay.
 */
final class CastControls {
    static final int REQ_CAST = 101;
    static final int REQ_PERMS = 102;

    static final int BG = 0xFF0E1117;
    static final int CARD = 0xFF181D27;
    static final int CARD_INNER = 0xFF10141C;
    static final int PILL_BG = 0xFF252D3D;
    static final int BORDER = 0xFF2B3445;
    static final int ACCENT = 0xFF60A5FA;
    static final int OK_GREEN = 0xFF4ADE80;
    static final int AMBER = 0xFFFBBF24;
    static final int DANGER = 0xFFF87171;
    static final int INK = 0xFFF3F4F6;
    static final int INK_MUTED = 0xFF9CA3AF;

    interface Hooks {
        void onAfterStopClick();
    }

    private final Activity activity;
    private final Hooks hooks;
    private TextView statusText;
    private View statusDot;
    private EditText ipField;
    private Button scanBtn, qualityBtn, audioBtn, castBtn;
    private boolean receiverRegistered;

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            refresh();
        }
    };

    CastControls(Activity activity, Hooks hooks) {
        this.activity = activity;
        this.hooks = hooks;
    }

    /** Builds the status, IP target, and quality/audio card into {@code container}. */
    LinearLayout buildStatusCard(boolean bordered) {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(bordered
                ? roundRectBorder(CARD, BORDER, dp(1), dp(16))
                : roundRect(CARD, dp(16)));
        card.setPadding(dp(18), dp(18), dp(18), dp(18));

        LinearLayout statusRow = new LinearLayout(activity);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusDot = new View(activity);
        statusRow.addView(statusDot, new LinearLayout.LayoutParams(dp(10), dp(10)));
        statusText = label(16, INK, true);
        LinearLayout.LayoutParams stp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        stp.leftMargin = dp(10);
        statusRow.addView(statusText, stp);
        card.addView(statusRow);

        LinearLayout ipRow = new LinearLayout(activity);
        ipRow.setOrientation(LinearLayout.HORIZONTAL);
        ipRow.setGravity(Gravity.CENTER_VERTICAL);
        ipField = new EditText(activity);
        ipField.setHint("TV IP (auto-discovered if blank)");
        ipField.setHintTextColor(INK_MUTED);
        ipField.setTextColor(INK);
        ipField.setTextSize(14);
        ipField.setSingleLine(true);
        ipField.setInputType(InputType.TYPE_CLASS_TEXT);
        ipField.setBackground(roundRect(CARD_INNER, dp(10)));
        ipField.setPadding(dp(12), dp(10), dp(12), dp(10));
        ipField.setText(CastState.savedIp(activity));
        ipRow.addView(ipField, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        scanBtn = pillButton(PILL_BG, INK);
        scanBtn.setText(R.string.btn_find);
        scanBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { scanTv(); }
        });
        LinearLayout.LayoutParams sbp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sbp.leftMargin = dp(8);
        ipRow.addView(scanBtn, sbp);
        card.addView(ipRow, topMargin(14));

        LinearLayout opts = new LinearLayout(activity);
        opts.setOrientation(LinearLayout.HORIZONTAL);
        qualityBtn = pillButton(PILL_BG, INK);
        qualityBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                CastState.set1080p(activity, !CastState.is1080p(activity));
                refresh();
            }
        });
        audioBtn = pillButton(PILL_BG, INK);
        audioBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean next = !CastState.isAudioEnabled(activity);
                CastState.setAudioEnabled(activity, next);
                if (next) ensurePermissions();
                refresh();
            }
        });
        LinearLayout.LayoutParams op1 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        LinearLayout.LayoutParams op2 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        op2.leftMargin = dp(10);
        opts.addView(qualityBtn, op1);
        opts.addView(audioBtn, op2);
        card.addView(opts, topMargin(12));
        return card;
    }

    Button buildPrimaryCastButton() {
        castBtn = pillButton(ACCENT, 0xFF0B1120);
        castBtn.setTextSize(16);
        castBtn.setPadding(dp(20), dp(14), dp(20), dp(14));
        castBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onCastClick(); }
        });
        return castBtn;
    }

    void onResume() {
        IntentFilter f = new IntentFilter(CastState.ACTION_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(stateReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            activity.registerReceiver(stateReceiver, f);
        }
        receiverRegistered = true;
        refresh();
    }

    void onPause() {
        if (receiverRegistered) {
            activity.unregisterReceiver(stateReceiver);
            receiverRegistered = false;
        }
        persistTypedIp();
    }

    void persistTypedIp() {
        if (ipField == null) return;
        String typed = ipField.getText().toString().trim();
        if (!typed.isEmpty()) CastState.saveIp(activity, typed);
    }

    void handleActivityResult(int requestCode, int resultCode, Intent data, boolean finishOnStart) {
        if (requestCode == REQ_CAST && resultCode == Activity.RESULT_OK && data != null) {
            CastService.startCasting(activity, resultCode, data);
            if (finishOnStart) activity.finish();
        }
    }

    boolean ensurePermissions() {
        java.util.List<String> req = new java.util.ArrayList<String>();
        if (CastState.isAudioEnabled(activity)
                && activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            req.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= 33
                && activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            req.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!req.isEmpty()) {
            activity.requestPermissions(req.toArray(new String[0]), REQ_PERMS);
            return false;
        }
        return true;
    }

    void scanIfEmpty() {
        if (CastState.savedIp(activity).isEmpty()) scanTv();
    }

    void scanTv() {
        scanBtn.setEnabled(false);
        scanBtn.setText("…");
        new Thread(new Runnable() {
            @Override public void run() {
                final String found = TvDiscovery.findTvIp(activity, null);
                activity.runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        scanBtn.setEnabled(true);
                        scanBtn.setText(R.string.btn_find);
                        if (found != null) {
                            CastState.saveIp(activity, found);
                            ipField.setText(found);
                        }
                        refresh();
                    }
                });
            }
        }, "tv-scan").start();
    }

    void refresh() {
        int st = CastState.getState();
        String ip = CastState.getTargetIp();
        int dotColor = INK_MUTED;
        if (st == CastState.CASTING) {
            statusText.setText(activity.getString(R.string.status_casting, ip));
            dotColor = OK_GREEN;
        } else if (st == CastState.CONNECTING) {
            statusText.setText(activity.getString(R.string.status_connecting, ip.isEmpty() ? "TV" : ip));
            dotColor = AMBER;
        } else if (st == CastState.ERROR) {
            statusText.setText(activity.getString(R.string.status_error, CastState.getErrorText()));
            dotColor = DANGER;
        } else {
            statusText.setText(R.string.status_idle);
        }
        statusDot.setBackground(roundRect(dotColor, dp(5)));

        boolean active = st == CastState.CASTING || st == CastState.CONNECTING;
        castBtn.setText(active ? R.string.btn_stop : R.string.btn_cast);
        castBtn.setBackground(roundRect(active ? DANGER : ACCENT, dp(14)));
        qualityBtn.setText(CastState.is1080p(activity) ? "1080p 60fps" : "720p 60fps");
        audioBtn.setText(CastState.isAudioEnabled(activity) ? "Audio: On" : "Audio: Off");
    }

    private void onCastClick() {
        int st = CastState.getState();
        if (st == CastState.CASTING || st == CastState.CONNECTING) {
            CastService.stopCasting(activity);
            if (hooks != null) hooks.onAfterStopClick();
            return;
        }
        String typed = ipField.getText().toString().trim();
        CastState.saveIp(activity, typed);
        MediaProjectionManager mpm = (MediaProjectionManager) activity.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mpm != null) {
            activity.startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAST);
        }
    }

    TextView label(int sp, int color, boolean bold) {
        TextView tv = new TextView(activity);
        tv.setTextSize(sp);
        tv.setTextColor(color);
        tv.setTypeface(Typeface.create("sans-serif", bold ? Typeface.BOLD : Typeface.NORMAL));
        return tv;
    }

    Button pillButton(int bgColor, int fgColor) {
        Button b = new Button(activity);
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setTextColor(fgColor);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setBackground(roundRect(bgColor, dp(12)));
        b.setStateListAnimator(null);
        b.setPadding(dp(16), dp(10), dp(16), dp(10));
        return b;
    }

    GradientDrawable roundRect(int color, int radiusPx) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radiusPx);
        return g;
    }

    GradientDrawable roundRectBorder(int color, int strokeColor, int strokePx, int radiusPx) {
        GradientDrawable g = roundRect(color, radiusPx);
        g.setStroke(strokePx, strokeColor);
        return g;
    }

    LinearLayout.LayoutParams topMargin(int dpVal) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(dpVal);
        return lp;
    }

    int dp(int v) {
        return Math.round(v * activity.getResources().getDisplayMetrics().density);
    }
}
