package io.local.glassdesk;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;

/**
 * 映射：把手机屏幕实时画到眼镜上的 MirrorActivity 里。
 * 微信这类 App 按手机主屏的 480 dpi 画界面，直接开在 160 dpi 的眼镜上会放大三倍、排版错乱；
 * 留在手机上跑、把手机画面原样缩小映射过去，看到的就是正常的手机样子。
 *
 * 安卓规定：拿屏幕画面要用户在系统弹框里同意（MirrorConsentActivity），并且得在「录屏」类型的前台服务里拿。
 * 一次同意只能建一块虚拟屏，所以这块虚拟屏建好后一直留着，眼镜窗口来来去去只换它的 Surface。
 */
public class MirrorService extends Service {
    static final String TAG = "GlassDesk.Mirror";
    static final String EXTRA_CODE = "code", EXTRA_DATA = "data";
    static final int NOTIF_ID = 3;

    static volatile MirrorService instance;

    private final Handler h = new Handler(Looper.getMainLooper());
    private MediaProjection projection;
    private VirtualDisplay vd;

    @Override public int onStartCommand(Intent i, int flags, int startId) {
        Notification n = new Notification.Builder(this, GlassService.CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("GlassDesk 正在把手机画面映射到眼镜")
                .setOngoing(true)
                .build();
        // 安卓 14 起：必须先进前台服务，才能拿 MediaProjection
        startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        Intent data = i == null ? null : i.getParcelableExtra(EXTRA_DATA, Intent.class);
        int code = i == null ? 0 : i.getIntExtra(EXTRA_CODE, 0);
        try {
            projection = getSystemService(MediaProjectionManager.class).getMediaProjection(code, data);
        } catch (Exception e) {
            Log.e(TAG, "getMediaProjection failed", e);
        }
        if (projection == null) { stopMirror(); return START_NOT_STICKY; }
        // 安卓 14 起：建虚拟屏之前必须先注册回调
        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() {
                Log.i(TAG, "projection stopped by system/user");
                h.post(MirrorService.this::stopMirror);
            }
        }, h);
        instance = this;
        Log.i(TAG, "projection ready");
        GlassService s = GlassService.instance;
        if (s != null) s.onMirrorReady();
        return START_NOT_STICKY;
    }

    /** 眼镜窗口的画面就绪：第一次建虚拟屏，之后只换尺寸和 Surface */
    void attach(Surface surface, int w, int hgt) {
        if (projection == null || surface == null || w <= 0 || hgt <= 0) return;
        try {
            if (vd == null) {
                vd = projection.createVirtualDisplay("GlassDeskMirror", w, hgt, 160,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, h);
                Log.i(TAG, "virtual display " + w + "x" + hgt);
            } else {
                vd.resize(w, hgt, 160);
                vd.setSurface(surface);
            }
        } catch (Exception e) {
            Log.e(TAG, "attach failed", e);
        }
    }

    /** 眼镜窗口没了：虚拟屏留着，只是不往哪儿画 */
    void detach() {
        if (vd != null) vd.setSurface(null);
    }

    void stopMirror() {
        if (vd != null) { vd.release(); vd = null; }
        if (projection != null) {
            MediaProjection p = projection;
            projection = null;
            try { p.stop(); } catch (Exception ignored) { }
        }
        instance = null;
        stopForeground(STOP_FOREGROUND_REMOVE);
        getSystemService(NotificationManager.class).cancel(NOTIF_ID);
        stopSelf();
        GlassService s = GlassService.instance;
        if (s != null) s.onMirrorStopped();
    }

    @Override public void onDestroy() {
        if (instance == this) instance = null;
        if (vd != null) { vd.release(); vd = null; }
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
