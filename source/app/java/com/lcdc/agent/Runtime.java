package com.lcdc.agent;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/** 运行期统计：命令计数、失败数、最近耗时、环形日志（给通知栏和诊断用） */
public class Runtime {

    public static volatile long total = 0;
    public static volatile long fails = 0;
    public static volatile long lastMs = -1;
    /** 到云端的真实往返延迟（主动 ping 测得，非命令耗时） */
    public static volatile long netMs = -1;
    public static volatile String lastErr = "";

    private static final int MAX = 200;
    private static final ArrayDeque<String> LOG = new ArrayDeque<String>();

    private static String now() {
        return new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
    }

    public static synchronized void record(String cmd, boolean ok, long ms, String err) {
        total++;
        lastMs = ms;
        if (!ok) {
            fails++;
            lastErr = cmd + " · " + err;
        }
        StringBuilder sb = new StringBuilder();
        sb.append(now()).append(' ').append(cmd).append(' ').append(ms).append("ms");
        if (!ok) sb.append("  ERR ").append(err);
        LOG.addLast(sb.toString());
        while (LOG.size() > MAX) LOG.removeFirst();
    }

    /** 通知栏一行摘要 */
    public static String brief(String channel) {
        StringBuilder sb = new StringBuilder(channel);
        sb.append(" · ").append(total).append(" 条");
        if (fails > 0) sb.append(" · 失败 ").append(fails);
        if (lastMs >= 0) sb.append(" · 最近 ").append(lastMs).append("ms");
        return sb.toString();
    }

    public static synchronized String logText() {
        StringBuilder sb = new StringBuilder();
        for (String s : LOG) sb.append(s).append('\n');
        return sb.toString();
    }

    public static synchronized String tail(int n) {
        StringBuilder sb = new StringBuilder();
        int skip = Math.max(0, LOG.size() - n);
        int i = 0;
        for (String s : LOG) {
            if (i++ >= skip) sb.append(s).append('\n');
        }
        return sb.toString();
    }
}
