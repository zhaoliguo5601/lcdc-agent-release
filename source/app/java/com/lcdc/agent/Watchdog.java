package com.lcdc.agent;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 模块看门狗：端到端自检互拉的那根主轴。
 *
 * 三层梯度：
 *   1) 本机自修   —— 无障碍静默写回、WS 断线重连、发现重扫
 *   2) 内部互拉   —— 修好根之后，把依赖它的模块立刻重算（根是无障碍）
 *   3) 端到端互拉 —— 本机修不了就交给蓝牙对端（这里只登记待办，动作由指令触发）
 *
 * 40 秒一轮，开机即跑第一轮。它不弹窗、不打扰，只在状态里留下痕迹。
 */
public class Watchdog {

    private static final String TAG = "LcdcWatch";
    private static final long PERIOD_MS = 40000L;

    static volatile boolean run = false;
    static volatile long lastRoundAt = 0;
    static volatile int rounds = 0;
    static volatile String lastFix = "";
    static volatile String rootCause = "";
    static volatile JSONObject lastReport = null;

    public static void start(final Context c) {
        if (run) return;
        run = true;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                // 开机先歇 12 秒：让系统把无障碍、网络这些底层先拉起来，别抢跑误判
                sleep(12000);
                while (run) {
                    try { runOnce(c); } catch (Throwable e) { Log.w(TAG, "round fail " + e.getMessage()); }
                    sleep(PERIOD_MS);
                }
            }
        }, "lcdc-watchdog");
        t.setDaemon(true);
        t.start();
        Log.i(TAG, "watchdog started");
    }

    public static void runOnce(Context c) {
        rounds++;
        lastRoundAt = System.currentTimeMillis();
        JSONArray fixed = new JSONArray();
        StringBuilder root = new StringBuilder();

        // ---- 根：无障碍。它倒了，下游全是废的 ----
        boolean accOk = null != AgentAccessibility.get() && AccGuard.isSelfEnabled(c);
        if (!accOk) {
            if (AccGuard.trySilentEnable(c)) {
                sleep(400);
                accOk = null != AgentAccessibility.get() && AccGuard.isSelfEnabled(c);
                if (accOk) { fixed.put("无障碍已静默写回"); lastFix = "无障碍"; }
            }
        }
        if (!accOk) root.append("无障碍");

        // ---- 脑：WS ----
        boolean wsOk = AgentService.wsAlive();
        if (!wsOk) {
            // 心跳线程自己会重连；这里只在长时间没上来时踢一脚，避免和它抢
            if (AgentService.stateLevel() <= 0) {
                AgentService.restart(c);
                fixed.put("WS 已触发重连");
            }
        }

        // ---- 眼二：截图（依赖根） ----
        boolean capOk = ScreenCap.isReady();
        if (!capOk && !accOk) {
            // 没有无障碍连授权框都点不了，只能挂待办等前台弹，别在这儿死循环
            root.append(root.length() == 0 ? "" : "·").append("截图待授权");
        }

        // ---- 同网发现：WS 一通就重扫，避免开机时 mDNS 没起来 ----
        if (wsOk && Peer.PEERS.isEmpty()) {
            try { Peer.refresh(c); fixed.put("局域网发现已重扫"); } catch (Throwable ignored) { }
        }

        // ---- 蓝牙：不看网络，只看权限和配对 ----
        if (!BtBridge.connected()) {
            if (Build_info.sdk() >= 31 && !BtBridge.hasPerm(c)) {
                root.append(root.length() == 0 ? "" : "·").append("蓝牙待授权");
            }
        }

        rootCause = root.toString();
        JSONObject o = new JSONObject();
        try {
            o.put("rounds", rounds);
            o.put("at", lastRoundAt);
            o.put("acc", accOk);
            o.put("ws", wsOk);
            o.put("cap", capOk);
            o.put("peer", Peer.PEERS.size());
            o.put("bt", BtBridge.connected());
            o.put("net", NetGuard.stateText());
            o.put("lastFix", lastFix);
            o.put("rootCause", rootCause);
            o.put("fixed", fixed);
            o.put("caps", Caps.json(c));
            lastReport = o;
        } catch (Exception ignored) { }
    }

    public static JSONObject report() {
        if (lastReport != null) return lastReport;
        JSONObject o = new JSONObject();
        try {
            o.put("rounds", rounds);
            o.put("at", lastRoundAt);
            o.put("warming", true);
        } catch (Exception ignored) { }
        return o;
    }

    /** 给 Caps 用：自检这一项算"看门狗在跑且上一轮没揪出根因" */
    public static boolean healthy() {
        return rounds > 0 && (rootCause == null || rootCause.isEmpty());
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    /** 避免为了一个 SDK 号去引 Build，单独隔一层 */
    static class Build_info {
        static int sdk() { return android.os.Build.VERSION.SDK_INT; }
    }
}
