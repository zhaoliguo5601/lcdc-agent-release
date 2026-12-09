package com.lcdc.agent;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

/** 常驻服务：维护 WebSocket 长连接，断线指数退避重连，收命令交给 CmdRouter */
public class AgentService extends Service {

    private static final String TAG = "LcdcSvc";
    private static final String CH = "lcdc_agent";
    private static final long PING_MS = 15000L;
    private static final long STALE_MS = 45000L;
    private static AgentService sSelf;
    private static volatile boolean sAccReady = false;
    private Thread worker;
    private volatile boolean run = true;
    private WsClient ws;
    private PowerManager.WakeLock wl;
    private android.net.wifi.WifiManager.WifiLock wifiLock;
    private PowerManager.WakeLock screenLock;
    private int msgCount = 0;
    private ConnectivityManager.NetworkCallback netCb;
    private volatile boolean kicked = false;

    static String devName() {
        /* 身份必须先由机型派生，配置只做兜底：
           平板上若残留 dev=redmi（搬运/恢复备份常见），会在同网里冒充红米，
           红米那边就会看到"两个红米"，自检还会报「自指·假对端」。 */
        String m = android.os.Build.MODEL == null ? "" : android.os.Build.MODEL.toUpperCase();
        if (m.contains("MRX")) return "tablet";
        if (m.contains("RNC") || m.startsWith("2508")) return "redmi";
        if (m.contains("CTR-AL")) return "hand";
        Context c = sCtx;
        if (c != null) {
            String v = c.getSharedPreferences("lcdc", Context.MODE_PRIVATE).getString("dev", "");
            if (v != null && !v.trim().isEmpty()) return v.trim();
        }
        return "dev";
    }

    /** WiFi 一连上就立刻重连（不用等退避到 10s） */
    private void watchNetwork() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            netCb = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network n) { onNetUp("可用"); }
                @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities cap) {
                    if (cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                            && cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        onNetUp("WiFi 就绪");
                    }
                }
                @Override public void onLost(Network n) {
                    Log.i(TAG, "network lost → 主动断开重连");
                    kicked = true;
                    WsClient cur = ws;
                    if (cur != null) { try { cur.abort(); } catch (Throwable ignored) { } }
                }
            };
            cm.registerNetworkCallback(new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(), netCb);
            Log.i(TAG, "network watch on");
        } catch (Throwable e) { Log.w(TAG, "net watch fail " + e.getMessage()); }
    }

    private void onNetUp(String why) {
        Log.i(TAG, "网络事件 " + why + " → 立即重连");
        kicked = true;
        try { Peer.refresh(getApplicationContext()); } catch (Throwable ignored) { }
        notify("网络就绪 · 重连中");
    }

    private void sleepSmart(long ms) {
        long end = System.currentTimeMillis() + ms;
        while (run) {
            long left = end - System.currentTimeMillis();
            if (left <= 0) return;
            if (kicked) { kicked = false; return; }
            sleep(Math.min(200, left));
        }
    }

    private static Context sCtx;

    public static Context ctx() { return sCtx; }

    public static void onAccReady() { sAccReady = true; }

    /** 供 AccGuard 复位：系统可能静默掐掉无障碍，不能只置 true */
    public static void setAccReady(boolean v) { sAccReady = v; }

    static void warnAccessibilityOff() {
        AgentService s = sSelf;
        if (s == null) return;
        try {
            // 这条通知是「别的模块拉它一把」：点一下直接落到无障碍页，不用自己翻菜单
            NotificationManager nm = (NotificationManager) s.getSystemService(Context.NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel c = new NotificationChannel("acc", "无障碍看护", NotificationManager.IMPORTANCE_HIGH);
                c.setShowBadge(true);
                nm.createNotificationChannel(c);
            }
            android.app.PendingIntent pi = android.app.PendingIntent.getActivity(s, 90,
                    AccGuard.settingsIntent(),
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(s, "acc") : new Notification.Builder(s);
            nm.notify(1002, b.setContentTitle("无障碍被关闭 · 点我回去开")
                    .setContentText("红米能自愈，平板要手动点一次，点了就自动回绿")
                    .setSmallIcon(android.R.drawable.stat_notify_error)
                    .setAutoCancel(true).setContentIntent(pi).build());
        } catch (Throwable ignored) { }
        try { s.notify("无障碍已被系统关闭 · 点通知回去开启"); } catch (Throwable ignored) { }
    }

    /** 每 60s 核对一次无障碍，掉了先静默修，修不了就报 */
    private void startAccGuard() {
        Thread t = new Thread(() -> {
            while (run) {
                try { AccGuard.check(getApplicationContext()); }
                catch (Throwable e) { Log.w(TAG, "acc guard " + e.getMessage()); }
                sleep(60000);
            }
        }, "acc-guard");
        t.setDaemon(true);
        t.start();
    }

    public static boolean isRunning() { return sSelf != null; }

    /** 供自检判断：WS 是否真的活着（不是仅对象存在） */
    public static boolean wsAlive() { return sSelf != null && sSelf.ws != null && sSelf.ws.isAlive(); }

    public static volatile String lastError = null;

    /** 2=已连接（绿） 1=连上但无障碍未开（黄） 0=连接中（灰） -1=连不上（红） */
    public static int stateLevel() {
        if (sSelf == null) return 0;
        if (sSelf.ws != null && sSelf.ws.isAlive()) return sAccReady ? 2 : 1;
        if (lastError != null) return -1;
        return 0;
    }

    public static String channelText() {
        if (sSelf == null) return "未启动";
        if (sSelf.ws != null && sSelf.ws.isAlive()) return "WS 长连接";
        return "WS 重连中";
    }

    /** 重连一次：改完地址/令牌后点按钮，必须真的重来 */
    /** 保持亮屏开关变化后立即生效（不需要重启服务） */
    public static void refreshScreenLock() {
        if (sSelf != null) sSelf.applyScreenLock();
    }

    /** 只重连，不重启服务：踢一下当前 WS，loop 自己重连（不断前台、不掉锁） */
    public static void reconnectNow() {
        AgentService s = sSelf;
        // 服务还在但 loop 线程已经退出（重启竞态的残局）→ 直接整体重启，否则点了没反应
        if (s == null || s.worker == null || !s.worker.isAlive()) {
            if (sCtx != null) restart(sCtx);
            return;
        }
        s.kicked = true;
        WsClient cur = s.ws;
        if (cur != null) {
            try { cur.abort(); } catch (Throwable ignored) { }
        }
    }

    /**
     * 真重启：换端点/换令牌后必须整体重来。
     * 老写法 stopSelf() 紧接 start() 会和系统销毁流程抢跑，
     * 结果是"服务还活着但 loop 已退出"，表现成永远连不上。这里改成先停、延迟再起。
     */
    public static void restart(Context c) {
        final Context app = c.getApplicationContext();
        Intent i = new Intent(app, AgentService.class);
        try { app.stopService(i); } catch (Throwable ignored) { }
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() { start(app); }
        }, 700);
    }

    public static String stateText() {
        if (sSelf == null) return "服务未启动";
        if (sAccReady && sSelf.ws != null && sSelf.ws.isAlive()) return "已连接 · 无障碍就绪";
        if (sSelf.ws != null && sSelf.ws.isAlive()) return "已连接 · 无障碍未开";
        return "连接中…";
    }

    @Override
    public void onCreate() {
        super.onCreate();
        com.lcdc.agent.Probe.start(this);   // 守护常驻起来就把探活闹钟排好
        sSelf = this;
        sCtx = getApplicationContext();
        android.app.Notification n0 = buildNotif("正在连接…");
        if (Build.VERSION.SDK_INT >= 29) {
            int type = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    | android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
            if (Build.VERSION.SDK_INT >= 30) {
                type |= android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
            }
            try {
                startForeground(1001, n0, type);
            } catch (Throwable e) {
                startForeground(1001, n0);   // 老 ROM 不认类型参数，退回两参
            }
        } else {
            startForeground(1001, n0);
        }
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lcdc:agent");
        wl.acquire();
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                    getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            wifiLock = wm.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "lcdc:wifi");
            wifiLock.setReferenceCounted(false);
            wifiLock.acquire();
        } catch (Throwable e) { Log.w(TAG, "wifi lock fail " + e.getMessage()); }
        applyScreenLock();
        run = true;
        // 被动监听模式：云端经隧道进来直接发命令（端口固定，比出站 WS 更稳）
        String tok = getSharedPreferences("lcdc", MODE_PRIVATE).getString("token", MainActivity.DEFAULT_TOKEN);
        TcpServer.start(this, tok);
        // 通道/能力已移交「立橙数据中心」：守护只留探活+救援，避免抢同一个蓝牙 SPP UUID / 8899 端口
        // Peer.start(this, devName(), 8899);
        watchNetwork();
        startAccGuard();
        // NetGuard.start(this);   // 网络自切归数据中心
        // BtBridge.start(this);   // 蓝牙握手归数据中心（守护抢着监听会让新端连得上没回包）
        Watchdog.start(this);
        worker = new Thread(this::loop, "agent-loop");
        worker.start();
    }

    /**
     * 端点里可能残留别的设备身份（?dev=xxx 是手工填地址时带进来的）。
     * 用保存的旧值时会把"红米"连成"平板"，云端从此对着错的那台发命令。
     * 这里每轮连接前都强制改回本机真实身份。
     */
    private static String fixDev(String u) {
        if (u == null || u.isEmpty()) return u;
        String me = devName();
        if (u.contains("dev=")) return u.replaceAll("dev=[^&]*", "dev=" + me);
        if (u.contains("?")) return u + "&dev=" + me;
        return u;
    }

    private void loop() {
        int backoff = 1000;
        int which = 0;   // 0=主端点 1=备端点，连不上就换
        while (run) {
            SharedPreferences sp = getSharedPreferences("lcdc", MODE_PRIVATE);
            String[] urls = new String[]{
                    sp.getString("url", MainActivity.defaultUrl()),
                    sp.getString("url2", "")};
            String token = sp.getString("token", MainActivity.DEFAULT_TOKEN);
            if (urls[0].isEmpty() && urls[1].isEmpty()) { sleep(3000); continue; }
            if (urls[which].isEmpty()) which = (which + 1) % 2;
            String url = fixDev(urls[which]);
            try {
                ws = new WsClient(url, token);
                ws.connect();
                backoff = 1000;
                lastError = null;
                notify(Runtime.brief(which == 0 ? "WS 主" : "WS 备"));
                Log.i(TAG, "connected " + url);
                ws.startReader(new WsClient.Listener() {
                    public void onMessage(String text) {
                        String reply = CmdRouter.handle(text);
                        if (reply != null) {
                            try { if (ws != null) ws.sendText(reply); } catch (Exception e) { Log.w(TAG, "send fail"); }
                        }
                        if (++msgCount % 3 == 0) AgentService.this.notify(Runtime.brief(channelText()));
                    }
                    public void onClosed(String why) { Log.i(TAG, "closed: " + why); }
                });
                // 心跳：15s 一次 ping，45s 无任何入站帧判为半开连接，主动断开重连
                long lastPing = System.currentTimeMillis();
                while (run && ws.isAlive()) {
                    long now = System.currentTimeMillis();
                    if (now - lastPing >= PING_MS) {
                        try { ws.sendPing(); lastPing = now; }
                        catch (Exception e) { Log.w(TAG, "ping fail: " + e.getMessage()); break; }
                    }
                    if (ws.inboundAge() > STALE_MS) {
                        Log.w(TAG, "heartbeat stale " + ws.inboundAge() + "ms → reconnect");
                        try { ws.abort(); } catch (Throwable ignored) { }
                        break;
                    }
                    sleepSmart(500);
                }
            } catch (Exception e) {
                Log.w(TAG, "connect fail: " + e.getMessage());
                lastError = e.getMessage();
                notify("连接失败 · " + e.getMessage());
                which = (which + 1) % 2;
            }
            if (!run) break;
            sleepSmart(backoff);
            backoff = Math.min(backoff * 2, 10000);
        }
    }

    /** 巡检时保持亮屏（防止 MIUI 熄屏后冻结后台） */
    private void applyScreenLock() {
        boolean keep = getSharedPreferences("lcdc", MODE_PRIVATE).getBoolean("keepScreen", false);
        try {
            if (keep) {
                if (screenLock == null) {
                    PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                    screenLock = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "lcdc:screen");
                }
                if (!screenLock.isHeld()) screenLock.acquire();
            } else if (screenLock != null && screenLock.isHeld()) {
                screenLock.release();
            }
        } catch (Throwable e) {
            Log.w(TAG, "screen lock fail " + e.getMessage());
        }
    }

    private void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    private void notify(String s) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.notify(1001, buildNotif(s));
    }

    private Notification buildNotif(String s) {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel c = new NotificationChannel(CH, "立橙守护", NotificationManager.IMPORTANCE_LOW);
            c.setShowBadge(false);
            ((NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE)).createNotificationChannel(c);
        }
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CH) : new Notification.Builder(this);
        return b.setContentTitle("立橙守护").setContentText(s)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setOngoing(true).build();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        run = false;
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null && netCb != null) cm.unregisterNetworkCallback(netCb);
        } catch (Throwable ignored) { }
        if (ws != null) ws.close();
        if (wl != null && wl.isHeld()) wl.release();
        try { if (screenLock != null && screenLock.isHeld()) screenLock.release(); } catch (Throwable ignored) { }
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Throwable ignored) { }
        sSelf = null;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    public static void start(Context ctx) {
        Intent i = new Intent(ctx, AgentService.class);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i); else ctx.startService(i);
    }
}
