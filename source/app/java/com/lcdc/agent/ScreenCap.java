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
        return sCache == null ? -1 : System.currentTimeMillis() - sCacheTs;
    }

    /** Activity 拿到授权结果后调用 */
    public static void start(Context ctx, int resultCode, Intent data) {
        try {
            stop();
            MediaProjectionManager mgr = (MediaProjectionManager)
                    ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            mp = mgr.getMediaProjection(resultCode, data);
            if (mp == null) {
                Log.e(TAG, "getMediaProjection null (code=" + resultCode + ")");
                return;
            }
            if (Build.VERSION.SDK_INT >= 34) {
                mp.registerCallback(new MediaProjection.Callback() {
                    @Override public void onStop() {
                        ready = false;
                        Log.w(TAG, "projection stopped by system");
                    }
                }, null);
            }
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            android.util.DisplayMetrics m = new android.util.DisplayMetrics();
            boolean got = false;
            if (Build.VERSION.SDK_INT >= 30 && ctx.getDisplay() != null) {
                try { ctx.getDisplay().getRealMetrics(m); got = true; } catch (Throwable ignored) { }
            }
            if (!got) wm.getDefaultDisplay().getRealMetrics(m);
            sw = m.widthPixels;
            sh = m.heightPixels;
            sdpi = m.densityDpi;
            ir = ImageReader.newInstance(sw, sh, PixelFormat.RGBA_8888, 2);
            vd = mp.createVirtualDisplay("lcdc-cap", sw, sh, sdpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, ir.getSurface(), null, null);
            ready = vd != null;
            Log.i(TAG, "start " + sw + "x" + sh + " dpi=" + sdpi + " ok=" + ready);
        } catch (Throwable e) {
            ready = false;
            Log.e(TAG, "start fail", e);
        }
    }

    private static volatile Bitmap sCache;   // 屏幕静止时 MediaProjection 不产帧，用上一帧兜底
    private static volatile long sCacheTs = 0;

    /** 取一帧→裁剪→缩放到 maxW→JPEG；屏幕没变化时复用上一帧 */
    public static synchronized byte[] capture(int maxW, int quality) throws Exception {
        if (!ready || ir == null) throw new IllegalStateException("projection not authorized");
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

    public static void stop() {
        ready = false;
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
