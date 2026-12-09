package com.lcdc.agent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.util.Collections;

/**
 * 本机网络坐标：内网 / 尾网 / 公网出口，各取各的，不混着说。
 *
 * 用户要的是一屏看清"我在什么 IP 状态下"：
 *   内网 = wlan 上的地址，同一个路由器下面才通
 *   尾网 = tailscale0 上的 100.x 地址，跨网也能直连
 *   公网 = 出了运营商 NAT 之后世界看到的那个地址，会随重拨变
 */
public class NativeNet {

    private static volatile String sPub = null;
    private static volatile long sPubTs = 0L;
    private static volatile boolean sFetching = false;

    /** 按网卡名前缀取 IPv4 */
    public static String ifaceIp(String prefix) {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (ni == null || !ni.isUp()) continue;
                String n = ni.getName();
                if (n == null || !n.startsWith(prefix)) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static String wifiIp() {
        String s = ifaceIp("wlan");
        if (s == null) s = ifaceIp("eth");
        return s;
    }

    public static String tailIp() {
        String s = ifaceIp("tailscale");
        if (s != null) return s;
        s = ifaceIp("tun");
        if (s != null) return s;
        // Tailscale 的地址一定落在 100.64.0.0/10 这个运营商级 NAT 段里
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (ni == null || !ni.isUp()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (!(a instanceof Inet4Address)) continue;
                    String ip = a.getHostAddress();
                    if (ip.startsWith("100.")) {
                        String[] q = ip.split("\\.");
                        try {
                            int seg = Integer.parseInt(q[1]);
                            if (seg >= 64 && seg <= 127) return ip;
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 缓存的公网出口，过期 10 分钟才重取 */
    public static String publicIpCached() {
        if (sPub != null && System.currentTimeMillis() - sPubTs < 600000L) return sPub;
        fetchPublicIpAsync();
        return sPub;
    }

    public static void fetchPublicIpAsync() {
        if (sFetching) return;
        sFetching = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                String[] urls = {"https://api.ipify.org", "https://myip.ipip.net", "http://ip.3322.net"};
                for (String u : urls) {
                    String r = get(u);
                    if (r == null) continue;
                    String ip = pickIp(r);
                    if (ip != null) {
                        sPub = ip;
                        sPubTs = System.currentTimeMillis();
                        break;
                    }
                }
                sFetching = false;
            }
        }, "pubip").start();
    }

    private static String get(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(4000);
            c.setReadTimeout(4000);
            c.setRequestProperty("User-Agent", "lcdc-agent");
            if (c.getResponseCode() != 200) return null;
            BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            int n = 0;
            while ((line = br.readLine()) != null && n++ < 6) sb.append(line).append(' ');
            br.close();
            return sb.toString();
        } catch (Throwable e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 从各种返回格式里抠出 IPv4 */
    private static String pickIp(String raw) {
        if (raw == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3})").matcher(raw);
        while (m.find()) {
            String ip = m.group(1);
            String[] p = ip.split("\\.");
            boolean ok = true;
            for (String s : p) {
                try {
                    int v = Integer.parseInt(s);
                    if (v < 0 || v > 255) { ok = false; break; }
                } catch (NumberFormatException e) {
                    ok = false;
                    break;
                }
            }
            if (ok && !ip.startsWith("10.") && !ip.startsWith("192.168.")
                    && !ip.startsWith("127.") && !ip.startsWith("172.16.")
                    && !ip.startsWith("100.")) return ip;
        }
        return null;
    }

    /** 判断一段地址是否属于内网段，用于给标签上色 */
    public static boolean isPrivate(String ip) {
        if (ip == null) return false;
        return ip.startsWith("192.168.") || ip.startsWith("10.")
                || ip.startsWith("172.16.") || ip.startsWith("172.17.")
                || ip.startsWith("172.18.") || ip.startsWith("172.19.")
                || ip.startsWith("172.2") || ip.startsWith("100.");
    }
}
