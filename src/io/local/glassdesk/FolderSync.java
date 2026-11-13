package io.local.glassdesk;

import android.app.ActivityOptions;
import android.content.Intent;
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
 *  被动：你平时翻桌面/打开文件夹时，顺手记下看到的文件夹名和里面的 App（不点任何东西）。
 *  主动：sync() 把桌面每一页、每个文件夹用无障碍点开读一遍（全靠节点动作，不用坐标）。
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
    private boolean syncing = false;
    private long lastPassive = 0;
    String status = "";

    FolderSync(GlassService svc) { this.svc = svc; }

    boolean isSyncing() { return syncing; }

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
        if (syncing) return;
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

    // ---------------- 主动全量 ----------------

    private Data acc;
    private final Set<String> pageSigs = new LinkedHashSet<>();
    private final List<String> pendingFolders = new ArrayList<>();
    private int pageNo;

    private boolean restoreBlack;

    void sync() {
        if (syncing) return;
        syncing = true;
        labels = null;                                  // 重新取一次已装 App
        acc = new Data();
        pageSigs.clear();
        pageNo = 0;
        status = "同步中：回到桌面";
        // 同步要在手机屏上点「文件夹外面」来关文件夹，黑屏遮罩会挡住，先撤掉
        restoreBlack = svc.blackoutOn();
        if (restoreBlack) svc.hideBlackout();
        phoneHome();
        h.postDelayed(this::toFirstPage, 1200);
    }

    private boolean folderOpen(AccessibilityNodeInfo root) {
        if (root == null) return false;
        List<AccessibilityNodeInfo> l = root.findAccessibilityNodeInfosByViewId(ID_FOLDER_NAME);
        return l != null && !l.isEmpty();
    }

    /** 关文件夹：点一下文件夹上方的空白处（HOME 关不掉 ColorOS 的文件夹，BACK 可能发到眼镜上） */
    private void closeFolder() {
        android.graphics.Path p = new android.graphics.Path();
        p.moveTo(540, 300);
        android.accessibilityservice.GestureDescription g = new android.accessibilityservice.GestureDescription.Builder()
                .setDisplayId(Display.DEFAULT_DISPLAY)
                .addStroke(new android.accessibilityservice.GestureDescription.StrokeDescription(p, 0, 40))
                .build();
        svc.dispatchGesture(g, null, null);
    }

    private void phoneHome() {
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ActivityOptions o = ActivityOptions.makeBasic();
        o.setLaunchDisplayId(Display.DEFAULT_DISPLAY);
        svc.startActivity(home, o.toBundle());
    }

    private AccessibilityNodeInfo workspace(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> ws = root == null ? null : root.findAccessibilityNodeInfosByViewId(ID_WORKSPACE);
        return ws == null || ws.isEmpty() ? null : ws.get(0);
    }

    private int backTries = 0;

    private int waitTries = 0;

    private void toFirstPage() {
        AccessibilityNodeInfo root = launcherRoot();
        if (folderOpen(root)) {
            closeFolder();
            h.postDelayed(this::toFirstPage, 800);
            return;
        }
        AccessibilityNodeInfo ws = workspace(root);
        if (ws == null) {
            // 回桌面的动画、或者上面还盖着别的窗口：等一会儿
            if (waitTries++ < 12) {
                if (waitTries == 6) phoneHome();
                h.postDelayed(this::toFirstPage, 500);
                return;
            }
            waitTries = 0;
            fail("找不到桌面（root=" + (root == null ? "null" : root.getChildCount() + "子节点") + "）");
            return;
        }
        waitTries = 0;
        if (backTries++ < 12 && ws.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
            h.postDelayed(this::toFirstPage, 450);
            return;
        }
        backTries = 0;
        h.postDelayed(this::scanPage, 700);
    }

    private void scanPage() {
        AccessibilityNodeInfo root = launcherRoot();
        if (root == null) { fail("桌面不见了"); return; }
        List<String> names = new ArrayList<>(), raw = new ArrayList<>();
        readPage(root, names, raw, null);
        // 只留真 App 名（时钟/天气组件的文字每分钟都变，会让同一页看起来像新页）
        List<String> apps = new ArrayList<>();
        for (String a : raw) if (appLabels().contains(a)) apps.add(a);
        String sig = names + "|" + apps;
        if (pageSigs.contains(sig) || pageNo > 15) { finish(); return; }
        pageSigs.add(sig);
        acc.desktop.addAll(apps);
        pendingFolders.clear();
        pendingFolders.addAll(names);
        folderIdx = 0;
        status = "同步中：第 " + (pageNo + 1) + " 页，" + names.size() + " 个文件夹";
        Log.i(TAG, status + " " + names);
        h.postDelayed(this::nextFolder, 300);
    }

    private Set<String> labels;

    private Set<String> appLabels() {
        if (labels == null) {
            labels = new java.util.HashSet<>();
            android.content.pm.PackageManager pm = svc.getPackageManager();
            Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            for (android.content.pm.ResolveInfo ri : pm.queryIntentActivities(i, 0)) {
                labels.add(String.valueOf(ri.loadLabel(pm)).trim());
            }
        }
        return labels;
    }

    private int folderIdx;

    private void nextFolder() {
        if (pendingFolders.isEmpty()) { nextPage(); return; }
        String name = pendingFolders.remove(0);
        int idx = folderIdx++;                         // 本页第几个文件夹：同名文件夹靠位置区分
        AccessibilityNodeInfo root = launcherRoot();
        List<AccessibilityNodeInfo> nodes = new ArrayList<>();
        readPage(root, new ArrayList<>(), new ArrayList<>(), nodes);
        AccessibilityNodeInfo target = idx < nodes.size() ? nodes.get(idx) : null;
        if (target != null && !(FOLDER_PREFIX + name).contentEquals(target.getContentDescription())) target = null;
        if (target == null || !target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            Log.w(TAG, "open folder failed " + name);
            h.postDelayed(this::nextFolder, 200);
            return;
        }
        h.postDelayed(() -> readFolderPages(name, new ArrayList<>(), 0), 1100);
    }

    private void readFolderPages(String name, List<String> got, int tries) {
        AccessibilityNodeInfo root = launcherRoot();
        List<String> f = root == null ? null : readOpenFolder(root);
        if (f != null) {
            f.remove(0);
            for (String a : f) if (!got.contains(a)) got.add(a);
        }
        // 文件夹装不下时可以滚动
        List<AccessibilityNodeInfo> cs = root == null ? null : root.findAccessibilityNodeInfosByViewId(ID_FOLDER_CONTENT);
        if (tries < 6 && cs != null && !cs.isEmpty() && cs.get(0).performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
            h.postDelayed(() -> readFolderPages(name, got, tries + 1), 500);
            return;
        }
        String key = name;
        for (int n = 2; acc.folders.containsKey(key); n++) key = name + " " + n;   // 重名文件夹加编号
        acc.folders.put(key, got);
        Log.i(TAG, "folder " + key + " " + got);
        closeFolder();
        h.postDelayed(this::nextFolder, 900);
    }

    private void nextPage() {
        AccessibilityNodeInfo ws = workspace(launcherRoot());
        if (ws == null || !ws.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) { finish(); return; }
        pageNo++;
        h.postDelayed(this::scanPage, 900);
    }

    private void finish() {
        for (List<String> f : acc.folders.values()) acc.desktop.removeAll(f);
        save(acc);
        int n = 0;
        for (List<String> f : acc.folders.values()) n += f.size();
        status = "已同步 " + acc.folders.size() + " 个文件夹、" + n + " 个 App，桌面散放 " + acc.desktop.size() + " 个";
        Log.i(TAG, status);
        syncing = false;
        toFirstPageQuiet();
        if (restoreBlack) svc.showBlackout();
    }

    private void toFirstPageQuiet() {
        AccessibilityNodeInfo ws = workspace(launcherRoot());
        if (ws != null && ws.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) h.postDelayed(this::toFirstPageQuiet, 300);
    }

    private void fail(String why) {
        status = "同步失败：" + why;
        Log.w(TAG, status);
        syncing = false;
        if (restoreBlack) svc.showBlackout();
    }
}
