package com.lcdc.agent;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Bundle;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

/** 无障碍服务：唯一的“眼睛和手”。命令全部由 WsClient 下发，本类不存业务逻辑。 */
public class AgentAccessibility extends AccessibilityService {

    private static final String TAG = "LcdcAcc";
    private static volatile AgentAccessibility sInstance;

    public static AgentAccessibility get() { return sInstance; }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sInstance = this;
        Log.i(TAG, "accessibility connected");
        AgentService.onAccReady();
    }

    @Override
    public void onDestroy() {
        sInstance = null;
        Log.i(TAG, "accessibility destroyed");
        super.onDestroy();
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) { }

    @Override public void onInterrupt() { }

    // ============ 界面读取 ============

    public String dumpTree(int maxNodes, int maxDepth) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return null;
        JSONObject out = new JSONObject();
        try {
            out.put("pkg", root.getPackageName() == null ? "" : root.getPackageName().toString());
            JSONArray arr = new JSONArray();
            walk(root, arr, 0, maxDepth, maxNodes);
            out.put("nodes", arr);
            out.put("count", arr.length());
        } catch (Exception e) {
            Log.e(TAG, "dump fail", e);
            return null;
        }
        return out.toString();
    }

    private void walk(AccessibilityNodeInfo n, JSONArray arr, int depth, int maxDepth, int maxNodes) {
        if (n == null || arr.length() >= maxNodes || depth > maxDepth) return;
        String text = n.getText() == null ? "" : n.getText().toString();
        String desc = n.getContentDescription() == null ? "" : n.getContentDescription().toString();
        if (!text.isEmpty() || !desc.isEmpty() || n.isClickable()) {
            try {
                JSONObject o = new JSONObject();
                if (!text.isEmpty()) o.put("t", text);
                if (!desc.isEmpty()) o.put("d", desc);
                Rect r = new Rect(); n.getBoundsInScreen(r);
                o.put("b", new JSONArray(new int[]{r.left, r.top, r.right, r.bottom}));
                if (n.isClickable()) o.put("c", true);
                if (n.isEditable()) o.put("e", true);
                String id = n.getViewIdResourceName();
                if (id != null) o.put("i", id);
                String cls = n.getClassName() == null ? "" : n.getClassName().toString();
                if (!cls.isEmpty()) o.put("k", cls.substring(cls.lastIndexOf('.') + 1));
                arr.put(o);
            } catch (Exception ignored) { }
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            if (arr.length() >= maxNodes) return;
            AccessibilityNodeInfo child = n.getChild(i);
            if (child != null) {
                walk(child, arr, depth + 1, maxDepth, maxNodes);
                child.recycle();
            }
        }
    }

    public String currentPkg() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null || root.getPackageName() == null) return "";
        return root.getPackageName().toString();
    }

    // ============ 动作 ============

    public boolean tap(int x, int y) {
        Path p = new Path();
        p.moveTo(x, y);
        GestureDescription.Builder b = new GestureDescription.Builder();
        b.addStroke(new GestureDescription.StrokeDescription(p, 0, 60));
        return dispatchGesture(b.build(), null, null);
    }

    public boolean swipe(int x1, int y1, int x2, int y2, int ms) {
        Path p = new Path();
        p.moveTo(x1, y1);
        p.lineTo(x2, y2);
        GestureDescription.Builder b = new GestureDescription.Builder();
        b.addStroke(new GestureDescription.StrokeDescription(p, 0, Math.max(50, ms)));
        return dispatchGesture(b.build(), null, null);
    }

    /** 按文本命中：优先点可点击祖先，否则点其中心 */
    public boolean tapText(String text, int index) {
        List<AccessibilityNodeInfo> list = getRootInActiveWindow() == null ? null
                : getRootInActiveWindow().findAccessibilityNodeInfosByText(text);
        if (list == null || list.isEmpty() || index >= list.size()) return false;
        AccessibilityNodeInfo n = list.get(index);
        AccessibilityNodeInfo clickable = n;
        for (int i = 0; i < 25 && clickable != null && !clickable.isClickable(); i++) {
            clickable = clickable.getParent();
        }
        boolean ok = false;
        if (clickable != null && clickable.isClickable() && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            ok = true;
        } else {
            Rect r = new Rect(); n.getBoundsInScreen(r);
            ok = tap(r.centerX(), r.centerY());
        }
        return ok;
    }

    /** 找到页面里第一个输入框，聚焦并写入文本（华为账号密码这类系统页用） */
    public boolean typeIntoFirstEdit(String text) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;
        java.util.ArrayDeque<AccessibilityNodeInfo> q = new java.util.ArrayDeque<AccessibilityNodeInfo>();
        q.add(root);
        int guard = 0;
        while (!q.isEmpty() && guard++ < 4000) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            CharSequence cn = n.getClassName();
            if (cn != null && cn.toString().contains("EditText")) {
                n.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                Bundle args = new Bundle();
                args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
                return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            }
            for (int i = 0; i < n.getChildCount(); i++) {
                try { q.add(n.getChild(i)); } catch (Exception ignored) { }
            }
        }
        return false;
    }

    /** 包含匹配：SSID 常带 -5G/后缀，精确文本对不上时用它兜底。取命中里最短的那个（最像 SSID 本身） */
    public boolean tapContains(String part) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null || part == null || part.isEmpty()) return false;
        java.util.ArrayDeque<AccessibilityNodeInfo> q = new java.util.ArrayDeque<AccessibilityNodeInfo>();
        q.add(root);
        AccessibilityNodeInfo best = null;
        int bestLen = 999;
        int guard = 0;
        while (!q.isEmpty() && guard++ < 4000) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            CharSequence cs = n.getText();
            String t = cs == null ? "" : cs.toString();
            if (!t.isEmpty() && t.contains(part) && t.length() < bestLen) { best = n; bestLen = t.length(); }
            for (int i = 0; i < n.getChildCount(); i++) {
                try { q.add(n.getChild(i)); } catch (Exception ignored) { }
            }
        }
        if (best == null) return false;
        AccessibilityNodeInfo clickable = best;
        for (int i = 0; i < 25 && clickable != null && !clickable.isClickable(); i++) clickable = clickable.getParent();
        if (clickable != null && clickable.isClickable()
                && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
        Rect r = new Rect(); best.getBoundsInScreen(r);
        return tap(r.centerX(), r.centerY());
    }

    public boolean back() {
        return performGlobalAction(GLOBAL_ACTION_BACK);
    }

    /** 最近任务：等效 adb keyevent 187，一次调用弹出任务卡列表 */
    public boolean recents() {
        return performGlobalAction(GLOBAL_ACTION_RECENTS);
    }

    /** 按住不放：长按图标/卡片用（同一点原地停留 ms 毫秒） */
    public boolean hold(int x, int y, int ms) {
        Path p = new Path();
        p.moveTo(x, y);
        GestureDescription.Builder b = new GestureDescription.Builder();
        b.addStroke(new GestureDescription.StrokeDescription(p, 0, Math.max(120, ms)));
        return dispatchGesture(b.build(), null, null);
    }

    /**
     * 上滑悬停：走到终点后原地滞留 holdMs 再抬手。
     * 单段匀速 swipe 只会被系统判成“回桌面”，必须末端滞留才能进多任务/触发拖拽。
     */
    public boolean swipeHold(int x1, int y1, int x2, int y2, int ms, int holdMs) {
        Path p = new Path();
        p.moveTo(x1, y1);
        p.lineTo(x2, y2);
        p.lineTo(x2 + 1, y2 + 1);   // 末端微抖：把剩余时长耗在原地，形成“停住”
        int total = Math.max(80, ms) + Math.max(0, holdMs);
        GestureDescription.Builder b = new GestureDescription.Builder();
        b.addStroke(new GestureDescription.StrokeDescription(p, 0, total));
        return dispatchGesture(b.build(), null, null);
    }

    public boolean setText(String text) {
        AccessibilityNodeInfo focus = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (focus == null) return false;
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        return focus.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
    }

    public boolean launch(String pkg) {
        try {
            // 支持 "包名/Activity类名" 直达某一页（如设置的放大器页）
            if (pkg != null && pkg.contains("/")) {
                String[] kv = pkg.split("/", 2);
                String cls = kv[1];
                if (!cls.contains(".")) cls = kv[0] + "." + cls;
                Intent ci = new Intent();
                ci.setComponent(new android.content.ComponentName(kv[0], cls));
                ci.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(ci);
                return true;
            }
            Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
            if (i == null) return false;
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public boolean isEnabledOnSystem() {
        String flat = android.provider.Settings.Secure.getString(
                getContentResolver(), android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (flat == null) return false;
        ComponentName me = new ComponentName(this, AgentAccessibility.class);
        return flat.contains(me.flattenToString());
    }
}
