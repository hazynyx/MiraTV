package com.hazynyx.miratvsender;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * Compact Quick Settings overlay showing nearby MiraTV receivers.
 * Tapping a device opens Android's system screen-cast consent overlay and starts casting
 * without ever opening the full MainActivity app.
 */
public final class CastRequestActivity extends Activity {
    private static final int REQ_CAST = 100;

    private CastControls ui;
    private TextView subtitleView;
    private LinearLayout activeBox;
    private TextView activeTitle;
    private TextView activeSub;
    private View activeDot;

    private LinearLayout nearbySection;
    private LinearLayout deviceList;
    private LinearLayout manualBox;
    private EditText manualIp;
    private Button qualityBtn, audioBtn, rescanBtn;

    private final List<TvDiscovery.Device> devices = new ArrayList<TvDiscovery.Device>();
    private TvDiscovery.DiscoverySession scanSession;
    private TvDiscovery.Device pendingDevice;
    private boolean scanning;
    private boolean receiverRegistered;

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            refreshUi();
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        overridePendingTransition(0, 0);
        ui = new CastControls(this, null);

        FrameLayout backdrop = new FrameLayout(this);
        backdrop.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });

        int screenW = getResources().getDisplayMetrics().widthPixels;
        int cardW = Math.min(screenW - ui.dp(36), ui.dp(380));

        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackground(ui.roundRectBorder(CastControls.BG, CastControls.BORDER, ui.dp(1), ui.dp(22)));
        sheet.setPadding(ui.dp(18), ui.dp(16), ui.dp(18), ui.dp(18));
        sheet.setClickable(true);

        // Header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_launcher);
        header.addView(icon, new LinearLayout.LayoutParams(ui.dp(28), ui.dp(28)));

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView title = ui.label(17, CastControls.INK, true);
        title.setText("Cast to TV");
        subtitleView = ui.label(12, CastControls.INK_MUTED, false);
        titleCol.addView(title);
        titleCol.addView(subtitleView);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tp.leftMargin = ui.dp(10);
        header.addView(titleCol, tp);

        TextView closeBtn = ui.label(18, CastControls.INK_MUTED, true);
        closeBtn.setText("✕");
        closeBtn.setPadding(ui.dp(10), ui.dp(4), ui.dp(4), ui.dp(4));
        closeBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        header.addView(closeBtn);
        sheet.addView(header);

        // Active casting section (shown when CASTING or CONNECTING)
        activeBox = new LinearLayout(this);
        activeBox.setOrientation(LinearLayout.VERTICAL);
        activeBox.setBackground(ui.roundRect(CastControls.CARD, ui.dp(16)));
        activeBox.setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(16));

        LinearLayout activeRow = new LinearLayout(this);
        activeRow.setGravity(Gravity.CENTER_VERTICAL);
        activeDot = new View(this);
        activeRow.addView(activeDot, new LinearLayout.LayoutParams(ui.dp(10), ui.dp(10)));
        LinearLayout activeInfo = new LinearLayout(this);
        activeInfo.setOrientation(LinearLayout.VERTICAL);
        activeTitle = ui.label(15, CastControls.INK, true);
        activeSub = ui.label(12, CastControls.INK_MUTED, false);
        activeInfo.addView(activeTitle);
        activeInfo.addView(activeSub);
        LinearLayout.LayoutParams aip = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        aip.leftMargin = ui.dp(10);
        activeRow.addView(activeInfo, aip);
        activeBox.addView(activeRow);

        Button stopBtn = ui.pillButton(CastControls.DANGER, 0xFF0B1120);
        stopBtn.setText(R.string.btn_stop);
        stopBtn.setTextSize(15);
        stopBtn.setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12));
        stopBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                CastService.stopCasting(CastRequestActivity.this);
                finish();
            }
        });
        activeBox.addView(stopBtn, ui.topMargin(14));
        sheet.addView(activeBox, ui.topMargin(14));

        // Nearby devices section (shown when idle / error)
        nearbySection = new LinearLayout(this);
        nearbySection.setOrientation(LinearLayout.VERTICAL);

        ScrollView scroll = new ScrollView(this);
        deviceList = new LinearLayout(this);
        deviceList.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(deviceList);
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        nearbySection.addView(scroll, scLp);

        // Optional manual IP fallback (hidden unless user wants it or nothing found)
        manualBox = new LinearLayout(this);
        manualBox.setOrientation(LinearLayout.HORIZONTAL);
        manualBox.setGravity(Gravity.CENTER_VERTICAL);
        manualBox.setVisibility(View.GONE);
        manualIp = new EditText(this);
        manualIp.setHint("TV IP (e.g. 192.168.1.128)");
        manualIp.setHintTextColor(CastControls.INK_MUTED);
        manualIp.setTextColor(CastControls.INK);
        manualIp.setTextSize(14);
        manualIp.setSingleLine(true);
        manualIp.setInputType(InputType.TYPE_CLASS_TEXT);
        manualIp.setBackground(ui.roundRect(CastControls.CARD, ui.dp(10)));
        manualIp.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
        manualIp.setText(CastState.savedIp(this));
        manualBox.addView(manualIp, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button goIpBtn = ui.pillButton(CastControls.ACCENT, 0xFF0B1120);
        goIpBtn.setText("Cast");
        goIpBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String ip = manualIp.getText().toString().trim();
                if (!ip.isEmpty()) selectDeviceAndPrompt(new TvDiscovery.Device("MiraTV", ip));
            }
        });
        LinearLayout.LayoutParams gip = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        gip.leftMargin = ui.dp(8);
        manualBox.addView(goIpBtn, gip);
        nearbySection.addView(manualBox, ui.topMargin(10));

        // Compact options + Rescan footer
        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        qualityBtn = ui.pillButton(CastControls.PILL_BG, CastControls.INK);
        qualityBtn.setTextSize(12);
        qualityBtn.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
        qualityBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                CastState.set1080p(CastRequestActivity.this, !CastState.is1080p(CastRequestActivity.this));
                refreshUi();
            }
        });
        audioBtn = ui.pillButton(CastControls.PILL_BG, CastControls.INK);
        audioBtn.setTextSize(12);
        audioBtn.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
        audioBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean next = !CastState.isAudioEnabled(CastRequestActivity.this);
                CastState.setAudioEnabled(CastRequestActivity.this, next);
                if (next) ui.ensurePermissions();
                refreshUi();
            }
        });
        rescanBtn = ui.pillButton(CastControls.CARD, CastControls.ACCENT);
        rescanBtn.setTextSize(12);
        rescanBtn.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
        rescanBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startNearbyScan(); }
        });
        LinearLayout.LayoutParams fp1 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        LinearLayout.LayoutParams fp2 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        fp2.leftMargin = ui.dp(8);
        LinearLayout.LayoutParams fp3 = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        fp3.leftMargin = ui.dp(8);
        footer.addView(qualityBtn, fp1);
        footer.addView(audioBtn, fp2);
        footer.addView(rescanBtn, fp3);
        nearbySection.addView(footer, ui.topMargin(12));

        sheet.addView(nearbySection, ui.topMargin(14));

        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(cardW, FrameLayout.LayoutParams.WRAP_CONTENT);
        slp.gravity = Gravity.CENTER;
        backdrop.addView(sheet, slp);
        setContentView(backdrop);

        refreshUi();
        int st = CastState.getState();
        if (st != CastState.CASTING && st != CastState.CONNECTING) {
            startNearbyScan();
        }
    }

    @Override protected void onResume() {
        super.onResume();
        IntentFilter f = new IntentFilter(CastState.ACTION_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stateReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(stateReceiver, f);
        }
        receiverRegistered = true;
        refreshUi();
    }

    @Override protected void onPause() {
        if (receiverRegistered) {
            unregisterReceiver(stateReceiver);
            receiverRegistered = false;
        }
        super.onPause();
    }

    @Override protected void onDestroy() {
        stopScan();
        super.onDestroy();
    }

    private void startNearbyScan() {
        stopScan();
        devices.clear();
        scanning = true;
        manualBox.setVisibility(View.GONE);
        renderDeviceList();
        refreshUi();

        scanSession = TvDiscovery.discoverNearby(
                this,
                CastState.savedIp(this),
                CastState.savedName(this),
                new TvDiscovery.NearbyListener() {
                    @Override public void onDeviceFound(final TvDiscovery.Device device) {
                        runOnUiThread(new Runnable() {
                            @Override public void run() {
                                if (isFinishing() || isDestroyed()) return;
                                upsertDevice(device);
                                renderDeviceList();
                                refreshUi();
                            }
                        });
                    }

                    @Override public void onScanFinished() {
                        runOnUiThread(new Runnable() {
                            @Override public void run() {
                                if (isFinishing() || isDestroyed()) return;
                                scanning = false;
                                if (devices.isEmpty()) manualBox.setVisibility(View.VISIBLE);
                                renderDeviceList();
                                refreshUi();
                            }
                        });
                    }
                });
    }

    private void stopScan() {
        if (scanSession != null) {
            scanSession.stop();
            scanSession = null;
        }
        scanning = false;
    }

    private void upsertDevice(TvDiscovery.Device dev) {
        for (int i = 0; i < devices.size(); i++) {
            if (devices.get(i).ip.equals(dev.ip)) {
                devices.set(i, dev);
                return;
            }
        }
        devices.add(dev);
    }

    private void renderDeviceList() {
        deviceList.removeAllViews();
        if (devices.isEmpty()) {
            LinearLayout empty = new LinearLayout(this);
            empty.setOrientation(LinearLayout.VERTICAL);
            empty.setBackground(ui.roundRect(CastControls.CARD, ui.dp(14)));
            empty.setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(16));
            TextView msg = ui.label(14, CastControls.INK, true);
            msg.setText(scanning ? "Searching nearby devices…" : "No nearby MiraTV found");
            TextView hint = ui.label(12, CastControls.INK_MUTED, false);
            hint.setText(scanning
                    ? "Looking on Wi-Fi for MiraTV receivers"
                    : "Open MiraTV on your TV, or enter its IP below.");
            LinearLayout.LayoutParams hp = ui.topMargin(4);
            empty.addView(msg);
            empty.addView(hint, hp);
            deviceList.addView(empty);
            return;
        }

        for (int i = 0; i < devices.size(); i++) {
            final TvDiscovery.Device dev = devices.get(i);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(ui.roundRectBorder(CastControls.CARD, CastControls.BORDER, ui.dp(1), ui.dp(14)));
            row.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
            row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { selectDeviceAndPrompt(dev); }
            });

            ImageView tvIcon = new ImageView(this);
            tvIcon.setImageResource(R.drawable.ic_cast_tile);
            tvIcon.setColorFilter(CastControls.ACCENT);
            tvIcon.setBackground(ui.roundRect(CastControls.CARD_INNER, ui.dp(10)));
            tvIcon.setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8));
            row.addView(tvIcon, new LinearLayout.LayoutParams(ui.dp(38), ui.dp(38)));

            LinearLayout textCol = new LinearLayout(this);
            textCol.setOrientation(LinearLayout.VERTICAL);
            TextView name = ui.label(15, CastControls.INK, true);
            name.setText(dev.name);
            TextView ip = ui.label(12, CastControls.INK_MUTED, false);
            ip.setText(dev.ip);
            textCol.addView(name);
            textCol.addView(ip);
            LinearLayout.LayoutParams tcp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            tcp.leftMargin = ui.dp(12);
            row.addView(textCol, tcp);

            TextView arrow = ui.label(20, CastControls.INK_MUTED, false);
            arrow.setText("›");
            row.addView(arrow);

            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            if (i > 0) rlp.topMargin = ui.dp(8);
            deviceList.addView(row, rlp);
        }
    }

    private void selectDeviceAndPrompt(TvDiscovery.Device dev) {
        stopScan();
        CastState.saveIp(this, dev.ip);
        CastState.saveName(this, dev.name);
        if (!ui.ensurePermissions()) {
            pendingDevice = dev;
            return;
        }
        launchSystemCastPrompt();
    }

    private void launchSystemCastPrompt() {
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mpm != null) {
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAST);
        }
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode == CastControls.REQ_PERMS && pendingDevice != null) {
            pendingDevice = null;
            launchSystemCastPrompt();
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_CAST && resultCode == RESULT_OK && data != null) {
            CastService.startCasting(this, resultCode, data);
            finish();
        }
    }

    private void refreshUi() {
        int st = CastState.getState();
        boolean active = st == CastState.CASTING || st == CastState.CONNECTING;
        activeBox.setVisibility(active ? View.VISIBLE : View.GONE);
        nearbySection.setVisibility(active ? View.GONE : View.VISIBLE);

        if (active) {
            String ip = CastState.getTargetIp();
            String savedName = CastState.savedName(this);
            String target = !savedName.isEmpty() ? savedName + " (" + ip + ")" : ip;
            activeDot.setBackground(ui.roundRect(
                    st == CastState.CASTING ? CastControls.OK_GREEN : CastControls.AMBER, ui.dp(5)));
            activeTitle.setText(st == CastState.CASTING ? "Casting to " + target : "Connecting to " + target + "…");
            activeSub.setText((CastState.is1080p(this) ? "1080p 60fps" : "720p 60fps")
                    + " • " + (CastState.isAudioEnabled(this) ? "Audio On" : "Audio Off"));
            subtitleView.setText("Active session");
        } else {
            if (st == CastState.ERROR) {
                subtitleView.setText("Error: " + CastState.getErrorText());
            } else if (scanning) {
                subtitleView.setText("Scanning nearby devices…");
            } else {
                subtitleView.setText(devices.isEmpty() ? "No devices found" : "Tap a device to cast");
            }
            qualityBtn.setText(CastState.is1080p(this) ? "1080p 60fps" : "720p 60fps");
            audioBtn.setText(CastState.isAudioEnabled(this) ? "Audio: On" : "Audio: Off");
            rescanBtn.setEnabled(!scanning);
            rescanBtn.setText(scanning ? "…" : "Scan");
        }
    }

    @Override public void finish() {
        stopScan();
        super.finish();
        overridePendingTransition(0, 0);
    }
}
