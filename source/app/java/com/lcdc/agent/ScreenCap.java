package com.lcdc.agent;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.util.Log;
import android.view.WindowManager;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * 方案3主干：本机 MediaProjection 截图，缩放后 JPEG 压缩，回传云端做 VL 定位。
 * 授权需人工点一次（Activity 内），之后服务持有 projection 长期可用。
 */
public class ScreenCap {

    private static final String TAG = "LcdcCap";
    public static volatile String lastErr = "";
    private static MediaProjection mp;
    private static VirtualDisplay vd;
    private static ImageReader ir;
    private static int sw, sh, sdpi;
    private static volatile boolean ready = false;

    public static boolean isReady() { return ready; }

    public static String stateText() { return ready ? "已授权 " + sw + "x" + sh : "未授权"; }

    public static int[] size() { return new int[]{sw, sh}; }

    /** 当前缓存帧的年龄（ms），-1 表示无缓存 */
    public static long lastAgeMs() {
        if (streaming) {
            synchronized (BUF) {
                Frame f = BUF.peekLast();
                if (f != null) return System.currentTimeMillis() - f.ts;
            }
        }
        return sCache == null ? -1 : System.currentTimeMillis() - sCacheTs;
    }

    /** Activity 拿到授权结果后调用 */
    public static void start(Context ctx, int resultCode, Intent data) {
        try {
            sCtx = ctx.getApplicationContext();
            stop();
            MediaProjectionManager mgr = (MediaProjectionManager)
                    ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            mp = mgr.getMediaProjection(resultCode, data);
            if (mp == null) {
                lastErr = "getMediaProjection null code=" + resultCode;
                Log.e(TAG, lastErr);
                return;
            }
            if (Build.VERSION.SDK_INT >= 34) {
                mp.registerCallback(new MediaProjection.Callback() {
                    @Override public void onStop() {
                        ready = false;
                        lastErr = "projection stopped by system";
                        Log.w(TAG, lastErr);
                    }
                }, null);
            }
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            android.util.DisplayMetrics m = new android.util.DisplayMetrics();
            boolean got = false;
            // Application Context 没有关联 display，Android 14+ 调 ctx.getDisplay() 会抛
            // UnsupportedOperationException，必须走 DisplayManager 取默认屏
            try {
                DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
                android.view.Display d = dm == null ? null : dm.getDisplay(android.view.Display.DEFAULT_DISPLAY);
                if (d != null) { d.getRealMetrics(m); got = true; }
            } catch (Throwable ignored) { }
            if (!got) wm.getDefaultDisplay().getRealMetrics(m);
            sw = m.widthPixels;
            sh = m.heightPixels;
            sdpi = m.densityDpi;
            ir = ImageReader.newInstance(sw, sh, PixelFormat.RGBA_8888, 2);
            vd = mp.createVirtualDisplay("lcdc-cap", sw, sh, sdpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, ir.getSurface(), null, null);
            ready = vd != null;
            lastErr = ready ? "" : "createVirtualDisplay null";
            Log.i(TAG, "start " + sw + "x" + sh + " dpi=" + sdpi + " ok=" + ready);
        } catch (Throwable e) {
            ready = false;
            lastErr = "start fail: " + e;
            Log.e(TAG, "start fail", e);
        }
    }

    private static volatile Bitmap sCache;   // 屏幕静止时 MediaProjection 不产帧，用上一帧兜底
    private static volatile long sCacheTs = 0;

    /** 取一帧→裁剪→缩放到 maxW→JPEG；屏幕没变化时复用上一帧 */
    public static synchronized byte[] capture(int maxW, int quality) throws Exception {
        if (!ready || ir == null) throw new IllegalStateException("projection not authorized");
        if (streaming) {                       // 连采中：直接给最新缓冲帧，避免跟采集线程抢 ImageReader
            byte[] hot = newestJpg();
            if (hot != null) return hot;
        }
        Image img = null;
        long t0 = System.currentTimeMillis();
        while (img == null && System.currentTimeMillis() - t0 < 250) {
            img = ir.acquireLatestImage();
            if (img == null) Thread.sleep(10);
        }
        Bitmap src = null;
        if (img != null) {
            Bitmap full = null, crop = null;
            try {
                ByteBuffer buf = img.getPlanes()[0].getBuffer();
                int rowStride = img.getPlanes()[0].getRowStride();
                int pixStride = img.getPlanes()[0].getPixelStride();
                int bw = img.getWidth(), bh = img.getHeight();
                int paddedW = bw + Math.max(0, (rowStride - pixStride * bw) / pixStride);
                full = Bitmap.createBitmap(paddedW, bh, Bitmap.Config.ARGB_8888);
                full.copyPixelsFromBuffer(buf);
                crop = Bitmap.createBitmap(full, 0, 0, bw, bh);
                Bitmap old = sCache;
                sCache = crop;              // 缓存最新整帧
                sCacheTs = System.currentTimeMillis();
                src = crop;
                if (old != null && old != crop) old.recycle();
                if (full != crop) full.recycle();
            } finally {
                try { img.close(); } catch (Exception ignored) { }
            }
        } else {
            src = sCache;
            if (src == null) throw new IllegalStateException("no frame and no cache");
        }
        Bitmap scaled = null;
        try {
            int bw = src.getWidth(), bh = src.getHeight();
            int outW = maxW > 0 && bw > maxW ? maxW : bw;
            int outH = Math.max(1, (int) ((float) outW * bh / bw));
            scaled = Bitmap.createScaledBitmap(src, outW, outH, true);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            scaled.compress(Bitmap.CompressFormat.JPEG, Math.max(1, Math.min(100, quality)), bos);
            return bos.toByteArray();
        } finally {
            if (scaled != null && scaled != src) scaled.recycle();
        }
    }

    // ================= 连采模式（设备侧环形缓冲，一次回一批） =================
    // 设计：一条常驻线程不停 acquireLatestImage -> 缩放 -> JPEG，只把最近 keep 帧留在内存。
    // 取帧方一次请求拿一批，帧率不再被"每次往返一个帧"卡死；屏幕静止时自然不出新帧。

    public static class Frame {
        public final long seq, ts;
        public final byte[] jpg;
        public final int w, h;
        Frame(long seq, long ts, byte[] jpg, int w, int h) {
            this.seq = seq; this.ts = ts; this.jpg = jpg; this.w = w; this.h = h;
        }
    }

    private static volatile boolean streaming = false;
    private static Thread sThread = null;
    private static Context sCtx = null;
    private static android.os.PowerManager.WakeLock sWake = null;
    private static int sMaxW = 720, sQ = 55, sKeep = 3;
    private static long sMinGapMs = 160, sSeq = 0, sFrames = 0, sDropped = 0;
    private static final java.util.ArrayDeque<Frame> BUF = new java.util.ArrayDeque<Frame>();

    public static boolean isStreaming() { return streaming; }

    public static byte[] newestJpg() {
        synchronized (BUF) {
            Frame f = BUF.peekLast();
            return f == null ? null : f.jpg;
        }
    }

    public static synchronized boolean streamOn(int maxW, int q, int fps, int keep) {
        if (!ready || ir == null) return false;
        sMaxW = Math.max(160, maxW);
        sQ = Math.max(1, Math.min(100, q));
        sKeep = Math.max(1, Math.min(8, keep));
        sMinGapMs = Math.max(40, 1000 / Math.max(1, Math.min(30, fps)));
        if (!streaming) {                       // 重复 on 不清计数、不清缓冲（幂等）
            synchronized (BUF) { BUF.clear(); }
            sSeq = 0; sFrames = 0; sDropped = 0;
        }
        streaming = true;
        wakeAcquire();
        if (sThread == null || !sThread.isAlive()) {
            sThread = new Thread(new Runnable() {
                @Override public void run() { streamLoop(); }
            }, "lcdc-stream");
            sThread.setDaemon(true);
            sThread.start();
        }
        Log.i(TAG, "stream on maxW=" + sMaxW + " q=" + sQ + " gap=" + sMinGapMs + " keep=" + sKeep);
        return true;
    }

    /** 连采期间保持亮屏：屏幕一黑，MediaProjection 就不再产出新帧（这是"帧重复"的真因） */
    private static void wakeAcquire() {        try {
            if (sCtx == null || sWake != null) return;
            android.os.PowerManager pm = (android.os.PowerManager) sCtx.getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            @SuppressWarnings("deprecation")
            android.os.PowerManager.WakeLock w = pm.newWakeLock(
                    android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                            | android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "lcdc:stream");
            w.setReferenceCounted(false);
            w.acquire(30 * 60 * 1000L);
            sWake = w;
            Log.i(TAG, "wake lock acquired");
        } catch (Throwable e) {
            Log.w(TAG, "wake lock fail", e);
        }
    }

    private static void wakeRelease() {
        try {
            if (sWake != null) { sWake.release(); sWake = null; Log.i(TAG, "wake lock released"); }
        } catch (Throwable ignored) { }
    }

    /** 手动唤醒一次（不开流也能亮屏），供 framehub / 自愈脚本调用 */
    public static boolean wake() {
        try {
            wakeAcquire();
            return sWake != null;
        } catch (Throwable e) {
            return false;
        }
    }

    public static synchronized void streamOff() {
        streaming = false;
        wakeRelease();
        Log.i(TAG, "stream off frames=" + sFrames);
    }

    private static void streamLoop() {
        while (streaming) {
            long t0 = System.currentTimeMillis();
            Image img = null;
            try { img = ir == null ? null : ir.acquireLatestImage(); } catch (Throwable ignored) { }
            if (img != null) {
                try {
                    Frame f = encodeFrame(img, sMaxW, sQ);
                    if (f != null) {
                        synchronized (BUF) {
                            BUF.addLast(f);
                            while (BUF.size() > sKeep) { BUF.removeFirst(); sDropped++; }
                        }
                        sFrames++;
                    }
                } catch (Throwable e) {
                    Log.w(TAG, "stream frame fail", e);
                } finally {
                    try { img.close(); } catch (Exception ignored) { }
                }
            } else {
                try { Thread.sleep(5); } catch (InterruptedException ignored) { }
            }
            long cost = System.currentTimeMillis() - t0;
            if (cost < sMinGapMs) {
                try { Thread.sleep(sMinGapMs - cost); } catch (InterruptedException ignored) { }
            }
        }
    }

    /** 一帧 Image -> 缩放 -> JPEG（不依赖 capture() 的缓存逻辑） */
    private static Frame encodeFrame(Image img, int maxW, int q) {
        Bitmap full = null, crop = null, scaled = null;
        try {
            ByteBuffer buf = img.getPlanes()[0].getBuffer();
            int rowStride = img.getPlanes()[0].getRowStride();
            int pixStride = img.getPlanes()[0].getPixelStride();
            int bw = img.getWidth(), bh = img.getHeight();
            int paddedW = bw + Math.max(0, (rowStride - pixStride * bw) / pixStride);
            full = Bitmap.createBitmap(paddedW, bh, Bitmap.Config.ARGB_8888);
            full.copyPixelsFromBuffer(buf);
            crop = Bitmap.createBitmap(full, 0, 0, bw, bh);
            int outW = maxW > 0 && bw > maxW ? maxW : bw;
            int outH = Math.max(1, (int) ((float) outW * bh / bw));
            scaled = Bitmap.createScaledBitmap(crop, outW, outH, true);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            scaled.compress(Bitmap.CompressFormat.JPEG, q, bos);
            return new Frame(++sSeq, System.currentTimeMillis(), bos.toByteArray(), outW, outH);
        } catch (Throwable e) {
            return null;
        } finally {
            if (scaled != null && scaled != crop) scaled.recycle();
            if (crop != null && crop != full) crop.recycle();
            if (full != null) full.recycle();
        }
    }

    /** 取最近 n 帧（按时间正序），供一次性回传 */
    public static java.util.List<Frame> batch(int n) {
        java.util.ArrayList<Frame> out = new java.util.ArrayList<Frame>();
        synchronized (BUF) {
            int from = Math.max(0, BUF.size() - Math.max(1, n));
            int i = 0;
            for (Frame f : BUF) { if (i++ >= from) out.add(f); }
        }
        return out;
    }

    public static String[] stats() {
        synchronized (BUF) {
            return new String[]{String.valueOf(BUF.size()), String.valueOf(sFrames), String.valueOf(sDropped)};
        }
    }

    public static void stop() {
        ready = false;
        streaming = false;
        try { if (vd != null) vd.release(); } catch (Exception ignored) { }
        try { if (ir != null) ir.close(); } catch (Exception ignored) { }
        try { if (mp != null) mp.stop(); } catch (Exception ignored) { }
        vd = null; ir = null; mp = null;
    }

    public static Intent requestIntent(Context ctx) {
        MediaProjectionManager mgr = (MediaProjectionManager)
                ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        return mgr.createScreenCaptureIntent();
    }

    public static void launchRequest(Activity a, int reqCode) {
        try {
            a.startActivityForResult(requestIntent(a), reqCode);
        } catch (Throwable e) {
            Log.e(TAG, "launchRequest fail", e);
        }
    }
}
