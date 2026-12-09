package com.lcdc.agent;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.security.MessageDigest;
import java.util.Random;

/** 极简 WebSocket 客户端（RFC6455 文本帧），不引第三方库，便于离线编译 */
public class WsClient {

    private static final String TAG = "LcdcWs";
    public interface Listener {
        void onMessage(String text);
        void onClosed(String why);
    }

    private final String url;
    private final String token;
    private Socket sock;
    private InputStream in;
    private OutputStream out;
    private volatile boolean alive = false;
    private volatile long lastInbound = System.currentTimeMillis();
    private Thread reader;

    public WsClient(String url, String token) {
        this.url = url; this.token = token;
    }

    public boolean connect() throws Exception {
        URI u = URI.create(url);
        String host = u.getHost();
        int port = u.getPort() > 0 ? u.getPort() : 80;
        String path = (u.getPath() == null || u.getPath().isEmpty()) ? "/" : u.getPath();
        String query = u.getQuery();
        if (query != null && !query.isEmpty()) path += "?" + query;

        sock = new Socket();
        // 走 Tailscale 中继（DERP，可能绕半个地球）时 6 秒根本不够，放长到 20 秒
        sock.connect(new InetSocketAddress(host, port), 20000);
        sock.setSoTimeout(0);        // 握手和读帧本身不断流，靠心跳判半开
        sock.setTcpNoDelay(true);
        sock.setKeepAlive(true);
        in = sock.getInputStream();
        out = sock.getOutputStream();

        String key = randKey();
        StringBuilder req = new StringBuilder();
        req.append("GET ").append(path).append(" HTTP/1.1\r\n");
        req.append("Host: ").append(host).append(":").append(port).append("\r\n");
        req.append("Upgrade: websocket\r\n");
        req.append("Connection: Upgrade\r\n");
        req.append("Sec-WebSocket-Key: ").append(key).append("\r\n");
        req.append("Sec-WebSocket-Version: 13\r\n");
        if (token != null && !token.isEmpty()) req.append("X-Token: ").append(token).append("\r\n");
        req.append("\r\n");
        out.write(req.toString().getBytes("UTF-8"));
        out.flush();

        // 读响应头
        StringBuilder sb = new StringBuilder();
        byte[] buf = new byte[1];
        while (true) {
            int c = in.read(buf);
            if (c < 0) throw new IOException("closed during handshake");
            sb.append((char) buf[0]);
            if (sb.length() >= 4 && sb.substring(sb.length() - 4).equals("\r\n\r\n")) break;
            if (sb.length() > 4096) throw new IOException("handshake too long");
        }
        String resp = sb.toString();
        if (!resp.startsWith("HTTP/1.1 101") && !resp.contains(" 101 ")) {
            throw new IOException("handshake rejected: " + resp.split("\r\n")[0]);
        }
        alive = true;
        return true;
    }

    public void startReader(Listener l) {
        reader = new Thread(() -> {
            try {
                while (alive) {
                    int op = -1;
                    String text = readFrame();
                    lastInbound = System.currentTimeMillis();
                    if (text == null) break;
                    if (!text.isEmpty() && l != null) l.onMessage(text);
                }
            } catch (Exception e) {
                Log.w(TAG, "reader end: " + e.getMessage());
            } finally {
                alive = false;
                try { sock.close(); } catch (Exception ignored) { }
                if (l != null) l.onClosed("socket closed");
            }
        }, "ws-reader");
        reader.start();
    }

    /** 读一帧，返回文本（忽略二进制），心跳帧内部处理 */
    private String readFrame() throws Exception {
        int b0 = in.read();
        if (b0 < 0) return null;
        int opcode = b0 & 0x0f;
        int b1 = in.read();
        if (b1 < 0) return null;
        boolean masked = (b1 & 0x80) != 0;
        long len = b1 & 0x7f;
        if (len == 126) {
            len = (readByte() << 8) | readByte();
        } else if (len == 127) {
            len = 0;
            for (int i = 0; i < 8; i++) len = (len << 8) | readByte();
        }
        byte[] mask = null;
        if (masked) { mask = new byte[4]; for (int i = 0; i < 4; i++) mask[i] = (byte) readByte(); }
        byte[] data = new byte[(int) len];
        int got = 0;
        while (got < len) {
            int r = in.read(data, got, (int) len - got);
            if (r < 0) return null;
            got += r;
        }
        if (masked) for (int i = 0; i < data.length; i++) data[i] ^= mask[i % 4];

        if (opcode == 0x8) { alive = false; return null; }          // close
        if (opcode == 0x9) { sendFrame(0xA, data, null); return ""; } // ping -> pong
        if (opcode == 0xA) return "";                                // pong
        if (opcode == 0x1) return new String(data, "UTF-8");
        return "";
    }

    private int readByte() throws Exception {
        int c = in.read();
        if (c < 0) throw new IOException("eof");
        return c;
    }

    public synchronized void sendText(String text) throws Exception {
        if (!alive) throw new IOException("not connected");
        sendFrame(0x1, text.getBytes("UTF-8"), null);
    }

    private synchronized void sendFrame(int opcode, byte[] payload, byte[] preMask) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bos.write(0x80 | opcode);
        int len = payload.length;
        byte[] mask = new byte[4];
        new Random().nextBytes(mask);
        if (len < 126) {
            bos.write(0x80 | len);
        } else if (len < 65536) {
            bos.write(0x80 | 126); bos.write((len >> 8) & 0xff); bos.write(len & 0xff);
        } else {
            bos.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) bos.write((int) (((long) len >> (8 * i)) & 0xff));
        }
        bos.write(mask);
        byte[] masked = new byte[len];
        for (int i = 0; i < len; i++) masked[i] = (byte) (payload[i] ^ mask[i % 4]);
        bos.write(masked);
        out.write(bos.toByteArray());
        out.flush();
    }

    public void close() {
        alive = false;
        try { sendFrame(0x8, new byte[0], null); } catch (Exception ignored) { }
        try { sock.close(); } catch (Exception ignored) { }
    }

    public boolean isAlive() { return alive; }

    /** 距上次收到任意帧（含 pong）的毫秒数，用于判断半开连接 */
    public long inboundAge() { return System.currentTimeMillis() - lastInbound; }

    /** 主动 ping（opcode 0x9），服务端 aiohttp 会自动回 pong */
    public void sendPing() throws Exception {
        if (!alive) throw new IOException("not connected");
        sendFrame(0x9, new byte[0], null);
    }

    /** 不发 close 帧，直接断 socket —— 网络已失效时用，避免卡在写阻塞 */
    public void abort() {
        alive = false;
        try { sock.close(); } catch (Exception ignored) { }
    }

    private static String randKey() {
        byte[] b = new byte[16];
        new Random().nextBytes(b);
        return android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP);
    }
}
