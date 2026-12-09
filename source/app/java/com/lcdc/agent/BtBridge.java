package com.lcdc.agent;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 蓝牙互拉：RFCOMM 传命令，不动 IP 层。
 *
 * 三条硬规则（都是踩过的坑）：
 * 1) Android 12+ 拿不到 BLUETOOTH_CONNECT 时，getBondedDevices() 会静默抛 SecurityException，
 *    表现就是"两台都显示等待对端"，所以启动前先查权限并把原因写进 state。
 * 2) 两端都当 client 会同时连上，一条命令会被执行两遍。按名字排序定主从：
 *    selfName 字典序小的当 client，另一台只守 server。
 * 3) 名字匹配不可靠（有的 ROM getName() 直接给 null），所以先按"已配对里唯一一台"兜底，
 *    再退到名字关键词。
 */
public class BtBridge {

    private static final String TAG = "LcdcBt";
    private static final UUID SPP = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    private static final String SVC = "lcdc-agent";

    private static volatile String state = "off";
    private static volatile String lastErr = "";
    private static volatile String peerName = "";
    private static volatile boolean run = false;
    private static volatile BluetoothSocket active;

    /** 主动下发的在途请求：id → 是否还在等；收到同 id 的回包就投递到这里 */
    private static final java.util.Map<String, Boolean> awaiting =
            java.util.Collections.synchronizedMap(new java.util.HashMap<String, Boolean>());
    private static final java.util.Map<String, String> replies =
            java.util.Collections.synchronizedMap(new java.util.HashMap<String, String>());
    private static final Object sendLock = new Object();

    /**
     * 主动经蓝牙给对端下一条命令，等它回包。
     * 断网时这是唯一的进线：IP 全没了，蓝牙还在。
     */
    public static String send(String line, int timeoutMs) throws Exception {
        BluetoothSocket s = active;
        if (s == null || !s.isConnected()) throw new IllegalStateException("蓝牙未连接，切不了");
        String id = "";
        try { id = new JSONObject(line).optString("id", ""); } catch (Exception ignored) { }
        if (id.isEmpty()) throw new IllegalArgumentException("命令缺 id");
        synchronized (sendLock) {
            awaiting.put(id, Boolean.TRUE);
            try {
                OutputStream out = s.getOutputStream();
                out.write((line + "\n").getBytes("UTF-8"));
                out.flush();
                long t0 = System.currentTimeMillis();
                while (System.currentTimeMillis() - t0 < timeoutMs) {
                    String r = replies.remove(id);
                    if (r != null) return r;
                    sleep(120);
                }
                throw new Exception("对端 " + timeoutMs + "ms 没回");
            } finally {
                awaiting.remove(id);
                replies.remove(id);
            }
        }
    }


    public static String stateText() { return state; }

    public static boolean connected() { return active != null && active.isConnected(); }

    public static void start(final Context c) {
        if (run) return;
        run = true;
        state = "启动中";
        Thread t = new Thread(new Runnable() {
            @Override public void run() { serverLoop(c); }
        }, "bt-server");
        t.setDaemon(true);
        t.start();
        Thread t2 = new Thread(new Runnable() {
            @Override public void run() { clientLoop(c); }
        }, "bt-client");
        t2.setDaemon(true);
        t2.start();
        Log.i(TAG, "bt bridge started");
    }

    /** 权限没给、蓝牙没开、没配对，都在这儿说清楚，不闷着 */
    public static JSONObject diag(Context c) {
        JSONObject o = new JSONObject();
        try {
            BluetoothAdapter ad = adapter();
            o.put("state", state);
            o.put("connected", connected());
            o.put("peer", peerName);
            o.put("lastErr", lastErr);
            o.put("adapter", ad != null);
            boolean on = false;
            try { on = ad != null && ad.isEnabled(); } catch (Throwable ignored) { }
            o.put("enabled", on);

            boolean perm = hasConnectPerm(c);
            o.put("perm", perm);
            o.put("sdk", Build.VERSION.SDK_INT);

            JSONArray arr = new JSONArray();
            if (on && perm) {
                Set<BluetoothDevice> bonded = null;
                try { bonded = ad.getBondedDevices(); } catch (Throwable e) { lastErr = "getBonded:" + e.getMessage(); }
                if (bonded != null) {
                    for (BluetoothDevice d : bonded) {
                        JSONObject x = new JSONObject();
                        String nm = "";
                        try { nm = d.getName(); } catch (Throwable ignored) { }
                        x.put("name", nm == null ? "" : nm);
                        try { x.put("addr", d.getAddress()); } catch (Throwable ignored) { }
                        arr.put(x);
                    }
                }
            }
            o.put("bonded", arr);
            o.put("role", role());
            o.put("pinned", pinnedMac(c));
        } catch (Throwable e) {
            try { o.put("err", String.valueOf(e.getMessage())); } catch (Exception ignored) { }
        }
        return o;
    }

    public static boolean hasPerm(Context c) { return hasConnectPerm(c); }


    /** 改了钉住的 MAC 之后，把现有连接断掉，立刻按新目标重连 */
    public static void resetPair() {
        try {
            if (active != null) { try { active.close(); } catch (Throwable ignored) { } }
        } catch (Throwable ignored) { }
        active = null;
        state = "换目标重连";
        lastErr = "";
    }

    private static boolean hasConnectPerm(Context c) {
        if (Build.VERSION.SDK_INT < 31) return true;
        return c.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED;
    }

    private static BluetoothAdapter adapter() {
        try { return BluetoothAdapter.getDefaultAdapter(); } catch (Throwable e) { return null; }
    }

    /** 本机名：平板 tablet，红米 redmi —— 字典序 tablet > redmi，所以红米当 client */
    private static String selfName() {
        return AgentService.devName();
    }

    /** 对端名字候选：系统改名、华为改成"立橙…MatePad"都认，别吊死在一个词上 */
    private static String[] peerKeywords() {
        return "tablet".equals(selfName())
                ? new String[]{"REDMI", "15R", "POCO"}
                : new String[]{"MRX", "MATEPAD", "立橙", "HUAWEI"};
    }

    /** 耳机、音箱混在已配对里，不能当对端 */
    private static boolean isAudioGear(String nm) {
        String u = nm == null ? "" : nm.toUpperCase();
        return u.contains("EARBUDS") || u.contains("BUDS") || u.contains("AIRPODS")
                || u.contains("耳机") || u.contains("HEADPHONE") || u.contains("音箱")
                || u.contains("SPEAKER");
    }

    private static String role() {
        return "client".equals(myRole()) ? "发起方" : "守方";
    }

    /** tablet 只守、redmi 只连：红米名字字典序更小，固定由它发起，避免双连重复执行 */
    private static String myRole() {
        return "tablet".equals(selfName()) ? "server" : "client";
    }

    /** Android 12+ 没有 BLUETOOTH_CONNECT 时 getAddress() 返回 02:00:00:00:00:00，钉住就是死结 */
    static boolean isFakeMac(String m) {
        return m == null || m.trim().isEmpty()
                || m.trim().equalsIgnoreCase("02:00:00:00:00:00");
    }

    /** 钉住的 MAC：名字会变、ROM 会藏，地址不会 */
    static String pinnedMac(Context c) {
        try {
            String v = c.getSharedPreferences("lcdc", Context.MODE_PRIVATE).getString("btPeerMac", "");
            return isFakeMac(v) ? "" : v;
        } catch (Throwable e) { return ""; }
    }

    /** 从已配对里挑对端：钉了 MAC 就认 MAC，没钉先按名字，再退到"只有一台就认它" */
    private static BluetoothDevice pickPeer(BluetoothAdapter ad, Context c) {
        if (!hasConnectPerm(c)) {
            lastErr = "缺蓝牙权限 BLUETOOTH_CONNECT";
            return null;
        }
        Set<BluetoothDevice> bonded;
        try { bonded = ad.getBondedDevices(); } catch (Throwable e) {
            lastErr = "读取配对失败:" + e.getMessage();
            return null;
        }
        if (bonded == null || bonded.isEmpty()) {
            lastErr = "没有已配对设备";
            return null;
        }
        List<BluetoothDevice> list = new ArrayList<BluetoothDevice>(bonded);

        // ① 钉住的 MAC 优先
        String pin = pinnedMac(c).toUpperCase();
        if (!pin.isEmpty()) {
            for (BluetoothDevice d : list) {
                String a = "";
                try { a = d.getAddress(); } catch (Throwable ignored) { }
                if (a != null && a.equalsIgnoreCase(pin)) {
                    lastErr = "";
                    return d;
                }
            }
            lastErr = "钉住的 " + pin + " 不在已配对里";
            return null;
        }

        // ② 名字关键词（多候选，跳过耳机音箱）
        String[] kws = peerKeywords();
        for (String kw : kws) {
            for (BluetoothDevice d : list) {
                String nm = "";
                try { nm = d.getName(); } catch (Throwable ignored) { }
                if (nm != null && !isAudioGear(nm) && nm.toUpperCase().contains(kw)) return d;
            }
        }

        // ③ 退路：剔掉音频设备后只剩一台，就是它
        List<BluetoothDevice> cand = new ArrayList<BluetoothDevice>();
        for (BluetoothDevice d : list) {
            String nm = "";
            try { nm = d.getName(); } catch (Throwable ignored) { }
            if (!isAudioGear(nm)) cand.add(d);
        }
        if (cand.size() == 1) return cand.get(0);
        lastErr = "已配对 " + list.size() + " 台（非音频 " + cand.size()
                + " 台），没认出对端，可钉 MAC";
        return null;
    }

    private static void serverLoop(Context c) {
        if (!"server".equals(myRole())) { state = "守方待命"; return; }
        BluetoothAdapter ad = adapter();
        if (ad == null) { state = "无蓝牙硬件"; return; }
        if (!hasConnectPerm(c)) { state = "缺蓝牙权限"; return; }
        while (run) {
            BluetoothServerSocket ss = null;
            try {
                ss = ad.listenUsingRfcommWithServiceRecord(SVC, SPP);
                state = "守方等连接";
                BluetoothSocket s = ss.accept();
                if (s != null) {
                    try { peerName = s.getRemoteDevice().getName(); } catch (Throwable ignored) { }
                    state = "被连上";
                    lastErr = "";
                    pump(c, s);
                }
            } catch (Throwable e) {
                lastErr = "server:" + e.getMessage();
                Log.w(TAG, "server " + e.getMessage());
                sleep(5000);
            } finally {
                try { if (ss != null) ss.close(); } catch (Throwable ignored) { }
            }
        }
    }

    private static void clientLoop(Context c) {
        if (!"client".equals(myRole())) { return; }
        while (run) {
            if (connected()) { sleep(3000); continue; }
            BluetoothAdapter ad = adapter();
            if (ad == null) { state = "无蓝牙硬件"; sleep(10000); continue; }
            boolean on = false;
            try { on = ad.isEnabled(); } catch (Throwable ignored) { }
            if (!on) { state = "蓝牙未开"; sleep(8000); continue; }
            if (!hasConnectPerm(c)) { state = "缺蓝牙权限"; sleep(8000); continue; }

            BluetoothDevice d = pickPeer(ad, c);
            if (d == null) { state = "等待对端"; sleep(10000); continue; }

            BluetoothSocket s = null;
            try {
                s = d.createRfcommSocketToServiceRecord(SPP);
                s.connect();
                String nm = "";
                try { nm = d.getName(); } catch (Throwable ignored) { }
                peerName = nm == null ? "" : nm;
                state = "已连 " + peerName;
                lastErr = "";
                Log.i(TAG, "connected to " + peerName);
                pump(c, s);
            } catch (Throwable e) {
                lastErr = "connect:" + e.getMessage();
                state = "连接失败";
                Log.w(TAG, "connect fail: " + e.getMessage());
                try { if (s != null) s.close(); } catch (Throwable ignored) { }
                sleep(6000);
            }
        }
    }

    /** 本机身份证：握手时递过去，让对方认住我 */
    private static String idCard() {
        String mac = "";
        try {
            BluetoothAdapter ad = adapter();
            if (ad != null) mac = ad.getAddress();
        } catch (Throwable ignored) { }
        JSONObject o = new JSONObject();
        try {
            o.put("dev", AgentService.devName());
            o.put("model", android.os.Build.MODEL);
            o.put("mac", mac == null ? "" : mac);
            o.put("name", android.os.Build.MODEL + " · " + AgentService.devName());
        } catch (Exception ignored) { }
        return "{\"cmd\":\"bt.hello\",\"id\":\"hello\",\"params\":" + o.toString() + "}";
    }

    /**
     * 双向握手：两端各递一张身份证，收到就记住对方的 MAC。
     * 这样"他认识他、他也认识他"，下次不用猜名字，也不会误连耳机。
     * 5 秒内握不上就放弃这次连接，交给下一轮。
     */
    private static boolean handshake(Context c, BufferedReader in, OutputStream out) {
        final String mine = idCard();
        try {
            out.write((mine + "\n").getBytes("UTF-8"));
            out.flush();
        } catch (Throwable e) {
            lastErr = "hello 发送失败:" + e.getMessage();
            return false;
        }
        final String[] got = new String[1];
        final Object lock = new Object();
        Thread rd = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String line = in.readLine();
                    synchronized (lock) { got[0] = line; lock.notifyAll(); }
                } catch (Throwable ignored) {
                    synchronized (lock) { lock.notifyAll(); }
                }
            }
        }, "bt-hello");
        rd.setDaemon(true);
        rd.start();
        synchronized (lock) {
            try { lock.wait(5000); } catch (InterruptedException ignored) { }
        }
        String line = got[0];
        if (line == null) { lastErr = "握手超时，对端没应"; return false; }
        try {
            JSONObject o = new JSONObject(line);
            if (!"bt.hello".equals(o.optString("cmd"))) { lastErr = "对端不是立橙端"; return false; }
            JSONObject p = o.optJSONObject("params");
            if (p == null) { lastErr = "握手内容为空"; return false; }
            String dev = p.optString("dev", "");
            String mac = p.optString("mac", "");
            String name = p.optString("name", p.optString("model", ""));
            if (dev.isEmpty() || dev.equals(AgentService.devName())) {
                lastErr = "对端身份可疑:" + dev;
                return false;
            }
            // 互认：把对方的 MAC 钉住，下次直接连它（假地址不钉，否则永远配不上）
            android.content.SharedPreferences.Editor ed = c.getSharedPreferences("lcdc", Context.MODE_PRIVATE).edit()
                    .putString("btPeerDev", dev);
            if (!isFakeMac(mac)) ed.putString("btPeerMac", mac.trim().toUpperCase());
            ed.apply();
            peerName = name;
            lastErr = "";
            Log.i(TAG, "握手成功 peer=" + dev + " " + name + " " + mac);
            return true;
        } catch (Throwable e) {
            lastErr = "握手解析失败:" + e.getMessage();
            return false;
        }
    }

    /** 读行 → 交给 CmdRouter → 回写；进线一律校验来源命令，别的什么也不做 */
    private static void pump(Context c, BluetoothSocket s) {
        active = s;
        BufferedReader in = null;
        OutputStream out = null;
        try {
            in = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8"));
            out = s.getOutputStream();

            // 先握手，握不上就别进命令循环，免得把陌生设备当自己人
            if (!handshake(c, in, out)) {
                state = "握手失败";
                try { s.close(); } catch (Throwable ignored) { }
                return;
            }
            state = "已连 " + peerName;

            String line;
            while (run && (line = in.readLine()) != null) {
                // 先看是不是我这边发出去的命令的回包：是就投递，别再当命令执行一遍
                String rid = "";
                try { rid = new JSONObject(line).optString("id", ""); } catch (Exception ignored) { }
                if (!rid.isEmpty() && awaiting.remove(rid) != null) {
                    replies.put(rid, line);
                    continue;
                }
                String reply = CmdRouter.handle(line);
                if (reply != null) {
                    out.write((reply + "\n").getBytes("UTF-8"));
                    out.flush();
                }
            }
        } catch (Throwable e) {
            lastErr = "pump:" + e.getMessage();
            Log.w(TAG, "pump end " + e.getMessage());
        } finally {
            active = null;
            state = "断开";
            try { if (in != null) in.close(); } catch (Throwable ignored) { }
            try { if (s != null) s.close(); } catch (Throwable ignored) { }
        }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }
}
