package com.lcdc.agent;

import android.content.Context;
import android.bluetooth.BluetoothAdapter;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** 命令路由：只认白名单里的命令，业务逻辑一律不写在这里 */
public class CmdRouter {

    private static final String TAG = "LcdcCmd";
    public static final List<String> ALLOWED = Arrays.asList(
            "ping", "ui.dump", "ui.tap", "ui.tapText", "ui.swipe", "ui.back",
            "ui.recents", "ui.hold", "ui.swipeHold", "ocr.scan", "ocr.state",
            "app.launch", "app.current", "input.text", "screen.info",
            "screen.capture", "screen.capinfo",
            "app.version", "app.update", "peer.list", "peer.install", "hw.pwd",
            "audio.say", "audio.stop", "audio.state", "audio.record", "audio.play",
            "acc.state", "selfcheck", "caps", "watch.state", "net.state", "bt.state", "bt.enable",
            "sonic.say", "sonic.listen", "sonic.ping", "sonic.loop", "sonic.state", "sonic.selftest",
            "wifi.state", "wifi.connect", "wifi.scan", "bt.send");

    public static String handle(String raw) {
        long t0 = System.currentTimeMillis();
        JSONObject req;
        try { req = new JSONObject(raw); } catch (Exception e) { return null; }
        String id = req.optString("id", "");
        String cmd = req.optString("cmd", "");
        JSONObject p = req.optJSONObject("params");
        if (p == null) p = new JSONObject();

        JSONObject res = new JSONObject();
        try {
            res.put("id", id);
            res.put("cmd", cmd);
            if (!ALLOWED.contains(cmd)) {
                res.put("ok", false); res.put("err", "command not allowed: " + cmd);
            } else {
                Object data = exec(cmd, p);
                res.put("ok", true);
                if (data != null) res.put("data", data);
                AgentAccessibility acc = AgentAccessibility.get();
                if (acc != null) res.put("pkg_after", acc.currentPkg());
            }
        } catch (Throwable e) {
            Log.e(TAG, "exec fail " + cmd, e);
            try { res.put("ok", false); res.put("err", String.valueOf(e.getMessage())); } catch (Exception ignored) { }
        }
        try { res.put("cost_ms", System.currentTimeMillis() - t0); } catch (Exception ignored) { }
        try {
            Runtime.record(cmd, res.optBoolean("ok", false), res.optLong("cost_ms", 0), res.optString("err", ""));
        } catch (Throwable ignored) { }
        return res.toString();
    }

    private static Object exec(String cmd, JSONObject p) throws Exception {
        AgentAccessibility acc = AgentAccessibility.get();
        switch (cmd) {
            case "ping":
                return System.currentTimeMillis();
            case "app.version": {
                JSONObject o = new JSONObject();
                Context c = AgentService.ctx();
                o.put("version", c == null ? "?" : Updater.version(c));
                o.put("apkUrl", c == null ? "" : c.getSharedPreferences("lcdc", 0).getString("apkUrl", ""));
                return o;
            }
            case "app.update": {
                final Context c = AgentService.ctx();
                JSONObject o = new JSONObject();
                if (c == null) { o.put("queued", false); return o; }
                final String url = p.optString("url", "");
                final String md5 = p.optString("md5", "");
                if (!url.isEmpty()) c.getSharedPreferences("lcdc", 0).edit().putString("apkUrl", url).apply();
                final String useUrl = url.isEmpty()
                        ? c.getSharedPreferences("lcdc", 0).getString("apkUrl", "") : url;
                if (useUrl.isEmpty()) { o.put("queued", false); o.put("err", "没有下发 APK 地址"); return o; }
                o.put("queued", true);
                o.put("url", useUrl);
                new Thread(new Runnable() {
                    @Override public void run() {
                        try {
                            String sz = Updater.download(c, useUrl, md5);
                            String st = Updater.install(c);
                            Runtime.record("app.update", true, 0, sz + " " + st);
                            Log.i("LcdcCmd", "update " + sz + " " + st);
                        } catch (Throwable e) {
                            Runtime.record("app.update", false, 0, String.valueOf(e.getMessage()));
                            Log.e("LcdcCmd", "update fail", e);
                        }
                    }
                }).start();
                return o;
            }
            case "peer.list":
                return Peer.list();
            case "hw.pwd": {
                Context c = AgentService.ctx();
                JSONObject o = new JSONObject();
                String pwd = p.optString("pwd", "");
                if (c == null) { o.put("ok", false); return o; }
                if (pwd.isEmpty()) {
                    c.getSharedPreferences("lcdc", 0).edit().remove("hwPwd").apply();
                    o.put("cleared", true);
                } else {
                    String enc = android.util.Base64.encodeToString(
                            pwd.getBytes("UTF-8"), android.util.Base64.NO_WRAP);
                    c.getSharedPreferences("lcdc", 0).edit().putString("hwPwd", enc).apply();
                    o.put("len", pwd.length());
                }
                return o;
            }
            case "audio.say": {
                Context c = AgentService.ctx();
                if (c == null) throw new Exception("no ctx");
                return AudioUtil.say(c, p.optString("text", ""), p.optInt("vol", 80));
            }
            case "audio.stop": {
                Context c = AgentService.ctx();
                if (c != null) { AudioUtil.stop(c); AudioUtil.stopPlayback(); }
                return true;
            }
            case "audio.state": {
                Context c = AgentService.ctx();
                if (c == null) throw new Exception("no ctx");
                return AudioUtil.state(c);
            }
            case "audio.play": {
                Context c = AgentService.ctx();
                if (c == null) throw new Exception("no ctx");
                String b64 = p.optString("b64", "");
                if (b64.isEmpty()) throw new Exception("b64 为空");
                byte[] data = Base64.decode(b64, Base64.NO_WRAP);
                return AudioUtil.play(c, data, p.optString("fmt", "mp3"), p.optInt("vol", 85));
            }
            case "audio.record": {
                Context c = AgentService.ctx();
                if (c == null) throw new Exception("no ctx");
                JSONObject o = new JSONObject();
                if (c.checkSelfPermission("android.permission.RECORD_AUDIO")
                        != PackageManager.PERMISSION_GRANTED) {
                    try {
                        Intent it = new Intent(c, MainActivity.class);
                        it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        c.startActivity(it);
                    } catch (Throwable ignored) { }
                    o.put("need_permission", true);
                    o.put("err", "需要录音权限，已拉起界面，请点允许");
                    return o;
                }
                long t0 = System.currentTimeMillis();
                int ms = p.optInt("ms", 5000);
                boolean voice = p.optBoolean("voice", true);
                File f = AudioUtil.record(c, ms, voice);
                o.put("record_ms", ms);
                o.put("real_ms", System.currentTimeMillis() - t0);
                o.put("bytes", f.length());
                if ("file".equals(p.optString("fmt", "b64"))) {
                    o.put("path", f.getAbsolutePath());
                } else {
                    o.put("b64", Base64.encodeToString(readBytes(f), Base64.NO_WRAP));
                    o.put("type", "audio/mp4");
                    f.delete();
                }
                return o;
            }
            case "peer.install": {
                Context c = AgentService.ctx();
                JSONObject o = new JSONObject();
                String target = p.optString("target", "");
                String url = p.optString("url", "");
                String md5 = p.optString("md5", "");
                if (url.isEmpty() && c != null)
                    url = c.getSharedPreferences("lcdc", 0).getString("apkUrl", "");
                if (url.isEmpty()) throw new Exception("没有 APK 地址，先下发一次");
                String hp = null;
                for (Map.Entry<String, String> e : Peer.PEERS.entrySet()) {
                    if (target.isEmpty() || e.getKey().contains(target)) { hp = e.getValue(); break; }
                }
                if (hp == null) throw new Exception("没发现对端 " + (target.isEmpty() ? "" : target));
                JSONObject inner = new JSONObject();
                inner.put("url", url);
                if (!md5.isEmpty()) inner.put("md5", md5);
                JSONObject line = new JSONObject();
                line.put("cmd", "app.update");
                line.put("params", inner);
                String res = TcpServer.callPeer(hp, line.toString());
                o.put("target", hp);
                o.put("reply", new JSONObject(res));
                return o;
            }
            case "screen.info": {
                JSONObject o = new JSONObject();
                o.put("acc", acc != null);
                o.put("pkg", acc == null ? "" : acc.currentPkg());
                o.put("sdk", android.os.Build.VERSION.SDK_INT);
                o.put("model", android.os.Build.MODEL);
                o.put("cap", ScreenCap.isReady());
                return o;
            }
            case "screen.capinfo": {
                JSONObject o = new JSONObject();
                o.put("cap", ScreenCap.isReady());
                int[] sz = ScreenCap.size();
                o.put("w", sz[0]);
                o.put("h", sz[1]);
                return o;
            }
            case "screen.capture": {
                long t0 = System.currentTimeMillis();
                byte[] jpg = ScreenCap.capture(p.optInt("maxw", 1280), p.optInt("q", 55));
                JSONObject o = new JSONObject();
                o.put("bytes", jpg.length);
                o.put("ms", System.currentTimeMillis() - t0);
                o.put("age_ms", ScreenCap.lastAgeMs());
                String fmt = p.optString("fmt", "b64");
                if ("b64".equals(fmt)) {
                    o.put("b64", android.util.Base64.encodeToString(jpg, android.util.Base64.NO_WRAP));
                    o.put("type", "image/jpeg");
                }
                int[] sz = ScreenCap.size();
                o.put("src_w", sz[0]);
                o.put("src_h", sz[1]);
                return o;
            }
            case "ui.dump": {
                if (acc == null) throw new IllegalStateException("accessibility not ready");
                int maxNodes = p.optInt("max", 400);
                int maxDepth = p.optInt("depth", 30);
                String s = acc.dumpTree(maxNodes, maxDepth);
                if (s == null) throw new IllegalStateException("root window null");
                return new JSONObject(s);
            }
            case "ui.tap": {
                if (acc == null) throw new IllegalStateException("accessibility not ready");
                boolean ok = acc.tap(p.getInt("x"), p.getInt("y"));
                if (!ok) throw new IllegalStateException("gesture rejected");
                return true;
            }
            case "ui.tapText": {
                if (acc == null) throw new IllegalStateException("accessibility not ready");
                String text = p.getString("text");
                int idx = p.optInt("index", 0);
                boolean ok = acc.tapText(text, idx);
                if (!ok) throw new IllegalStateException("text not found: " + text);
                return true;
            }
            case "ui.swipe": {
                if (acc == null) throw new IllegalStateException("accessibility not ready");
                boolean ok = acc.swipe(p.getInt("x1"), p.getInt("y1"), p.getInt("x2"), p.getInt("y2"),
                        p.optInt("ms", 300));
                if (!ok) throw new IllegalStateException("gesture rejected");
                return true;
            }
            case "ui.back": {
                if (acc == null) throw new IllegalStateException("accessibility not ready");
                boolean ok = acc.back();
                if (!ok) throw new IllegalStateException("back failed");
                return true;
            }
            case "ui.recents": {
                if (acc == null) throw new IllegalStateException("accessibility not ready");
                boolean ok = acc.recents();
                if (!ok) throw new IllegalStateException("recents failed");
                return true;
            }
            case "ui.hold": {
                if (acc == null) throw new IllegalStateException("accessibility not ready");
                boolean ok = acc.hold(p.getInt("x"), p.getInt("y"), p.optInt("ms", 800));
                if (!ok) throw new IllegalStateException("gesture rejected");
                return true;
            }
            case "ui.swipeHold": {
                if (acc == null) throw new IllegalStateException("accessibility not ready");
                boolean ok = acc.swipeHold(p.getInt("x1"), p.getInt("y1"),
                        p.getInt("x2"), p.getInt("y2"),
                        p.optInt("ms", 300), p.optInt("hold", 500));
                if (!ok) throw new IllegalStateException("gesture rejected");
                return true;
            }
            case "ocr.state": {
                JSONObject o = new JSONObject();
                // 冷启动后没跑过 scan 时只读状态会得到 "fail "（假阴性），这里顺手预热一次
                Context c0 = AgentService.ctx();
                if (c0 != null && !Ocr.state().startsWith("ready")) {
                    long t0 = System.currentTimeMillis();
                    Ocr.init(c0);
                    o.put("warm_ms", System.currentTimeMillis() - t0);
                }
                o.put("ocr", Ocr.state());
                return o;
            }
            case "ocr.scan": {
                Context c = AgentService.ctx();
                if (c == null) throw new Exception("no ctx");
                long t0 = System.currentTimeMillis();
                if (!Ocr.init(c)) throw new Exception("ocr init fail: " + Ocr.state());
                int maxw = p.optInt("maxw", 2560);
                byte[] jpg = ScreenCap.capture(maxw, p.optInt("q", 85));
                android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeByteArray(jpg, 0, jpg.length);
                if (bmp == null) throw new Exception("decode fail");
                JSONArray blocks = Ocr.scan(bmp, p.optInt("max", 200),
                        (float) p.optDouble("minScore", 0.6));
                JSONObject o = new JSONObject();
                o.put("w", bmp.getWidth());
                o.put("h", bmp.getHeight());
                o.put("blocks", blocks);
                o.put("ms", System.currentTimeMillis() - t0);
                bmp.recycle();
                return o;
            }
            case "app.launch": {
                if (acc == null) throw new IllegalStateException("accessibility not ready");
                boolean ok = acc.launch(p.getString("pkg"));
                if (!ok) throw new IllegalStateException("launch failed: " + p.optString("pkg"));
                return true;
            }
            case "app.current": {
                if (acc == null) throw new IllegalStateException("accessibility not ready");
                return acc.currentPkg();
            }
            case "input.text": {
                if (acc == null) throw new IllegalStateException("accessibility not ready");
                boolean ok = acc.setText(p.getString("text"));
                if (!ok) throw new IllegalStateException("no focused input");
                return true;
            }
            case "selfcheck": {
                // 云端让它自检时，本地 LED 也跟着亮一遍，屏幕上看得到
                try { MainActivity.pokeSelfCheck(); } catch (Throwable ignored) { }
                return SelfCheck.run(AgentService.ctx(), p.optBoolean("fix", true));
            }
            case "caps": {
                return Caps.json(AgentService.ctx());
            }
            case "watch.state": {
                return Watchdog.report();
            }
            case "net.state": {
                JSONObject o = new JSONObject();
                o.put("state", NetGuard.stateText());
                o.put("cands", p.optString("set", ""));
                if (!p.optString("set", "").isEmpty()) {
                    AgentService.ctx().getSharedPreferences("lcdc", Context.MODE_PRIVATE)
                            .edit().putString("netSSID", p.optString("set")).apply();
                    o.put("saved", true);
                }
                return o;
            }
            case "bt.state": {
                String mac = p.optString("set", "");
                if (!mac.isEmpty() && !BtBridge.isFakeMac(mac)) {
                    AgentService.ctx().getSharedPreferences("lcdc", 0).edit()
                            .putString("btPeerMac", mac.trim().toUpperCase()).apply();
                    BtBridge.resetPair();
                }
                return BtBridge.diag(AgentService.ctx());
            }
            case "bt.enable": {
                try {
                    BluetoothAdapter ad = BluetoothAdapter.getDefaultAdapter();
                    if (ad == null) throw new IllegalStateException("无蓝牙硬件");
                    if (!ad.isEnabled()) {
                        boolean r = ad.enable();
                        JSONObject o = new JSONObject();
                        o.put("requested", r);
                        o.put("enabled", ad.isEnabled());
                        return o;
                    }
                    JSONObject o = new JSONObject();
                    o.put("requested", false);
                    o.put("enabled", true);
                    return o;
                } catch (Throwable e) {
                    throw new IllegalStateException("开蓝牙失败:" + e);
                }
            }
            case "sonic.say": {
                final int code = p.optInt("code", Sonic.SAY_HERE);
                final int vol = p.optInt("vol", 90);
                final int g = p.optInt("group", -1);
                final int rep = p.optInt("repeat", Sonic.REPEAT);
                new Thread(new Runnable() {
                    @Override public void run() { Sonic.sayInGroup(code, vol, g, rep); }
                }, "sonic-say").start();
                JSONObject o = new JSONObject();
                o.put("sent", code & 0x0F);
                o.put("group", g < 0 ? Sonic.ourGroup() : g);
                o.put("frames", Math.max(1, rep));
                return o;
            }
            case "sonic.listen": {
                needMic();
                int ms = p.optInt("ms", 4000);
                int g = p.optInt("group", -1);      // -1 对方组，-2 两组都试，0/1 指定
                long t0 = System.currentTimeMillis();
                double[] r = Sonic.listen(ms, g);
                JSONObject o = sonicJson(r);
                o.put("cost", System.currentTimeMillis() - t0);
                return o;
            }
            case "sonic.ping": {
                needMic();
                final int code = p.optInt("code", Sonic.SAY_HERE);
                final int vol = p.optInt("vol", 90);
                // say 阻塞到播完（含 3 帧），播完再开麦，免得听见自己
                Sonic.say(code, vol);
                double[] r = Sonic.listen(p.optInt("ms", 3200), Sonic.peerGroup());
                JSONObject o = sonicJson(r);
                o.put("sent", code & 0x0F);
                return o;
            }
            case "sonic.loop": {
                needMic();
                // 轮转握手：对面也在轮转时，总有一轮能撞上。
                // 每轮发 2 帧（1.7 秒）听 2.2 秒，起始相位随机错开。
                int rounds = p.optInt("rounds", 3);
                int code = p.optInt("code", Sonic.SAY_HERE);
                int vol = p.optInt("vol", 90);
                long t0 = System.currentTimeMillis();
                java.util.Random rnd = new java.util.Random();
                try { Thread.sleep(150 + rnd.nextInt(1200)); } catch (InterruptedException ignored) { }
                int hit = 0, best = -1, frames = 0, usedRound = 0;
                for (int i = 1; i <= rounds; i++) {
                    // 两端若等周期轮转，相位会被锁死、永远错开同一个位置。
                    // 每轮插一段随机间隔让它漂移，几轮之内必然扫过对齐窗口。
                    if (i > 1) {
                        try { Thread.sleep(rnd.nextInt(1300)); } catch (InterruptedException ignored) { }
                    }
                    Sonic.sayInGroup(code, vol, Sonic.ourGroup(), 1);
                    double[] r = Sonic.listen(5500, Sonic.peerGroup());   // 只发 1 帧、听 5.5 秒，窗口远宽于对方发声，相位差再大也能扫到
                    if (r[0] > 0) {
                        hit = 1; best = (int) r[1]; frames = (int) r[4]; usedRound = i;
                        Sonic.markHeard(best);
                        Sonic.lastHeardFrames = frames;
                        break;
                    }
                }
                JSONObject o = new JSONObject();
                o.put("heard", hit > 0);
                o.put("code", best);
                o.put("frames", frames);
                o.put("round", usedRound);
                o.put("rounds", rounds);
                o.put("linked", Sonic.linked());
                o.put("cost", System.currentTimeMillis() - t0);
                return o;
            }
            case "sonic.state": {
                JSONObject o = new JSONObject();
                o.put("linked", Sonic.linked());
                o.put("lastHeardAgoMs", Sonic.agoMs());
                o.put("lastHeardCode", Sonic.lastHeardCode);
                o.put("lastHeardFrames", Sonic.lastHeardFrames);
                o.put("lastSentAgoMs", Sonic.lastSentTs <= 0 ? -1
                        : (int) (System.currentTimeMillis() - Sonic.lastSentTs));
                o.put("lastSentCode", Sonic.lastSentCode);
                o.put("ourGroup", Sonic.ourGroup());
                o.put("peerGroup", Sonic.peerGroup());
                o.put("mic", AgentService.ctx().checkSelfPermission("android.permission.RECORD_AUDIO")
                        == PackageManager.PERMISSION_GRANTED);
                return o;
            }
            case "sonic.selftest": {
                needMic();
                long t0 = System.currentTimeMillis();
                double[] r = Sonic.selftest(p.optInt("code", Sonic.SAY_HERE));
                JSONObject o = new JSONObject();
                o.put("ok", r[0] > 0);
                o.put("code", (int) r[1]);
                o.put("db", r[2]);
                o.put("snr", r[3]);
                o.put("frames", (int) r[4]);
                o.put("leads", (int) r[5]);
                o.put("cost", System.currentTimeMillis() - t0);
                return o;
            }
            case "wifi.state": {
                return WifiCtl.state(AgentService.ctx());
            }
            case "wifi.scan": {
                Context c = AgentService.ctx();
                if (c == null) throw new Exception("no ctx");
                return WifiCtl.scan(c, p.optInt("waitMs", 3000));
            }
            case "wifi.connect": {
                Context c = AgentService.ctx();
                if (c == null) throw new Exception("no ctx");
                return WifiCtl.connect(c, p.optString("ssid", ""), p.optString("pwd", ""),
                        p.optInt("waitMs", 12000));
            }
            case "bt.send": {
                // 断网时的进线：把一条命令经蓝牙递给对端，取它的回包
                String line = p.optString("line", "");
                if (line.isEmpty()) {
                    JSONObject inner = new JSONObject();
                    inner.put("cmd", p.optString("cmd", ""));
                    inner.put("params", p.optJSONObject("params") == null ? new JSONObject() : p.optJSONObject("params"));
                    line = inner.toString();
                }
                JSONObject req = new JSONObject(line);
                if (!req.has("id") || req.optString("id", "").isEmpty()) {
                    req.put("id", "bt" + System.currentTimeMillis());
                }
                String reply = BtBridge.send(req.toString(), p.optInt("timeoutMs", 20000));
                JSONObject o = new JSONObject();
                o.put("sent", req.toString());
                try { o.put("reply", new JSONObject(reply)); } catch (Exception e) { o.put("raw", reply); }
                return o;
            }
            case "acc.state": {
                Context c = AgentService.ctx();
                JSONObject o = new JSONObject();
                o.put("service", acc != null);
                o.put("enabled", AccGuard.isSelfEnabled(c));
                o.put("last", AccGuard.lastReport);
                o.put("fix", p.optBoolean("fix", false) ? AccGuard.check(c) : "skipped");
                return o;
            }
            default:
                throw new IllegalArgumentException("unknown " + cmd);
        }
    }

    private static void needMic() {
        if (AgentService.ctx().checkSelfPermission("android.permission.RECORD_AUDIO")
                != PackageManager.PERMISSION_GRANTED) {
            throw new IllegalStateException("需要录音权限");
        }
    }

    /** Sonic.listen 的返回打包：{heard, code, db, snr, frames, leads, group} */
    private static JSONObject sonicJson(double[] r) throws Exception {
        JSONObject o = new JSONObject();
        o.put("heard", r.length > 0 && r[0] > 0);
        o.put("code", r.length > 1 ? (int) r[1] : -1);
        o.put("db", r.length > 2 ? r[2] : -99);
        o.put("snr", r.length > 3 ? r[3] : 0);
        o.put("frames", r.length > 4 ? (int) r[4] : 0);
        o.put("leads", r.length > 5 ? (int) r[5] : 0);
        o.put("group", r.length > 6 ? (int) r[6] : -1);
        return o;
    }

    private static byte[] readBytes(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        } finally {
            try { in.close(); } catch (Throwable ignored) { }
        }
    }
}
