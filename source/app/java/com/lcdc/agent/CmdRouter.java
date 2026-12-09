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
            "ui.recents", "ui.hold", "ui.swipeHold",
            "app.launch", "app.current", "input.text", "screen.info",
            "screen.capture", "screen.capinfo", "screen.auth",
            "screen.stream", "screen.batch", "screen.wake",
            "app.version", "app.update", "peer.list", "peer.install", "peer.installLocal", "hw.pwd",
            "audio.say", "audio.stop", "audio.state", "audio.record", "audio.play",
            "acc.state", "selfcheck", "caps", "watch.state", "net.state", "bt.state", "bt.enable",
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
                if (!url.isEmpty()) c.getSharedPreferences("lcdc", 0).edit()
                        .putString("apkUrl", url).putString("apkMd5", md5).apply();
                final String useUrl = url.isEmpty()
                        ? c.getSharedPreferences("lcdc", 0).getString("apkUrl", "") : url;
                if (useUrl.isEmpty()) { o.put("queued", false); o.put("err", "没有下发 APK 地址"); return o; }
                o.put("queued", true);
                o.put("url", useUrl);
                final boolean force = p.optBoolean("force", false);
                new Thread(new Runnable() {
                    @Override public void run() {
                        try {
                            String sz = Updater.download(c, useUrl, md5);
                            String who = Updater.pkgOf(c, Updater.apkFile(c));
                            // 装自己会先杀本进程，手一起死，物理上装不成；默认拒绝，除非明确 force
                            if (!force && who.startsWith(c.getPackageName() + " ")) {
                                Runtime.record("app.update", false, 0, sz + " 拒装自己 " + who);
                                return;
                            }
                            String st = Updater.install(c);
                            Runtime.record("app.update", true, 0, sz + " " + who + " " + st);
                            Log.i("LcdcCmd", "update " + sz + " " + who + " " + st);
                        } catch (Throwable e) {
                            Runtime.record("app.update", false, 0, String.valueOf(e.getMessage()));
                            Log.e("LcdcCmd", "update fail", e);
                        }
                    }
                }).start();
                return o;
            }
            case "app.url": {
                // 只登记"要装谁、在哪下"，不下载不安装。用来修 apkUrl，避免点「安装」下错包。
                Context c = AgentService.ctx();
                JSONObject o = new JSONObject();
                if (c == null) { o.put("ok", false); return o; }
                String url = p.optString("url", "");
                if (url.isEmpty()) { o.put("ok", false); o.put("err", "url 为空"); return o; }
                c.getSharedPreferences("lcdc", 0).edit()
                        .putString("apkUrl", url)
                        .putString("apkMd5", p.optString("md5", "")).apply();
                o.put("ok", true);
                o.put("apkUrl", url);
                return o;
            }
            case "peer.installLocal": {
                // 本机下载「别人的」包并拉起安装器；不点按钮，按钮交给对面那台活着的手
                final Context c = AgentService.ctx();
                JSONObject o = new JSONObject();
                if (c == null) { o.put("queued", false); return o; }
                final String useUrl = p.optString("url", "");
                final String md5 = p.optString("md5", "");
                if (useUrl.isEmpty()) { o.put("queued", false); o.put("err", "缺 url"); return o; }
                final java.io.File f = new java.io.File(c.getFilesDir(), "peer-dc.apk");
                o.put("queued", true);
                new Thread(new Runnable() {
                    @Override public void run() {
                        try {
                            String sz = Updater.downloadTo(useUrl, md5, f);
                            String who = Updater.pkgOf(c, f);
                            // 只允许装数据中心，防止被换成自己的包而自杀
                            if (!who.startsWith("com.licheng.datacenter ")) {
                                Runtime.record("peer.installLocal", false, 0, "非数据中心包 " + who);
                                return;
                            }
                            String st = Updater.installApk(c, f);
                            Runtime.record("peer.installLocal", true, 0, sz + " " + who + " " + st);
                            Log.i("LcdcCmd", "installLocal " + sz + " " + who + " " + st);
                        } catch (Throwable e) {
                            Runtime.record("peer.installLocal", false, 0, String.valueOf(e.getMessage()));
                            Log.e("LcdcCmd", "installLocal fail", e);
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
                        Intent it = new Intent(c, GlobeActivity.class);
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
                o.put("err", ScreenCap.lastErr);
                int[] sz = ScreenCap.size();
                o.put("w", sz[0]);
                o.put("h", sz[1]);
                return o;
            }
            case "screen.auth": {
                Context c = AgentService.ctx();
                if (c == null) throw new Exception("no ctx");
                JSONObject o = new JSONObject();
                o.put("cap", ScreenCap.isReady());
                if (!ScreenCap.isReady()) {
                    Intent i = new Intent(c, GlobeActivity.class);
                    i.putExtra("shot", true);
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                    c.startActivity(i);
                    o.put("launched", true);
                }
                return o;
            }
            case "screen.wake": {
                JSONObject o = new JSONObject();
                o.put("woken", ScreenCap.wake());
                o.put("cap", ScreenCap.isReady());
                return o;
            }
            case "screen.stream": {
                boolean on = p.optInt("on", 0) == 1;
                JSONObject o = new JSONObject();
                if (on) {
                    boolean ok = ScreenCap.streamOn(p.optInt("maxw", 720), p.optInt("q", 55),
                            p.optInt("fps", 6), p.optInt("keep", 3));
                    o.put("on", ok);
                } else {
                    ScreenCap.streamOff();
                    o.put("on", false);
                }
                o.put("cap", ScreenCap.isReady());
                o.put("streaming", ScreenCap.isStreaming());
                String[] st = ScreenCap.stats();
                o.put("buffered", Integer.parseInt(st[0]));
                o.put("total", Long.parseLong(st[1]));
                o.put("dropped", Long.parseLong(st[2]));
                return o;
            }
            case "screen.batch": {
                int n = Math.max(1, Math.min(6, p.optInt("n", 3)));
                JSONArray arr = new JSONArray();
                java.util.List<ScreenCap.Frame> fs = ScreenCap.batch(n);
                long base = fs.isEmpty() ? 0 : fs.get(0).ts;
                for (ScreenCap.Frame f : fs) {
                    JSONObject fo = new JSONObject();
                    fo.put("seq", f.seq);
                    fo.put("ts_ms", f.ts - base);
                    fo.put("bytes", f.jpg.length);
                    fo.put("w", f.w);
                    fo.put("h", f.h);
                    if ("none".equals(p.optString("fmt", "b64")))
                        fo.put("b64", "");
                    else
                        fo.put("b64", android.util.Base64.encodeToString(f.jpg, android.util.Base64.NO_WRAP));
                    arr.put(fo);
                }
                JSONObject o = new JSONObject();
                o.put("n", fs.size());
                o.put("frames", arr);
                o.put("streaming", ScreenCap.isStreaming());
                o.put("age_ms", ScreenCap.lastAgeMs());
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
