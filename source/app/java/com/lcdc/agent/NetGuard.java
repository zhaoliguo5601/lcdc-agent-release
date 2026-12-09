package com.lcdc.agent;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.provider.Settings;
import android.util.Log;

/** 断网自救：按候选 SSID 依次尝试切网（走系统已保存密码，点一下就自动连） */
public class NetGuard {

    private static final String TAG = "LcdcNet";
    private static final String[] DEFAULT = {"LC_5G", "LC", "天恒", "二楼主"};

    private static volatile boolean online = true;
    private static volatile String state = "idle";
    private static volatile long lastSwitch = 0;
    private static Thread loop;
    private static volatile boolean run = false;

    public static String stateText() { return state + (online ? "/在线" : "/离线"); }

    private static String[] candidates(Context c) {
        SharedPreferences sp = c.getSharedPreferences("lcdc", Context.MODE_PRIVATE);
        String raw = sp.getString("netSSID", "");
        if (raw == null || raw.trim().isEmpty()) return DEFAULT;
        return raw.split(",");
    }

    public static void start(final Context c) {
        if (run) return;
        run = true;
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            cm.registerNetworkCallback(new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),
                    new ConnectivityManager.NetworkCallback() {
                        @Override public void onAvailable(Network n) { online = true; state = "在线"; }
                        @Override public void onLost(Network n) {
                            ConnectivityManager m = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
                            NetworkCapabilities cap = m.getNetworkCapabilities(m.getActiveNetwork());
                            online = cap != null && cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
                            state = online ? "在线" : "离线";
                        }
                    });
        } catch (Throwable e) { Log.w(TAG, "watch fail " + e.getMessage()); }

        loop = new Thread(new Runnable() {
            @Override public void run() {
                while (run) {
                    try {
                        if (!online) rescue(c);
                    } catch (Throwable e) { Log.w(TAG, "rescue fail " + e.getMessage()); }
                    sleep(20000);
                }
            }
        }, "net-guard");
        loop.setDaemon(true);
        loop.start();
        Log.i(TAG, "net guard started");
    }

    /** 依次试候选 SSID；每次切换后等 12 秒验证是否真的有网 */
    private static void rescue(Context c) {
        if (System.currentTimeMillis() - lastSwitch < 10 * 60 * 1000L) return; // 10 分钟冷却
        state = "切换中";
        String[] cands = candidates(c);
        AgentAccessibility acc = AgentAccessibility.get();
        if (acc == null) { state = "无手可用"; return; }
        try {
            Intent i = new Intent(Settings.ACTION_WIFI_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
            sleep(2500);
        } catch (Throwable e) {
            Log.w(TAG, "open wifi settings fail " + e.getMessage());
            state = "打不开设置";
            return;
        }
        for (String raw : cands) {
            String ssid = raw.trim();
            if (ssid.isEmpty()) continue;
            try {
                if (acc.tapText(ssid, 0)) {
                    state = "尝试 " + ssid;
                    sleep(12000);
                    if (hasInternet(c)) { state = "恢复 " + ssid; lastSwitch = System.currentTimeMillis(); return; }
                } else {
                    state = "未见 " + ssid;
                }
            } catch (Throwable e) { Log.w(TAG, "try " + ssid + " fail"); }
        }
        lastSwitch = System.currentTimeMillis();
        state = "切换失败";
    }

    private static boolean hasInternet(Context c) {
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkCapabilities cap = cm.getNetworkCapabilities(cm.getActiveNetwork());
            return cap != null && cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    && cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        } catch (Throwable e) { return false; }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }
}
