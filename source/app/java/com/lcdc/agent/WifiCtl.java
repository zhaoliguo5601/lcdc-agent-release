package com.lcdc.agent;

import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

/**
 * WiFi 控制：读状态 + 无障碍切网。
 *
 * 为什么不用 addNetwork / WifiNetworkSpecifier：
 * Android 10 起普通应用不能再静默建立 WiFi 关联（addNetwork 失效，Specifier 必弹系统框），
 * 静默只有 DPC / 系统签名 / root 三条路，我们一条都没有。
 * 所以唯一能走通的是"打开系统 WLAN 页 + 无障碍点"——不依赖网络，只依赖无障碍和亮屏。
 *
 * 读 SSID 需要定位权限（targetSdk<33），拿不到就返回 unknown，不影响切网；
 * 判断"到底连上没有"一律用 wlan0 有没有拿到内网 IP，这条不需要任何权限。
 */
public class WifiCtl {

    private static final String TAG = "LcdcWifi";

    private static WifiManager wm(Context c) {
        try {
            return (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        } catch (Throwable e) { return null; }
    }

    /** 某个网卡上的 IPv4，没有就空串 —— 这条不需要权限，最可靠 */
    public static String ipOf(String ifName) {
        try {
            NetworkInterface ni = NetworkInterface.getByName(ifName);
            if (ni == null) return "";
            Enumeration<InetAddress> en = ni.getInetAddresses();
            while (en.hasMoreElements()) {
                InetAddress a = en.nextElement();
                if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                    return a.getHostAddress();
                }
            }
        } catch (Throwable ignored) { }
        return "";
    }

    /** 当前所有拿到 IPv4 的网卡名，排查"到底挂在哪个网上"用 */
    public static List<String> activeIfaces() {
        List<String> out = new ArrayList<String>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) { out.add(ni.getName()); break; }
                }
            }
        } catch (Throwable ignored) { }
        return out;
    }

    public static JSONObject state(Context c) {
        JSONObject o = new JSONObject();
        try {
            WifiManager w = wm(c);
            boolean on = false;
            try { on = w != null && w.isWifiEnabled(); } catch (Throwable ignored) { }
            o.put("enabled", on);
            String ssid = "";
            try {
                if (w != null && w.getConnectionInfo() != null) {
                    ssid = String.valueOf(w.getConnectionInfo().getSSID());
                }
            } catch (Throwable e) { ssid = "err:" + e.getMessage(); }
            if (ssid != null) ssid = ssid.replace("\"", "");
            o.put("ssid", ssid == null ? "" : ssid);
            o.put("ip", ipOf("wlan0"));
            JSONArray arr = new JSONArray();
            for (String s : activeIfaces()) arr.put(s);
            o.put("ifaces", arr);
        } catch (Throwable e) {
            try { o.put("err", String.valueOf(e.getMessage())); } catch (Exception ignored) { }
        }
        return o;
    }

    /** 打开系统 WLAN 设置页（不是半屏面板，面板点不到列表） */
    public static boolean openWlanSettings(Context c) {
        try {
            Intent i = new Intent(Settings.ACTION_WIFI_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
            return true;
        } catch (Throwable e) {
            Log.e(TAG, "open settings fail", e);
            return false;
        }
    }

    /**
     * 打开 WLAN 页，把能看到的候选名字读回来。
     * 切网失败时靠它诊断"到底是名字不对，还是列表没加载出来"。
     */
    public static JSONObject scan(Context c, int waitMs) throws Exception {
        if (!openWlanSettings(c)) throw new Exception("打不开 WLAN 设置页");
        sleep(waitMs <= 0 ? 3000 : waitMs);
        AgentAccessibility acc = AgentAccessibility.get();
        JSONArray arr = new JSONArray();
        if (acc != null) {
            String js = acc.dumpTree(600, 30);
            if (js != null) {
                JSONObject o = new JSONObject(js);
                JSONArray ns = o.optJSONArray("nodes");
                for (int i = 0; ns != null && i < ns.length(); i++) {
                    JSONObject n = ns.optJSONObject(i);
                    if (n == null) continue;
                    String t = n.optString("t", "");
                    if (t.length() < 2 || t.length() > 32) continue;
                    if (t.equals("WLAN") || t.equals("Wi-Fi") || t.contains("可用")
                            || t.contains("已连接") || t.contains("设置") || t.contains("更多")
                            || t.contains("分享") || t.contains("添加") || t.contains("扫描")
                            || t.contains("打开") || t.contains("关闭")) continue;
                    JSONObject x = new JSONObject();
                    x.put("t", t);
                    x.put("b", n.optJSONArray("b"));
                    arr.put(x);
                }
            }
        }
        JSONObject o = new JSONObject();
        o.put("count", arr.length());
        o.put("items", arr);
        return o;
    }

    /** 切到指定 WiFi：开 WLAN 页 → 点 SSID → 填密码 → 点连接 → 等拿到 IP。全程只点页面。 */
    public static JSONObject connect(Context c, String ssid, String pwd, int waitMs) throws Exception {
        JSONObject o = new JSONObject();
        if (ssid == null || ssid.trim().isEmpty()) throw new Exception("ssid 为空");
        final AgentAccessibility acc = AgentAccessibility.get();
        if (acc == null) throw new IllegalStateException("无障碍未就绪，点不了设置页");

        String before = ipOf("wlan0");
        o.put("ip_before", before);
        o.put("ssid_target", ssid);

        if (!openWlanSettings(c)) throw new Exception("打不开 WLAN 设置页");
        sleep(1500);

        // WLAN 总开关没开就先开
        WifiManager w = wm(c);
        boolean on = false;
        try { on = w != null && w.isWifiEnabled(); } catch (Throwable ignored) { }
        if (!on) {
            o.put("turned_on", acc.tapText("WLAN", 0) || acc.tapText("WLAN 开关", 0)
                    || acc.tapText("无线局域网", 0));
            sleep(2500);
        }

        // 点目标 SSID：列表加载有先后，最多试 8 次；精确匹配不上再退到包含匹配（SSID 常带 -5G 后缀）
        boolean hit = false;
        String hitAs = "";
        for (int i = 0; i < 8 && !hit; i++) {
            hit = acc.tapText(ssid, 0);
            if (hit) hitAs = ssid;
            if (!hit) { hit = acc.tapContains(ssid); if (hit) hitAs = "contains:" + ssid; }
            if (!hit) {
                acc.swipe(500, 1300, 500, 700, 300);   // 往下翻找没在首屏的
                sleep(700);
            }
        }
        o.put("tapped", hit);
        o.put("hit_as", hitAs);
        if (!hit) {
            o.put("ok", false);
            o.put("err", "WLAN 列表里没看到 " + ssid);
            acc.back();
            return o;
        }
        sleep(1500);

        // 有密码框就填（已保存的网络不会再问）
        if (pwd != null && !pwd.isEmpty()) {
            boolean typed = acc.typeIntoFirstEdit(pwd);
            o.put("typed", typed);
            sleep(800);
        }

        // 各种 ROM 的按钮文案不一样，挨个试
        String[] btns = {"连接", "连结", "Connect", "确定", "保存"};
        String used = "";
        for (String b : btns) {
            if (acc.tapText(b, 0)) { used = b; break; }
        }
        o.put("button", used);
        sleep(2500);

        // 等 wlan0 拿到 IP；等待期反复回读，最长 waitMs
        int waited = 0;
        int step = 1000;
        String ip = "";
        while (waited < waitMs) {
            ip = ipOf("wlan0");
            if (!ip.isEmpty() && !ip.equals(before)) break;
            sleep(step);
            waited += step;
        }
        o.put("ip_after", ip);
        o.put("waited_ms", waited);
        o.put("ok", !ip.isEmpty() && !ip.equals(before));
        if (!o.optBoolean("ok")) o.put("err", "等了 " + waited + "ms 没拿到新 IP");
        o.put("state", state(c));
        return o;
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }
}
