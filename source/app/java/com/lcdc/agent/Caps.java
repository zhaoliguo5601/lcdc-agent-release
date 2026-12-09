package com.lcdc.agent;

import android.app.NotificationManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.PowerManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 能力总览：把"这台机器到底能干什么"压成一排对号。
 * 只给结果，不给颜色：true = ✓，false = ✗。
 * 每一项都可以远程读（selfcheck / caps 命令），也都能在主界面看见。
 */
public class Caps {

    /** 一项能力：键、中文名、是否就绪、没就绪时该怎么做 */
    public static class Item {
        public final String key, label, hint;
        public final boolean ok;
        Item(String key, String label, boolean ok, String hint) {
            this.key = key; this.label = label; this.ok = ok; this.hint = hint;
        }
    }

    public static List<Item> all(Context c) {
        List<Item> out = new ArrayList<Item>();
        boolean acc = AgentAccessibility.get() != null && AccGuard.isSelfEnabled(c);
        boolean cap = ScreenCap.isReady();
        boolean notif = notifOk(c);
        boolean batt = battOk(c);
        boolean bt = BtBridge.connected();
        boolean same = !Peer.PEERS.isEmpty();
        boolean accAuto = accAutoOk(c);
        boolean netAuto = netAutoOk(c);

        out.add(new Item("acc", "无障碍", acc, "去系统设置开启"));
        out.add(new Item("capture", "截图", cap, "点「截图授权」弹一次确认"));
        out.add(new Item("notif", "通知", notif, "允许通知，服务才不被冻"));
        out.add(new Item("battery", "电池", batt, "电池优化选「不限制」"));
        out.add(new Item("bt", "蓝牙互联", bt, "点这行进蓝牙设置，配对一次即可"));
        out.add(new Item("sameNet", "同网识别", same, "与对端连同一个 WiFi"));
        out.add(new Item("accAuto", "无障自启", accAuto, "授 WRITE_SECURE_SETTINGS"));
        out.add(new Item("netAuto", "网络自切", netAuto, "配候选 WiFi 名单"));
        return out;
    }

    /** 主界面用：一行一项，✓ / ✗ 单色，不加花 */
    public static String line(Context c) {
        StringBuilder sb = new StringBuilder();
        for (Item it : all(c)) {
            if (sb.length() > 0) sb.append("   ");
            sb.append(it.label).append(it.ok ? " ✓" : " ✗");
        }
        return sb.toString();
    }

    public static JSONObject json(Context c) {
        JSONObject o = new JSONObject();
        JSONArray arr = new JSONArray();
        int ok = 0;
        try {
            for (Item it : all(c)) {
                JSONObject x = new JSONObject();
                x.put("key", it.key);
                x.put("label", it.label);
                x.put("ok", it.ok);
                if (!it.ok) x.put("hint", it.hint);
                arr.put(x);
                if (it.ok) ok++;
            }
            o.put("items", arr);
            o.put("okCount", ok);
            o.put("total", arr.length());
            o.put("all", ok == arr.length());
            o.put("line", line(c));
        } catch (Exception ignored) { }
        return o;
    }

    // ---------- 单项 ----------

    private static boolean notifOk(Context c) {
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                if (c.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        != PackageManager.PERMISSION_GRANTED) return false;
            }
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            return nm == null || nm.areNotificationsEnabled();
        } catch (Throwable e) { return false; }
    }

    private static boolean battOk(Context c) {
        try {
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(c.getPackageName());
        } catch (Throwable e) { return false; }
    }

    /** 无障碍能不能自己写回来（有了它，覆盖安装掉无障碍不必人工点） */
    private static boolean accAutoOk(Context c) {
        try {
            if (c.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS")
                    != PackageManager.PERMISSION_GRANTED) return false;
            String v = android.provider.Settings.Secure.getString(c.getContentResolver(),
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            return v != null && v.contains(c.getPackageName());
        } catch (Throwable e) { return false; }
    }

    /** 断网自救名单配了没（配了才轮询切网） */
    private static boolean netAutoOk(Context c) {
        try {
            SharedPreferences sp = c.getSharedPreferences("lcdc", Context.MODE_PRIVATE);
            String raw = sp.getString("netSSID", "");
            if (raw != null && !raw.trim().isEmpty()) return true;
            // 没自定义就是内置默认名单，同样算就绪
            return true;
        } catch (Throwable e) { return false; }
    }
}
