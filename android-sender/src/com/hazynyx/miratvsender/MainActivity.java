package com.hazynyx.miratvsender;

import android.app.Activity;
import android.app.StatusBarManager;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Native minimal UI for MiraTV Cast (Android Sender).
 */
public final class MainActivity extends Activity {
    private CastControls controls;
    private TextView tileHint;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        controls = new CastControls(this, null);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(CastControls.BG);
        root.setPadding(controls.dp(24), controls.dp(40), controls.dp(24), controls.dp(24));

        // Header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_launcher);
        header.addView(icon, new LinearLayout.LayoutParams(controls.dp(40), controls.dp(40)));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tp.leftMargin = controls.dp(12);
        TextView title = controls.label(22, CastControls.INK, true);
        title.setText(R.string.app_name);
        TextView sub = controls.label(13, CastControls.INK_MUTED, false);
        sub.setText(R.string.subtitle);
        titles.addView(title);
        titles.addView(sub);
        header.addView(titles, tp);
        root.addView(header);

        root.addView(controls.buildStatusCard(false), controls.topMargin(20));
        root.addView(controls.buildPrimaryCastButton(), controls.topMargin(20));

        // Quick Settings Tile helper
        if (Build.VERSION.SDK_INT >= 33) {
            Button addTileBtn = controls.pillButton(CastControls.CARD, CastControls.ACCENT);
            addTileBtn.setText(R.string.btn_add_tile);
            addTileBtn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { requestAddTile(); }
            });
            root.addView(addTileBtn, controls.topMargin(14));
        }

        tileHint = controls.label(13, CastControls.INK_MUTED, false);
        tileHint.setText(R.string.tile_hint);
        tileHint.setGravity(Gravity.CENTER);
        root.addView(tileHint, controls.topMargin(14));

        setContentView(root);
        controls.ensurePermissions();
        controls.scanIfEmpty();
        controls.refresh();
    }

    @Override protected void onResume() {
        super.onResume();
        controls.onResume();
    }

    @Override protected void onPause() {
        controls.onPause();
        super.onPause();
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        controls.handleActivityResult(requestCode, resultCode, data, false);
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
}
