package io.local.glassdesk;

import android.app.Activity;
import android.content.Intent;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.util.Log;

/**
 * 在手机上弹系统的「录屏/投放」授权框。只请求整个屏幕（映射的是手机画面，不是单个 App），
 * 同意后交给 MirrorService。这个框必须由用户自己点，GlassDesk 不会替你点。
 */
public class MirrorConsentActivity extends Activity {
    private static final int REQ = 1;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        Intent ask;
        try {
            ask = mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay());
        } catch (Throwable t) {
            ask = mpm.createScreenCaptureIntent();
        }
        startActivityForResult(ask, REQ);
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        GlassService s = GlassService.instance;
        if (req == REQ && res == RESULT_OK && data != null) {
            Intent svc = new Intent(this, MirrorService.class)
                    .putExtra(MirrorService.EXTRA_CODE, res)
                    .putExtra(MirrorService.EXTRA_DATA, data);
            try {
                startForegroundService(svc);
            } catch (Exception e) {
                Log.e(MirrorService.TAG, "start mirror service failed", e);
                if (s != null) s.onMirrorDenied();
            }
        } else if (s != null) {
            s.onMirrorDenied();
        }
        finish();
    }
}
