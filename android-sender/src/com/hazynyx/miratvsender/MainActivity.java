package com.hazynyx.miratvsender;

import android.Manifest;
import android.app.Activity;
import android.app.StatusBarManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Native minimal UI for MiraTV Cast (Android Sender).
 */
public final class MainActivity extends Activity {
    private static final int REQ_CAST = 101;
    private static final int REQ_PERMS = 102;

    private static final int BG = 0xFF0E1117;
    private static final int CARD = 0xFF181D27;
    private static final int ACCENT = 0xFF60A5FA;
    private static final int OK_GREEN = 0xFF4ADE80;
    private static final int AMBER = 0xFFFBBF24;
    private static final int DANGER = 0xFFF87171;
    private static final int INK = 0xFFF3F4F6;
    private static final int INK_MUTED = 0xFF9CA3AF;

    private TextView statusText;
    private View statusDot;
    private EditText ipField;
    private Button castBtn, qualityBtn, audioBtn, scanBtn;
    private TextView tileHint;

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            refresh();
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setPadding(dp(24), dp(40), dp(24), dp(24));

        // Header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_launcher);
        header.addView(icon, new LinearLayout.LayoutParams(dp(40), dp(40)));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tp.leftMargin = dp(12);
        TextView title = label(22, INK, true);
        title.setText(R.string.app_name);
        TextView sub = label(13, INK_MUTED, false);
        sub.setText(R.string.subtitle);
        titles.addView(title);
        titles.addView(sub);
        header.addView(titles, tp);
        root.addView(header);

        // Status & TV Target Card
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundRect(CARD, dp(16)));
        card.setPadding(dp(18), dp(18), dp(18), dp(18));

        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusDot = new View(this);
        statusRow.addView(statusDot, new LinearLayout.LayoutParams(dp(10), dp(10)));
        statusText = label(16, INK, true);
        LinearLayout.LayoutParams stp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        stp.leftMargin = dp(10);
        statusRow.addView(statusText, stp);
        card.addView(statusRow);

        LinearLayout ipRow = new LinearLayout(this);
        ipRow.setOrientation(LinearLayout.HORIZONTAL);
        ipRow.setGravity(Gravity.CENTER_VERTICAL);
        ipField = new EditText(this);
        ipField.setHint("TV IP (auto-discovered if blank)");
        ipField.setHintTextColor(INK_MUTED);
        ipField.setTextColor(INK);
        ipField.setTextSize(14);
        ipField.setSingleLine(true);
        ipField.setInputType(InputType.TYPE_CLASS_TEXT);
        ipField.setBackground(roundRect(0xFF10141C, dp(10)));
        ipField.setPadding(dp(12), dp(10), dp(12), dp(10));
        ipField.setText(CastState.savedIp(this));
        ipRow.addView(ipField, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        scanBtn = pillButton(0xFF252D3D, INK);
        scanBtn.setText(R.string.btn_find);
        scanBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { scanTv(); }
        });
        LinearLayout.LayoutParams sbp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sbp.leftMargin = dp(8);
        ipRow.addView(scanBtn, sbp);
        card.addView(ipRow, topMargin(14));

        // Quality & Audio toggles
        LinearLayout opts = new LinearLayout(this);
        opts.setOrientation(LinearLayout.HORIZONTAL);
        qualityBtn = pillButton(0xFF252D3D, INK);
        qualityBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                CastState.set1080p(MainActivity.this, !CastState.is1080p(MainActivity.this));
                refresh();
            }
        });
        audioBtn = pillButton(0xFF252D3D, INK);
        audioBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean next = !CastState.isAudioEnabled(MainActivity.this);
                CastState.setAudioEnabled(MainActivity.this, next);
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

        root.addView(card, topMargin(20));

        // Primary Cast Button
        castBtn = pillButton(ACCENT, 0xFF0B1120);
        castBtn.setTextSize(17);
        castBtn.setPadding(dp(20), dp(14), dp(20), dp(14));
        castBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onCastClick(); }
        });
        root.addView(castBtn, topMargin(20));

        // Quick Settings Tile helper
        if (Build.VERSION.SDK_INT >= 33) {
            Button addTileBtn = pillButton(CARD, ACCENT);
            addTileBtn.setText(R.string.btn_add_tile);
            addTileBtn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { requestAddTile(); }
            });
            root.addView(addTileBtn, topMargin(14));
        }

        tileHint = label(13, INK_MUTED, false);
        tileHint.setText(R.string.tile_hint);
        tileHint.setGravity(Gravity.CENTER);
        root.addView(tileHint, topMargin(14));

        setContentView(root);
        ensurePermissions();
        if (CastState.savedIp(this).isEmpty()) scanTv();
        refresh();
    }

    @Override protected void onResume() {
        super.onResume();
        IntentFilter f = new IntentFilter(CastState.ACTION_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stateReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(stateReceiver, f);
        }
        refresh();
    }

    @Override protected void onPause() {
        unregisterReceiver(stateReceiver);
        String typed = ipField.getText().toString().trim();
        if (!typed.isEmpty()) CastState.saveIp(this, typed);
        super.onPause();
    }

    private void onCastClick() {
        int st = CastState.getState();
        if (st == CastState.CASTING || st == CastState.CONNECTING) {
            CastService.stopCasting(this);
            return;
        }
        String typed = ipField.getText().toString().trim();
        CastState.saveIp(this, typed);
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mpm != null) {
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAST);
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_CAST && resultCode == RESULT_OK && data != null) {
            CastService.startCasting(this, resultCode, data);
        }
    }

    private void scanTv() {
        scanBtn.setEnabled(false);
        scanBtn.setText("…");
        new Thread(new Runnable() {
            @Override public void run() {
                final String found = TvDiscovery.findTvIp(MainActivity.this, null);
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        scanBtn.setEnabled(true);
                        scanBtn.setText(R.string.btn_find);
                        if (found != null) {
                            CastState.saveIp(MainActivity.this, found);
                            ipField.setText(found);
                        }
                        refresh();
                    }
                });
            }
        }, "tv-scan").start();
    }

    private void requestAddTile() {
        if (Build.VERSION.SDK_INT < 33) return;
        StatusBarManager sbm = getSystemService(StatusBarManager.class);
        if (sbm == null) return;
        sbm.requestAddTileService(
                new ComponentName(this, MiraTileService.class),
                getString(R.string.tile_label),
                Icon.createWithResource(this, R.drawable.ic_cast_tile),
                getMainExecutor(),
                new java.util.function.Consumer<Integer>() {
                    @Override public void accept(Integer result) {
                        if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED
                                || result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) {
                            tileHint.setText("Quick Settings tile added — swipe down from the top to cast anytime.");
                        }
                    }
                });
    }

    private void ensurePermissions() {
        java.util.List<String> req = new java.util.ArrayList<String>();
        if (CastState.isAudioEnabled(this)
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            req.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            req.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!req.isEmpty()) {
            requestPermissions(req.toArray(new String[0]), REQ_PERMS);
        }
    }

    private void refresh() {
        int st = CastState.getState();
        String ip = CastState.getTargetIp();
        int dotColor = INK_MUTED;
        if (st == CastState.CASTING) {
            statusText.setText(getString(R.string.status_casting, ip));
            dotColor = OK_GREEN;
        } else if (st == CastState.CONNECTING) {
            statusText.setText(getString(R.string.status_connecting, ip.isEmpty() ? "TV" : ip));
            dotColor = AMBER;
        } else if (st == CastState.ERROR) {
            statusText.setText(getString(R.string.status_error, CastState.getErrorText()));
            dotColor = DANGER;
        } else {
            statusText.setText(R.string.status_idle);
        }
        statusDot.setBackground(roundRect(dotColor, dp(5)));

        boolean active = st == CastState.CASTING || st == CastState.CONNECTING;
        castBtn.setText(active ? R.string.btn_stop : R.string.btn_cast);
        castBtn.setBackground(roundRect(active ? DANGER : ACCENT, dp(14)));
        qualityBtn.setText(CastState.is1080p(this) ? "1080p 60fps" : "720p 60fps");
        audioBtn.setText(CastState.isAudioEnabled(this) ? "Audio: On" : "Audio: Off");
    }

    private TextView label(int sp, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setTextSize(sp);
        tv.setTextColor(color);
        tv.setTypeface(Typeface.create("sans-serif", bold ? Typeface.BOLD : Typeface.NORMAL));
        return tv;
    }

    private Button pillButton(int bgColor, int fgColor) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setTextColor(fgColor);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setBackground(roundRect(bgColor, dp(12)));
        b.setStateListAnimator(null);
        b.setPadding(dp(16), dp(10), dp(16), dp(10));
        return b;
    }

    private GradientDrawable roundRect(int color, int radiusPx) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radiusPx);
        return g;
    }

    private LinearLayout.LayoutParams topMargin(int dpVal) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(dpVal);
        return lp;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
