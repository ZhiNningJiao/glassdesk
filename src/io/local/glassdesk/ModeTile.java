package io.local.glassdesk;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.provider.Settings;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * 下拉快捷开关里的「眼镜模式」：像飞行模式一样的总开关。
 * 关掉 = GlassDesk 什么都不做（不黑屏、不自动点投屏、不最大化、不映射、不弹横幅），手机就是普通手机，直到再打开。
 * 黑屏盖着手机时也能下拉点到（通知栏在所有悬浮层上面）。
 * GlassDesk 的无障碍服务没在跑（被系统停了/崩了）：点它直接去无障碍设置重新打开。
 */
public class ModeTile extends TileService {

    static boolean modeOn(Context c) {
        return c.getSharedPreferences("glassdesk", MODE_PRIVATE).getBoolean("mode_on", true);
    }

    /** 开关状态变了：让系统来刷新图块 */
    static void refresh(Context c) {
        try { TileService.requestListeningState(c, new ComponentName(c, ModeTile.class)); } catch (Exception ignored) { }
    }

    @Override public void onStartListening() {
        super.onStartListening();
        update();
    }

    @Override public void onClick() {
        super.onClick();
        GlassService s = GlassService.instance;
        if (s == null) {
            Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE));
            return;
        }
        s.setModeOn(!modeOn(this));
        update();
    }

    private void update() {
        Tile t = getQsTile();
        if (t == null) return;
        boolean on = modeOn(this);
        boolean running = GlassService.instance != null;
        t.setLabel("眼镜模式");
        t.setState(on && running ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        t.setSubtitle(!running ? "未运行 · 点此修复" : on ? "开" : "关");
        t.updateTile();
    }
}
