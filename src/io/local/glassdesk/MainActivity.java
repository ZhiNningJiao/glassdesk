package io.local.glassdesk;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** 状态页：权限是否齐、眼镜状态、上次窗口记录，加几个手动按钮。 */
public class MainActivity extends Activity {
    private TextView status;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        col.setPadding(pad, pad * 2, pad, pad);

        status = new TextView(this);
        status.setTextSize(15);
        col.addView(status);

        addButton(col, "1. 打开无障碍设置（开启 GlassDesk）",
                () -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        addButton(col, "2. 授予悬浮窗权限（黑屏用）",
                () -> startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName()))));
        addButton(col, "3. 允许通知（眼镜模式的常驻通知里有「退出」）",
                () -> requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 1));
        addButton(col, "退出眼镜模式（撤黑屏、停掉自动操作，重新插拔眼镜恢复）", () -> {
            GlassService s = GlassService.instance;
            if (s != null) s.exitGlassesMode();
            refresh();
        });
        addButton(col, "重新进入眼镜模式", () -> {
            GlassService s = GlassService.instance;
            if (s != null) s.reenterGlassesMode();
            refresh();
        });
        addButton(col, "在眼镜上恢复上次的窗口", () -> {
            GlassService s = GlassService.instance;
            if (s != null && s.glassesId() != -1) s.restore(s.glassesId());
            refresh();
        });
        addButton(col, "手机黑屏 开/关", () -> {
            GlassService s = GlassService.instance;
            if (s != null) s.toggleBlackout();
            refresh();
        });
        addButton(col, "光标：陀螺仪 ⇄ 触控板（眼镜上四指轻点也能切）", () -> {
            GlassService s = GlassService.instance;
            if (s != null) s.setGyroMode(!s.gyroMode());
            refresh();
        });
        addButton(col, "清空窗口记录", () -> {
            getSharedPreferences("glassdesk", MODE_PRIVATE).edit()
                    .remove("session").apply();
            refresh();
        });
        addButton(col, "刷新", this::refresh);

        ScrollView sv = new ScrollView(this);
        sv.addView(col);
        setContentView(sv);
    }

    private void addButton(LinearLayout col, String label, Runnable r) {
        Button btn = new Button(this);
        btn.setText(label);
        btn.setAllCaps(false);
        btn.setOnClickListener(v -> r.run());
        col.addView(btn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    @Override protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        GlassService s = GlassService.instance;
        StringBuilder sb = new StringBuilder("GlassDesk\n\n");
        sb.append("无障碍服务：").append(s != null ? "✅ 运行中" : "❌ 未开启").append('\n');
        sb.append("悬浮窗权限：").append(Settings.canDrawOverlays(this) ? "✅" : "❌").append('\n');
        sb.append("通知权限：").append(checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                == android.content.pm.PackageManager.PERMISSION_GRANTED ? "✅" : "❌").append('\n');
        if (s != null) {
            sb.append("眼镜：").append(s.glassesId() == -1 ? "未连接" : "display " + s.glassesId()
                    + (s.exited() ? "（已退出眼镜模式）" : "")).append('\n');
            sb.append("黑屏：").append(s.blackoutOn() ? "开" : "关").append('\n');
            sb.append("最近：").append(s.lastEvent).append('\n');
        }
        sb.append("\n上次的窗口：\n").append(getSharedPreferences("glassdesk", MODE_PRIVATE)
                .getString("session", "（无）")).append('\n');
        status.setText(sb);
    }
}
