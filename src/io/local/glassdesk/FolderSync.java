package io.local.glassdesk;

import android.content.SharedPreferences;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.SparseArray;
import android.view.Display;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 在手机上同步 ColorOS 桌面的文件夹分类（ColorOS 不开放桌面数据，只能从界面上读）。
 *  只做被动：你平时翻桌面/打开文件夹时，顺手记下看到的文件夹名和里面的 App，不点任何东西。
 *  （以前还有个「主动同步」会自己翻页、逐个点开主屏文件夹，在主力机上风险太大，2026-11-13 删掉了。）
 * 结果存在 prefs "folders"：{folders:[{name,apps:[标签]}], desktop:[标签], updated:毫秒}
 */
final class FolderSync {
    static final String TAG = "GlassDesk.Folders";
    static final String LAUNCHER = "com.android.launcher";
    static final String ID_FOLDER_NAME = LAUNCHER + ":id/folder_name";
    static final String ID_FOLDER_CONTENT = LAUNCHER + ":id/folder_content";
    static final String ID_WORKSPACE = LAUNCHER + ":id/workspace";
    static final String FOLDER_PREFIX = "文件夹：";

    private final GlassService svc;
    private final Handler h = new Handler(Looper.getMainLooper());
    private long lastPassive = 0;

    FolderSync(GlassService svc) { this.svc = svc; }

    // ---------------- 存取 ----------------

    static final class Data {
        final Map<String, List<String>> folders = new LinkedHashMap<>();
        final Set<String> desktop = new LinkedHashSet<>();
        long updated;
    }

    static Data load(SharedPreferences p) {
        Data d = new Data();
        try {
            JSONObject o = new JSONObject(p.getString("folders", "{}"));
            JSONArray fs = o.optJSONArray("folders");
            if (fs != null) for (int i = 0; i < fs.length(); i++) {
                JSONObject f = fs.getJSONObject(i);
                List<String> apps = new ArrayList<>();
                JSONArray a = f.getJSONArray("apps");
                for (int k = 0; k < a.length(); k++) apps.add(a.getString(k));
                d.folders.put(f.getString("name"), apps);
            }
            JSONArray ds = o.optJSONArray("desktop");
            if (ds != null) for (int i = 0; i < ds.length(); i++) d.desktop.add(ds.getString(i));
            d.updated = o.optLong("updated");
        } catch (Exception ignored) { }
        return d;
    }

    private void save(Data d) {
        try {
            JSONObject o = new JSONObject();
            JSONArray fs = new JSONArray();
            for (Map.Entry<String, List<String>> e : d.folders.entrySet()) {
                JSONObject f = new JSONObject();
                f.put("name", e.getKey());
                f.put("apps", new JSONArray(e.getValue()));
                fs.put(f);
            }
            o.put("folders", fs);
            o.put("desktop", new JSONArray(new ArrayList<>(d.desktop)));
            o.put("updated", System.currentTimeMillis());
            svc.prefs().edit().putString("folders", o.toString()).apply();
        } catch (Exception e) {
            Log.e(TAG, "save failed", e);
        }
    }

    // ---------------- 读界面 ----------------

    private AccessibilityNodeInfo launcherRoot() {
        SparseArray<List<AccessibilityWindowInfo>> all = svc.getWindowsOnAllDisplays();
        List<AccessibilityWindowInfo> wins = all.get(Display.DEFAULT_DISPLAY);
        if (wins == null) return null;
        for (AccessibilityWindowInfo w : wins) {
            AccessibilityNodeInfo r = w.getRoot();
            if (r != null && r.getPackageName() != null && LAUNCHER.contentEquals(r.getPackageName())) return r;
        }
        return null;
    }

    private static String label(AccessibilityNodeInfo n) {
        CharSequence t = n.getText();
        if (t == null || t.length() == 0) t = n.getContentDescription();
        return t == null ? null : t.toString().trim();
    }

    private static void collect(AccessibilityNodeInfo n, List<AccessibilityNodeInfo> out) {
        if (n == null) return;
        out.add(n);
        for (int i = 0; i < n.getChildCount(); i++) collect(n.getChild(i), out);
    }

    /** 当前打开的文件夹：返回 [名字, App...]，没打开返回 null */
    private List<String> readOpenFolder(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> names = root.findAccessibilityNodeInfosByViewId(ID_FOLDER_NAME);
        if (names == null || names.isEmpty()) return null;
        String name = label(names.get(0));
        if (name == null || name.isEmpty()) return null;
        List<String> out = new ArrayList<>();
        out.add(name);
        List<AccessibilityNodeInfo> contents = root.findAccessibilityNodeInfosByViewId(ID_FOLDER_CONTENT);
        AccessibilityNodeInfo content = contents == null || contents.isEmpty() ? root : contents.get(0);
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collect(content, all);
        for (AccessibilityNodeInfo n : all) {
            if (n.getClassName() == null || !n.getClassName().toString().endsWith("TextView")) continue;
            if (ID_FOLDER_NAME.equals(n.getViewIdResourceName())) continue;
            String l = label(n);
            if (l != null && !l.isEmpty() && !out.contains(l)) out.add(l);
        }
        return out;
    }

    /** 桌面当前页：文件夹图标名 + 散放的 App（不含 Dock） */
    private void readPage(AccessibilityNodeInfo root, List<String> folderNames, List<String> apps,
                          List<AccessibilityNodeInfo> folderNodes) {
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collect(root, all);
        Rect b = new Rect();
        for (AccessibilityNodeInfo n : all) {
            CharSequence desc = n.getContentDescription();
            if (desc != null && desc.toString().startsWith(FOLDER_PREFIX)) {
                folderNames.add(desc.toString().substring(FOLDER_PREFIX.length()));
                if (folderNodes != null) folderNodes.add(n);
                continue;
            }
            if (n.getClassName() == null || !n.getClassName().toString().endsWith("TextView")) continue;
            String rid = n.getViewIdResourceName();
            if (rid != null && rid.endsWith("folder_icon_name")) continue;
            n.getBoundsInScreen(b);
            if (b.top > 1950) continue;               // Dock 和底部
            String l = label(n);
            if (l != null && !l.isEmpty() && !l.contains("按钮")) apps.add(l);
        }
    }

    // ---------------- 被动 ----------------

    void onLauncherEvent() {
        long now = System.currentTimeMillis();
        if (now - lastPassive < 700) return;
        lastPassive = now;
        h.postDelayed(this::passiveRead, 600);
    }

    private void passiveRead() {
        AccessibilityNodeInfo root = launcherRoot();
        if (root == null) return;
        Data d = load(svc.prefs());
        List<String> folder = readOpenFolder(root);
        boolean changed = false;
        if (folder != null) {
            String name = folder.remove(0);
            List<String> old = d.folders.get(name);
            if (!folder.equals(old)) {
                d.folders.put(name, folder);
                d.desktop.removeAll(folder);
                changed = true;
                Log.i(TAG, "passive folder " + name + " " + folder);
            }
        } else {
            List<String> names = new ArrayList<>(), apps = new ArrayList<>();
            readPage(root, names, apps, null);
            for (String n : names) if (!d.folders.containsKey(n)) { d.folders.put(n, new ArrayList<>()); changed = true; }
            for (String a : apps) {
                if (d.desktop.add(a)) changed = true;
                for (List<String> f : d.folders.values()) if (f.remove(a)) changed = true;   // 从文件夹挪到了桌面
            }
        }
        if (changed) save(d);
    }
}
