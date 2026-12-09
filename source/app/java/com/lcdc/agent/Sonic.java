package com.lcdc.agent;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 声波互联（2.6.76 重写）：无线电全关时，两只耳朵互相认人。
 *
 * <p>协议（双向各占一组频点，收发不同频——从根上避免听见自己）：
 * <pre>
 *   前导哨 1200Hz 110ms  →  8bit（4 数据 + 4 反码）各 80ms  →  尾静音 60ms   = 一帧 810ms
 *   一次发声 = 3 帧，帧间隔 100ms
 *   红米 A 组：0=1600Hz 1=2600Hz
 *   平板 B 组：0=1900Hz 1=3100Hz
 * </pre>
 *
 * <p>解码不再流式边听边判，而是整段录完离线分析：
 * 先按 20ms 窗定位前导哨，得到精确的数据起点，再一个 bit 一个窗口地算，
 * 最后靠反码自校验 + 三帧投票。宁可说"没听见"，也不报假码。
 */
public class Sonic {

    // ---- 语义码 ----
    public static final int SAY_HERE = 1;       // 我在这
    public static final int SAY_BT_ON = 2;      // 开蓝牙
    public static final int SAY_HAVE_NET = 3;   // 我有网
    public static final int SAY_USE_LC5G = 4;   // 切到 LC_5G
    public static final int SAY_LOST_NET = 5;   // 我掉网了
    public static final int SAY_ACK = 6;        // 收到，我在
    public static final int SAY_HEARTBEAT = 7;  // 心跳

    // ---- 频点 ----
    public static final int F_LEAD = 1200;
    /** 组 0 = 红米，组 1 = 平板；两个频点分别是 bit0 / bit1 */
    private static final int[][] TONE = {{1600, 2600}, {1900, 3100}};

    private static final int RATE = 44100;
    private static final int LEAD_MS = 110;
    private static final int BIT_MS = 80;
    private static final int TAIL_MS = 60;
    private static final int GAP_MS = 100;
    private static final int FRAME_MS = LEAD_MS + 8 * BIT_MS + TAIL_MS;   // 810
    /** 一次发声重复几帧 */
    public static final int REPEAT = 3;
    /** 一次发声的总时长 */
    public static final int SEND_MS = REPEAT * FRAME_MS + (REPEAT - 1) * GAP_MS;

    // ---- 状态（给 UI 与 sonic.state 看）----
    public static volatile long lastHeardTs = 0L;
    public static volatile int lastHeardCode = -1;
    public static volatile int lastHeardFrames = 0;
    public static volatile double lastHeardSnr = 0;
    public static volatile long lastSentTs = 0L;
    public static volatile int lastSentCode = -1;

    private static Context appCtx;

    public static void attach(Context c) {
        if (c != null) appCtx = c.getApplicationContext();
    }

    public static void markHeard(int code) {
        lastHeardTs = System.currentTimeMillis();
        lastHeardCode = code;
    }

    /** 60 秒内听到过对方，算"声波互联" */
    public static boolean linked() {
        return lastHeardTs > 0 && System.currentTimeMillis() - lastHeardTs < 60000;
    }

    public static int agoMs() {
        return lastHeardTs <= 0 ? -1 : (int) (System.currentTimeMillis() - lastHeardTs);
    }

    /** 本机所属频组：平板走 B 组，其余走 A 组 */
    public static int ourGroup() {
        return "tablet".equals(AgentService.devName()) ? 1 : 0;
    }

    /** 对方频组 */
    public static int peerGroup() {
        return 1 - ourGroup();
    }

    // ======================= 发送 =======================

    /** 用本机频组发一帧码，阻塞到播完 */
    public static void say(int code, int vol) {
        sayInGroup(code, vol, ourGroup());
    }

    public static void sayInGroup(int code, int vol, int group) {
        sayInGroup(code, vol, group, REPEAT);
    }

    /** 只发 n 帧（轮转握手时一轮一帧就够，短才好碰） */
    public static void sayOnce(int code, int vol) {
        sayInGroup(code, vol, ourGroup(), 1);
    }

    public static void sayInGroup(int code, int vol, int group, int repeat) {
        if (group < 0 || group > 1) group = ourGroup();
        if (vol <= 0) vol = 90;
        if (repeat < 1) repeat = 1;
        short[] pcm = build(code, group, vol, repeat);
        play(pcm);
        lastSentTs = System.currentTimeMillis();
        lastSentCode = code & 0x0F;
    }

    /** 生成波形：repeat 帧带间隔 */
    private static short[] build(int code, int group, int vol, int repeat) {
        int c = code & 0x0F;
        int[] bits = new int[8];
        for (int i = 0; i < 4; i++) bits[i] = (c >> (3 - i)) & 1;
        for (int i = 0; i < 4; i++) bits[4 + i] = 1 - bits[i];      // 反码校验位

        int[] pair = TONE[group];
        double amp = 32767.0 * Math.min(vol, 100) / 100.0 * 0.9;

        int totalMs = repeat * FRAME_MS + (repeat - 1) * GAP_MS;
        short[] out = new short[RATE * totalMs / 1000 + RATE / 20];
        int idx = 0;
        for (int f = 0; f < repeat; f++) {
            idx = putTone(out, idx, F_LEAD, LEAD_MS, amp);
            for (int b : bits) {
                idx = putTone(out, idx, pair[b], BIT_MS, amp);
            }
            idx = putSilence(out, idx, TAIL_MS);
            if (f < repeat - 1) idx = putSilence(out, idx, GAP_MS);
        }
        return out;
    }

    private static int putTone(short[] out, int idx, int freq, int ms, double amp) {
        int len = RATE * ms / 1000;
        int fade = RATE * 5 / 1000;                 // 5ms 淡入淡出，别爆音
        double w = 2 * Math.PI * freq / (double) RATE;
        for (int i = 0; i < len && idx < out.length; i++) {
            double env = 1.0;
            if (i < fade) env = i / (double) fade;
            else if (i > len - fade) env = (len - i) / (double) fade;
            out[idx++] = (short) (Math.sin(w * i) * amp * env);
        }
        return idx;
    }

    private static int putSilence(short[] out, int idx, int ms) {
        int len = RATE * ms / 1000;
        for (int i = 0; i < len && idx < out.length; i++) out[idx++] = 0;
        return idx;
    }

    /**
     * 播放。媒体音量不够就临时顶到 85%，播完还原——不能因为用户把音量按小了就喊不出去，
     * 也不能把他听歌的音量永久改掉。
     */
    private static void play(short[] pcm) {
        AudioManager am = null;
        int oldVol = -1;
        if (appCtx != null) {
            try {
                am = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
                if (am != null) {
                    int maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    oldVol = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                    int want = (int) Math.round(maxVol * 0.85);
                    if (oldVol < want) am.setStreamVolume(AudioManager.STREAM_MUSIC, want, 0);
                }
            } catch (Throwable ignored) {
            }
        }
        AudioTrack t = null;
        try {
            t = new AudioTrack(AudioManager.STREAM_MUSIC, RATE,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(pcm.length * 2, 8192), AudioTrack.MODE_STATIC);
            t.write(pcm, 0, pcm.length);
            t.play();
            Thread.sleep(pcm.length * 1000L / RATE + 180);
        } catch (Throwable ignored) {
        } finally {
            try { if (t != null) t.stop(); } catch (Throwable ignored) { }
            try { if (t != null) t.release(); } catch (Throwable ignored) { }
            if (am != null && oldVol >= 0) {
                try { am.setStreamVolume(AudioManager.STREAM_MUSIC, oldVol, 0); } catch (Throwable ignored) { }
            }
        }
    }

    // ======================= 接收 =======================

    /**
     * 听 ms 毫秒。
     *
     * @param group 要解哪一组的频点；-1 表示自动取对方组，-2 表示两组都试
     * @return {heard, code, db, snr, frames, leads, group}
     *         heard 只在"至少两帧投票一致且校验通过"时为 1
     */
    public static double[] listen(int ms, int group) {
        double[] out = new double[]{0, -1, -99, 0, 0, 0, -1};
        if (ms < 1000) ms = 1000;
        if (ms > 12000) ms = 12000;
        short[] buf = record(ms);
        if (buf.length < RATE / 4) return out;
        out[2] = Math.round(db(buf) * 10) / 10.0;

        int g = group;
        if (g == -1) g = peerGroup();
        double[] best = null;
        int bestGroup = -1;
        if (g == -2) {
            for (int k = 0; k < 2; k++) {
                double[] r = analyze(buf, k);
                if (best == null || r[0] > best[0] || (r[0] == best[0] && r[1] >= 0 && best[1] < 0)) {
                    best = r; bestGroup = k;
                }
            }
        } else {
            best = analyze(buf, g);
            bestGroup = g;
        }
        if (best == null) return out;
        out[0] = best[0];
        out[1] = best[1];
        out[3] = Math.round(best[2] * 10) / 10.0;
        out[4] = best[3];
        out[5] = best[4];
        out[6] = bestGroup;
        return out;
    }

    /**
     * 分析一段录音，看里面有没有 group 组的有效帧。
     *
     * @return {heard, code, snrDb, votes, leads}
     */
    private static double[] analyze(short[] buf, int group) {
        int[] pair = TONE[group];
        double noise = noiseFloor(buf);
        double thLead = Math.max(0.004, noise * 6.0);
        double thBit = Math.max(0.003, noise * 3.5);

        List<int[]> leads = findLeads(buf, thLead, pair);
        if (leads.isEmpty()) return new double[]{0, -1, 0, 0, 0};

        Map<Integer, Integer> votes = new HashMap<>();
        Map<Integer, Double> confOf = new HashMap<>();
        double bestSnr = 0;
        for (int[] ld : leads) {
            double leadAmp = ld[2] / 32768.0;
            // 粗区间的中心误差有 ±15ms，落到 80ms 的 bit 上就是串位。
            // 用水门限把前导的真实起点扫出来，误差压到 ±3ms 以内。
            int leadStart = refineLeadStart(buf, ld[0], ld[1]);
            int start = leadStart + LEAD_MS * RATE / 1000;        // 数据起点
            int bitLen = BIT_MS * RATE / 1000;
            int guard = bitLen * 15 / 100;                        // 两端各留 15%，抗多径涂抹
            int core = bitLen - 2 * guard;
            if (start + 8 * bitLen > buf.length) continue;

            // 再做 ±8ms 的微调，挑置信度最高的那个对齐点
            int[] bits = null;
            double bestConf = 0;
            for (int d = -8; d <= 8; d += 2) {
                int st = start + d * RATE / 1000;
                if (st < 0 || st + 8 * bitLen > buf.length) continue;
                int[] cand = new int[8];
                boolean weak = false;
                double minConf = 1;
                for (int i = 0; i < 8; i++) {
                    int off = st + guard + i * bitLen;
                    double e0 = tone(buf, off, core, pair[0]);
                    double e1 = tone(buf, off, core, pair[1]);
                    double mx = Math.max(e0, e1);
                    if (mx < thBit) { weak = true; break; }
                    cand[i] = e1 > e0 ? 1 : 0;
                    double cf = (mx <= 0) ? 0 : Math.abs(e1 - e0) / mx;
                    if (cf < minConf) minConf = cf;               // 最差的一位说了算
                }
                if (weak) continue;
                if (minConf > bestConf) { bestConf = minConf; bits = cand; }
            }
            if (bits == null || bestConf < 0.12) continue;          // 两个频点分不开，不算数
            // 反码自校验：后四位必须是前四位的反
            if ((bits[0] + bits[4]) != 1 || (bits[1] + bits[5]) != 1
                    || (bits[2] + bits[6]) != 1 || (bits[3] + bits[7]) != 1) continue;

            int code = (bits[0] << 3) | (bits[1] << 2) | (bits[2] << 1) | bits[3];
            Integer v = votes.get(code);
            votes.put(code, v == null ? 1 : v + 1);
            Double pc = confOf.get(code);
            if (pc == null || bestConf > pc) confOf.put(code, bestConf);
            double snr = 20 * Math.log10(Math.max(leadAmp, 1e-6) / Math.max(noise, 1e-6));
            if (snr > bestSnr) bestSnr = snr;
        }
        if (votes.isEmpty()) return new double[]{0, -1, 0, 0, leads.size()};

        int bestCode = -1, bestVote = 0;
        for (Map.Entry<Integer, Integer> e : votes.entrySet()) {
            if (e.getValue() > bestVote) { bestVote = e.getValue(); bestCode = e.getKey(); }
        }
        // 两帧同码最稳；半双工抢时隙时窗口常常只够覆盖一帧，
        // 单帧若置信度极高（反码本身已是 4 位校验）也认，否则轮转握手永远凑不齐两票。
        Double bc = confOf.get(bestCode);
        int heard = (bestVote >= 2 || (bestVote == 1 && bc != null && bc > 0.20)) ? 1 : 0;
        return new double[]{heard, bestCode, bestSnr, bestVote, leads.size()};
    }

    /** 找前导哨：20ms 窗、10ms 步长，连续 50ms 以上超过门限，且明显压过本组两个数据频点 */
    private static List<int[]> findLeads(short[] buf, double th, int[] pair) {
        int win = RATE * 20 / 1000;
        int hop = RATE * 10 / 1000;
        List<int[]> out = new ArrayList<>();
        if (buf.length < win + hop) return out;

        int n = (buf.length - win) / hop + 1;
        boolean in = false;
        int s = -1, peakAt = -1;
        double peak = 0;
        for (int i = 0; i < n; i++) {
            int off = i * hop;
            double v = tone(buf, off, win, F_LEAD);
            boolean on = v > th;
            if (on) {
                if (!in) { in = true; s = i; peak = 0; peakAt = i; }
                if (v > peak) { peak = v; peakAt = i; }
            }
            if ((!on || i == n - 1) && in) {
                in = false;
                int end = i;
                if (end - s >= 5) {                            // ≥50ms 才当前导
                    int po = peakAt * hop;
                    double o0 = tone(buf, po, win, pair[0]);
                    double o1 = tone(buf, po, win, pair[1]);
                    double other = Math.max(o0, o1);
                    if (other < peak * 0.55) {                 // 前导要压过数据频点，排除语音
                        out.add(new int[]{s * hop, end * hop + win, (int) (peak * 32768)});
                    }
                }
            }
        }
        // 一帧的两个前导不可能挨得比 810ms 更近；能量凹陷可能把同一帧切成两段，这里合掉
        List<int[]> dedup = new ArrayList<>();
        for (int[] c : out) {
            int cx = (c[0] + c[1]) / 2;
            boolean dup = false;
            for (int[] d : dedup) {
                if (Math.abs((d[0] + d[1]) / 2 - cx) < RATE * 400 / 1000) { dup = true; break; }
            }
            if (!dup) dedup.add(c);
        }
        return dedup;
    }

    /**
     * 在前导粗区间附近用 10ms 窗、1ms 步长扫一遍，找能量升到峰值一半的那个点。
     * 该窗的中心正好压在前导起点上，所以起点 = 命中点 + 半窗。
     * 粗定位（20ms 窗 / 10ms 步长）只能给到 ±15ms，这一步能压到 ±3ms。
     */
    private static int refineLeadStart(short[] buf, int lo, int hi) {
        int win = RATE * 10 / 1000;
        int step = RATE / 1000;
        int from = Math.max(0, lo - RATE * 40 / 1000);
        int to = Math.min(buf.length - win, hi + RATE * 40 / 1000);
        if (to <= from) return (lo + hi) / 2;
        double peak = 0;
        for (int p = from; p <= to; p += step) {
            double v = tone(buf, p, win, F_LEAD);
            if (v > peak) peak = v;
        }
        if (peak <= 0) return (lo + hi) / 2;
        double half = peak * 0.5;
        for (int p = from; p <= to; p += step) {
            if (tone(buf, p, win, F_LEAD) >= half) return p + win / 2;
        }
        return (lo + hi) / 2;
    }

    /** 底噪：把录音切成 20ms 帧算 RMS，取 15 百分位 */
    private static double noiseFloor(short[] buf) {
        int step = RATE * 20 / 1000;
        int cnt = buf.length / step;
        if (cnt <= 0) return 0.01;
        double[] arr = new double[cnt];
        for (int i = 0; i < cnt; i++) {
            double s = 0;
            int off = i * step;
            for (int j = 0; j < step; j++) {
                double v = buf[off + j] / 32768.0;
                s += v * v;
            }
            arr[i] = Math.sqrt(s / step);
        }
        java.util.Arrays.sort(arr);
        int idx = Math.max(0, cnt * 15 / 100);
        return arr[idx];
    }

    private static double db(short[] buf) {
        double s = 0;
        for (short v : buf) {
            double d = v / 32768.0;
            s += d * d;
        }
        double rms = buf.length > 0 ? Math.sqrt(s / buf.length) : 0;
        return 20 * Math.log10(Math.max(rms, 1e-6));
    }

    /** 单频能量（归一化幅度），支持任意偏移与长度 */
    private static double tone(short[] x, int off, int len, double freq) {
        if (off < 0) off = 0;
        if (off >= x.length) return 0;
        if (off + len > x.length) len = x.length - off;
        if (len <= 8) return 0;
        double w = 2 * Math.PI * freq / (double) RATE;
        double coeff = 2 * Math.cos(w);
        double s1 = 0, s2 = 0, s0;
        for (int i = 0; i < len; i++) {
            s0 = (x[off + i] / 32768.0) + coeff * s1 - s2;
            s2 = s1;
            s1 = s0;
        }
        double p = s1 * s1 + s2 * s2 - coeff * s1 * s2;
        return Math.sqrt(Math.max(p, 0)) / len;
    }

    /** 整段录满 ms 毫秒再返回，录不满就返回实际长度 */
    private static short[] record(int ms) {
        int want = RATE * ms / 1000;
        short[] buf = new short[want];
        int minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) minBuf = 8192;
        AudioRecord r = new AudioRecord(MediaRecorder.AudioSource.MIC, RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                Math.max(minBuf, RATE));
        try {
            r.startRecording();
            int got = 0, dead = 0;
            while (got < want) {
                int n = r.read(buf, got, Math.min(4096, want - got));
                if (n <= 0) {
                    if (++dead > 60) break;
                    continue;
                }
                dead = 0;
                got += n;
            }
            return got == want ? buf : java.util.Arrays.copyOf(buf, got);
        } catch (Throwable ignored) {
            return new short[0];
        } finally {
            try { r.stop(); } catch (Throwable ignored) { }
            try { r.release(); } catch (Throwable ignored) { }
        }
    }

    // ======================= 自检 =======================

    /**
     * 自环：先开麦，再把本机的声音放出去，录回来自己解。
     * 验证的是"喇叭会响、麦会收、码解得开"这三件事。
     *
     * @return {ok, code, db, snr, frames, leads, 0}
     */
    public static double[] selftest(int code) {
        double[] out = new double[]{0, -1, -99, 0, 0, 0, 0};
        final int code4 = code & 0x0F;
        int want = RATE * 3300 / 1000;
        short[] buf = new short[want];
        int minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) minBuf = 8192;
        AudioRecord r = new AudioRecord(MediaRecorder.AudioSource.MIC, RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                Math.max(minBuf, RATE));
        try {
            r.startRecording();
            Thread player = new Thread(new Runnable() {
                @Override public void run() {
                    try { Thread.sleep(150); } catch (InterruptedException ignored) { }
                    play(build(code4, ourGroup(), 40, 2));      // 音量压低，别把自己的麦顶爆
                }
            }, "sonic-selftest");
            player.start();
            int got = 0, dead = 0;
            while (got < want) {
                int n = r.read(buf, got, Math.min(4096, want - got));
                if (n <= 0) { if (++dead > 60) break; continue; }
                dead = 0;
                got += n;
            }
            try { player.join(3500); } catch (InterruptedException ignored) { }
            if (got < RATE / 2) return out;
            short[] use = got == want ? buf : java.util.Arrays.copyOf(buf, got);
            out[2] = Math.round(db(use) * 10) / 10.0;
            double[] a = analyze(use, ourGroup());   // 自环，解自己的组
            out[1] = a[1];
            out[3] = Math.round(a[2] * 10) / 10.0;
            out[4] = a[3];
            out[5] = a[4];
            out[0] = (a[0] > 0 && (int) a[1] == code4) ? 1 : 0;
        } catch (Throwable ignored) {
        } finally {
            try { r.stop(); } catch (Throwable ignored) { }
            try { r.release(); } catch (Throwable ignored) { }
        }
        return out;
    }
}
