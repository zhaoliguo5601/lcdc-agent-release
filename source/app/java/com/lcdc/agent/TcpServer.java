package com.lcdc.agent;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * 被动监听 + 局域网转发（网关角色）。
 *
 * 协议：连上先发一行 {"token":"..."}，回一行 {"hello":true,"dev":"..."}；
 * 之后每行一条命令，回一行回执。
 *
 * 路由规则：命令里带 "dev" 字段
 *   - 为空 或 等于本机 dev → 本地 CmdRouter 执行
 *   - 等于别的 dev 且配了 bridge → 就地转发到局域网对端（如平板 192.168.1.132:8899）
 */
public class TcpServer {

    private static final String TAG = "LcdcTcp";
    public static final int PORT = 8899;
    private static volatile boolean running = false;
    private static volatile String sToken = "";
    private static volatile String sBridge = "";   // "host:port"，空则不做转发
    private static volatile String sLocalDev = "redmi";

    public static String localDev() {
        return AgentService.devName();
    }

    public static void start(Context ctx, String token) {
        sToken = token == null ? "" : token;
        sLocalDev = localDev();
        SharedPreferences sp = ctx.getSharedPreferences("lcdc", Context.MODE_PRIVATE);
        sBridge = sp.getString("bridge", "100.72.16.8:8899");
        // 旧默认值（局域网 IP）在 DHCP 下会漂，统一改成 Tailscale 固定地址
        if ("192.168.1.132:8899".equals(sBridge)) {
            sBridge = "100.72.16.8:8899";
            sp.edit().putString("bridge", sBridge).apply();
        }
        if (running) return;
        running = true;
        Thread t = new Thread(TcpServer::listenLoop, "tcp-server");
        t.setDaemon(true);
        t.start();
    }

    private static void listenLoop() {
        try (ServerSocket ss = new ServerSocket()) {
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(PORT));
            Log.i(TAG, "listen " + PORT + " dev=" + sLocalDev + " bridge=" + sBridge);
            while (running) {
                Socket s = ss.accept();
                new Thread(() -> serve(s), "tcp-conn").start();
            }
        } catch (Exception e) {
            Log.e(TAG, "listen fail", e);
            running = false;
        }
    }

    private static void serve(Socket s) {
        try {
            s.setSoTimeout(120000);
            s.setTcpNoDelay(true);
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8"));
            OutputStream out = s.getOutputStream();
            String hello = in.readLine();
            if (hello == null) { s.close(); return; }
            JSONObject h = new JSONObject(hello);
            if (!sToken.isEmpty() && !sToken.equals(h.optString("token"))) {
                Log.w(TAG, "bad token");
                s.close();
                return;
            }
            JSONObject ok = new JSONObject().put("hello", true).put("dev", sLocalDev);
            out.write((ok.toString() + "\n").getBytes("UTF-8"));
            out.flush();
            String line;
            while ((line = in.readLine()) != null) {
                String res = route(line);
                if (res != null) {
                    out.write((res + "\n").getBytes("UTF-8"));
                    out.flush();
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "conn end: " + e.getMessage());
        } finally {
            try { s.close(); } catch (Exception ignored) { }
        }
    }

    /** 本地执行 or 局域网转发 */
    private static String route(String line) {
        String dev = "";
        try { dev = new JSONObject(line).optString("dev", ""); } catch (Exception ignored) { }
        if (dev.isEmpty() || dev.equals(sLocalDev)) {
            return CmdRouter.handle(line);
        }
        if (sBridge.isEmpty()) {
            return "{\"ok\":false,\"err\":\"no route for dev=" + dev + "\"}";
        }
        return forward(line);
    }

    // ---------- 到平板（局域网）的持久连接 ----------
    private static Socket fSock;
    private static BufferedReader fIn;
    private static OutputStream fOut;
    private static final Object fLock = new Object();

    private static String forward(String line) {
        String r = forwardOnce(line);
        if (r != null && r.contains("\"err\":\"bridge fail")) {
            closeBridge();
            r = forwardOnce(line);   // 断线后立即重连一次
        }
        return r;
    }

    private static String forwardOnce(String line) {
        synchronized (fLock) {
            long t0 = System.currentTimeMillis();
            try {
                if (fSock == null || fSock.isClosed() || !fSock.isConnected()) connectBridge();
                fOut.write((line + "\n").getBytes("UTF-8"));
                fOut.flush();
                String res = fIn.readLine();
                if (res == null) throw new Exception("peer closed");
                Log.i(TAG, "forward " + (System.currentTimeMillis() - t0) + "ms");
                return res;
            } catch (Exception e) {
                Log.w(TAG, "forward fail: " + e.getMessage());
                closeBridge();
                return "{\"ok\":false,\"err\":\"bridge fail: " + e.getMessage() + "\"}";
            }
        }
    }

    private static void connectBridge() throws Exception {
        String host = sBridge.substring(0, sBridge.indexOf(':'));
        int port = Integer.parseInt(sBridge.substring(sBridge.indexOf(':') + 1));
        Socket t = new Socket();
        t.connect(new InetSocketAddress(host, port), 1500);
        t.setSoTimeout(12000);
        t.setTcpNoDelay(true);
        BufferedReader r = new BufferedReader(new InputStreamReader(t.getInputStream(), "UTF-8"));
        OutputStream o = t.getOutputStream();
        o.write((new JSONObject().put("token", sToken).toString() + "\n").getBytes("UTF-8"));
        o.flush();
        String hello = r.readLine();
        if (hello == null) { t.close(); throw new Exception("bridge hello null"); }
        fSock = t; fIn = r; fOut = o;
        Log.i(TAG, "bridge connected " + sBridge + " -> " + hello);
    }

    private static void closeBridge() {
        try { if (fSock != null) fSock.close(); } catch (Exception ignored) { }
        fSock = null; fIn = null; fOut = null;
    }

    /** 单次调用对端：连上、握手、发一行、读一行回执（用于设备互装等旁路操作） */
    public static String callPeer(String hostPort, String line) {
        Socket t = new Socket();
        try {
            int sep = hostPort.lastIndexOf(':');
            String host = hostPort.substring(0, sep);
            int port = Integer.parseInt(hostPort.substring(sep + 1));
            t.connect(new InetSocketAddress(host, port), 2000);
            t.setSoTimeout(25000);
            t.setTcpNoDelay(true);
            BufferedReader r = new BufferedReader(new InputStreamReader(t.getInputStream(), "UTF-8"));
            OutputStream o = t.getOutputStream();
            o.write((new JSONObject().put("token", sToken).toString() + "\n").getBytes("UTF-8"));
            o.flush();
            String hello = r.readLine();
            if (hello == null) return "{\"ok\":false,\"err\":\"peer hello null\"}";
            o.write((line + "\n").getBytes("UTF-8"));
            o.flush();
            String res = r.readLine();
            return res == null ? "{\"ok\":false,\"err\":\"peer no reply\"}" : res;
        } catch (Exception e) {
            return "{\"ok\":false,\"err\":\"peer fail: " + e.getMessage() + "\"}";
        } finally {
            try { t.close(); } catch (Exception ignored) { }
        }
    }
}
