package com.lcdc.agent;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.util.Log;

import org.json.JSONObject;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 局域网对端发现：广播 _lcdc._tcp，同时监听同网段的另一台 */
public class Peer {

    static final String TAG = "LcdcPeer";
    static final String TYPE = "_lcdc._tcp.";

    public static final Map<String, String> PEERS = new ConcurrentHashMap<String, String>();
    static String selfName = "";
    static boolean started = false;
    static NsdManager nsd;
    static android.net.wifi.WifiManager.MulticastLock mcast;
    static NsdManager.DiscoveryListener disc;
    static String devName = "redmi";
    static int selfPort = 8899;

    /** 抓一个多播锁：鸿蒙 / MIUI 省电时会丢 mDNS 多播包，抓了才稳 */
    private static void lockMulticast(Context c) {
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                    c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return;
            if (mcast != null && mcast.isHeld()) return;
            mcast = wm.createMulticastLock("lcdc-peer");
            mcast.setReferenceCounted(false);
            mcast.acquire();
            Log.i(TAG, "multicast lock held");
        } catch (Throwable e) { Log.w(TAG, "multicast lock fail " + e); }
    }

    public static void start(Context c, String dev, int port) {
        if (started) return;
        started = true;
        devName = dev;
        selfPort = port;
        lockMulticast(c);
        try {
            nsd = (NsdManager) c.getSystemService(Context.NSD_SERVICE);
            if (nsd == null) return;
            selfName = "lcdc-" + dev;
            NsdServiceInfo si = new NsdServiceInfo();
            si.setServiceName(selfName);
            si.setServiceType(TYPE);
            si.setPort(port);
            nsd.registerService(si, NsdManager.PROTOCOL_DNS_SD, new NsdManager.RegistrationListener() {
                public void onServiceRegistered(NsdServiceInfo i) {
                    selfName = i.getServiceName();
                    Log.i(TAG, "registered " + selfName);
                }
                public void onRegistrationFailed(NsdServiceInfo i, int e) { Log.w(TAG, "reg fail " + e); }
                public void onServiceUnregistered(NsdServiceInfo i) { }
                public void onUnregistrationFailed(NsdServiceInfo i, int e) { }
            });
            discover();
        } catch (Throwable e) {
            Log.e(TAG, "start fail", e);
        }
    }

    /** 网络切回后重跑发现（注册不动，只重启 discovery） */
    public static void refresh(Context c) {
        try {
            if (nsd == null) { startListen(c); return; }
            if (disc != null) {
                try { nsd.stopServiceDiscovery(disc); } catch (Exception ignored) { }
                disc = null;
            }
            discover();
            Log.i(TAG, "discovery refreshed");
        } catch (Throwable e) {
            Log.w(TAG, "refresh fail " + e);
        }
    }

    /**
     * 只听不说：守护只做 mDNS 发现，绝不注册自己的服务名。
     * 原来 refresh() 会顺手 start() 注册 lcdc-redmi，守护和红米数据中心撞名，
     * 同网里就出现「两台红米」，自检还报「自指·假对端」。局域网广播归数据中心。
     */
    public static void startListen(Context c) {
        if (nsd != null && disc != null) return;
        started = true;
        lockMulticast(c);
        try {
            nsd = (NsdManager) c.getSystemService(Context.NSD_SERVICE);
            if (nsd == null) return;
            discover();
        } catch (Throwable e) {
            Log.w(TAG, "startListen fail " + e);
        }
    }

    private static void discover() {
        if (nsd == null) return;
        NsdManager.DiscoveryListener dl = new NsdManager.DiscoveryListener() {
            public void onDiscoveryStarted(String t) { Log.i(TAG, "discovery started"); }
            public void onServiceFound(NsdServiceInfo info) {
                if (info.getServiceType() == null || !info.getServiceType().startsWith("_lcdc")) return;
                if (info.getServiceName().equals(selfName)) return;
                try {
                    nsd.resolveService(info, new NsdManager.ResolveListener() {
                        public void onResolveFailed(NsdServiceInfo i, int e) { Log.w(TAG, "resolve fail " + e); }
                        public void onServiceResolved(NsdServiceInfo i) {
                            String host = i.getHost() == null ? "" : i.getHost().getHostAddress();
                            PEERS.put(i.getServiceName(), host + ":" + i.getPort());
                            Log.i(TAG, "peer " + i.getServiceName() + " " + host + ":" + i.getPort());
                        }
                    });
                } catch (Exception e) { Log.w(TAG, "resolve exception " + e); }
            }
            public void onServiceLost(NsdServiceInfo info) { PEERS.remove(info.getServiceName()); }
            public void onDiscoveryStopped(String t) { }
            public void onStartDiscoveryFailed(String t, int e) { Log.w(TAG, "discovery fail " + e); }
            public void onStopDiscoveryFailed(String t, int e) { }
        };
        try {
            nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, dl);
            disc = dl;
        } catch (Exception e) { Log.w(TAG, "discover exception " + e); }
    }

    /** 对端摘要，给状态卡用 */
    public static String brief() {
        if (PEERS.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : PEERS.entrySet()) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(e.getKey().replace("lcdc-", "")).append(" ").append(e.getValue());
        }
        return sb.toString();
    }

    public static JSONObject list() throws Exception {
        JSONObject o = new JSONObject();
        o.put("self", selfName);
        JSONObject peers = new JSONObject();
        for (Map.Entry<String, String> e : PEERS.entrySet()) peers.put(e.getKey(), e.getValue());
        o.put("peers", peers);
        o.put("count", PEERS.size());
        return o;
    }
}
