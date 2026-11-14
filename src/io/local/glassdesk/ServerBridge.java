package io.local.glassdesk;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.util.Log;

/**
 * shell 小服务（ShellServer）启动后从这里把它的 binder 交给 GlassDesk。
 * 只收 shell（uid 2000）交来的：别的 App 就算调到这里，也没法塞一个假的小服务进来。
 */
public class ServerBridge extends ContentProvider {
    @Override public Bundle call(String method, String arg, Bundle extras) {
        Bundle out = new Bundle();
        int uid = Binder.getCallingUid();
        if ("stacks".equals(method) && uid == android.os.Process.SHELL_UID) {
            // 调试：adb shell content call --uri content://io.local.glassdesk.server --method stacks
            StringBuilder sb = new StringBuilder();
            for (java.util.Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
                sb.append("\n### ").append(e.getKey().getName()).append(" ").append(e.getKey().getState()).append('\n');
                for (StackTraceElement el : e.getValue()) sb.append("    at ").append(el).append('\n');
            }
            out.putString("stacks", sb.toString());
            return out;
        }
        if (!"sendBinder".equals(method) || extras == null) return out;
        if (uid != android.os.Process.SHELL_UID) {
            Log.w(Server.TAG, "拒绝 uid " + uid + " 交来的 binder");
            return out;
        }
        boolean ok = Server.accept(extras.getBinder("binder"));
        out.putBoolean("accepted", ok);
        if (ok) out.putBinder("client", Server.CLIENT_TOKEN);
        return out;
    }

    @Override public boolean onCreate() { return true; }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
