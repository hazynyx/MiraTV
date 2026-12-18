package com.hazynyx.miratvsender;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;

/**
 * Translucent one-shot activity launched from the Quick Settings tile (or MainActivity)
 * to obtain the system MediaProjection consent and start CastService.
 */
public final class CastRequestActivity extends Activity {
    private static final int REQ_CAST = 100;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mpm == null) {
            finish();
            return;
        }
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAST);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_CAST && resultCode == RESULT_OK && data != null) {
            CastService.startCasting(this, resultCode, data);
        }
        finish();
    }
}
