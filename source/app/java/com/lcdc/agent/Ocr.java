package com.lcdc.agent;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;

/**
 * 设备端离线 OCR：PP-OCRv4 det + rec（onnxruntime）。
 * 全屏识别，返回“文字 + 屏幕坐标”，供 agent 直接点击/判读，不用把图传回云端。
 * 检测后处理针对截图场景做了简化：prob map 先做行带切分，再在行带内做列段切分。
 */
public class Ocr {

    private static final String TAG = "LcdcOcr";
    private static final int DET_SIDE = 736;      // 短边缩放到 736（limit_type=min）
    private static final int REC_H = 48;
    private static final int REC_W = 320;
    private static final float DET_TH = 0.30f;    // 二值化
    private static final float BOX_TH = 0.50f;    // 框平均置信度下限

    private static volatile boolean inited = false;
    private static volatile String initErr = "";
    private static OrtEnvironment env;
    private static OrtSession detS, recS;
    private static String detInName = "x", recInName = "x";
    private static String[] keys;                 // keys[0]=blank, keys[1..n]=字符, keys[n+1]=" "

    // ============ 初始化 ============

    public static synchronized boolean init(Context c) {
        if (inited) return true;
        long t0 = System.currentTimeMillis();
        try {
            File dir = new File(c.getFilesDir(), "ocr");
            if (!dir.exists()) dir.mkdirs();
            File detF = new File(dir, "det.onnx");
            File recF = new File(dir, "rec.onnx");
            if (!detF.exists()) copyAsset(c, "models/det.onnx", detF);
            if (!recF.exists()) copyAsset(c, "models/rec.onnx", recF);

            if (keys == null) keys = loadKeys(c);

            env = OrtEnvironment.getEnvironment();
            OrtSession.SessionOptions so = new OrtSession.SessionOptions();
            so.setIntraOpNumThreads(2);
            so.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
            detS = env.createSession(detF.getAbsolutePath(), so);
            recS = env.createSession(recF.getAbsolutePath(), so);
            detInName = detS.getInputNames().iterator().next();
            recInName = recS.getInputNames().iterator().next();
            inited = true;
            Log.i(TAG, "ocr ready " + (System.currentTimeMillis() - t0) + "ms keys=" + keys.length);
        } catch (Throwable e) {
            initErr = String.valueOf(e);
            Log.e(TAG, "ocr init fail", e);
        }
        return inited;
    }

    public static String state() {
        return inited ? ("ready " + (keys == null ? 0 : keys.length)) : ("fail " + initErr);
    }

    private static void copyAsset(Context c, String name, File dst) throws Exception {
        InputStream in = c.getAssets().open(name);
        FileOutputStream out = new FileOutputStream(dst);
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        out.close();
        in.close();
    }

    private static String[] loadKeys(Context c) throws Exception {
        InputStream in = c.getAssets().open("models/keys.txt");
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        String all = bo.toString("UTF-8");
        String[] raw = all.split("\n");
        String[] k = new String[raw.length + 2];
        k[0] = "";                       // blank
        for (int i = 0; i < raw.length; i++) k[i + 1] = raw[i];
        k[k.length - 1] = " ";           // space
        return k;
    }

    // ============ 对外入口 ============

    /** 全屏识别当前画面：返回 [{t, b:[l,t,r,b], s}]，坐标为原图像素 */
    public static JSONArray scan(Bitmap src, int maxSide, float minScore) throws Exception {
        long t0 = System.currentTimeMillis();
        JSONArray out = new JSONArray();
        int W = src.getWidth(), H = src.getHeight();
        // det 缩放
        float scale = (float) DET_SIDE / Math.min(W, H);
        int dw = ((int) (W * scale) + 31) / 32 * 32;
        int dh = ((int) (H * scale) + 31) / 32 * 32;
        Bitmap dimg = Bitmap.createBitmap(dw, dh, Bitmap.Config.ARGB_8888);
        float sx = (float) dw / W, sy = (float) dh / H;
        int realW = Math.max(1, Math.min(dw, (int) (W * scale)));
        int realH = Math.max(1, Math.min(dh, (int) (H * scale)));
        Canvas cv = new Canvas(dimg);
        cv.drawColor(0xFF000000);
        cv.drawBitmap(src, new Rect(0, 0, W, H), new Rect(0, 0, realW, realH), new Paint(Paint.FILTER_BITMAP_FLAG));

        float[][][] prob = detRun(dimg, dw, dh);      // [1][dh][dw]
        dimg.recycle();

        List<int[]> boxes = findBoxes(prob, realW, realH, W, H, scale);
        for (int[] b : boxes) {
            int l = Math.max(0, b[0]), t = Math.max(0, b[1]);
            int r = Math.min(W, b[2]), bo2 = Math.min(H, b[3]);
            if (r - l < 8 || bo2 - t < 8) continue;
            Bitmap sub = Bitmap.createBitmap(src, l, t, r - l, bo2 - t);
            Object[] rr = recRun(sub);
            sub.recycle();
            if (rr == null) continue;
            String txt = (String) rr[0];
            float sc = (Float) rr[1];
            if (txt == null || txt.trim().isEmpty() || sc < minScore) continue;
            JSONObject o = new JSONObject();
            o.put("t", txt);
            JSONArray bb = new JSONArray();
            bb.put(l); bb.put(t); bb.put(r); bb.put(bo2);
            o.put("b", bb);
            o.put("s", Math.round(sc * 100) / 100.0);
            out.put(o);
            if (out.length() >= (maxSide > 0 ? maxSide : 200)) break;
        }
        Log.i(TAG, "scan " + out.length() + " blocks in " + (System.currentTimeMillis() - t0) + "ms");
        return out;
    }

    // ============ det ============

    private static float[][][] detRun(Bitmap img, int w, int h) throws Exception {
        float[] buf = new float[3 * w * h];
        int[] px = new int[w * h];
        img.getPixels(px, 0, w, 0, 0, w, h);
        int plane = w * h;
        for (int i = 0; i < px.length; i++) {
            int p = px[i];
            int r = (p >> 16) & 0xFF, g = (p >> 8) & 0xFF, b = p & 0xFF;
            buf[i] = r / 127.5f - 1f;
            buf[plane + i] = g / 127.5f - 1f;
            buf[2 * plane + i] = b / 127.5f - 1f;
        }
        OnnxTensor in = OnnxTensor.createTensor(env, FloatBuffer.wrap(buf), new long[]{1, 3, h, w});
        OrtSession.Result res = detS.run(Collections.singletonMap(detInName, in));
        OnnxTensor o = (OnnxTensor) res.get(0);
        long[] sh = o.getInfo().getShape();     // [1,1,H,W]
        int oh = (int) sh[2], ow = (int) sh[3];
        FloatBuffer fb = o.getFloatBuffer();
        float[][][] out = new float[1][oh][ow];
        for (int y = 0; y < oh; y++) for (int x = 0; x < ow; x++) out[0][y][x] = fb.get(y * ow + x);
        res.close(); in.close();
        return out;
    }

    /** prob map → 文本框（行带切分 + 行内列段切分），坐标换算回原图 */
    private static List<int[]> findBoxes(float[][][] prob, int realW, int realH, int W, int H, float scale) {
        float[][] m = prob[0];
        int mh = m.length, mw = m[0].length;
        // 有效区域（排除 pad）
        int ew = Math.min(mw, Math.max(1, (int) (realW * (float) mw / mw)));
        int eh = Math.min(mh, Math.max(1, (int) (realH * (float) mh / mh)));
        float kx = (float) W / Math.max(1, realW);   // 模型坐标 → 原图
        float ky = (float) H / Math.max(1, realH);

        boolean[][] hit = new boolean[mh][mw];
        for (int y = 0; y < eh; y++)
            for (int x = 0; x < ew; x++) hit[y][x] = m[y][x] > DET_TH;

        List<int[]> boxes = new ArrayList<>();
        int y = 0;
        while (y < eh) {
            int rowCnt = 0;
            for (int x = 0; x < ew; x++) if (hit[y][x]) rowCnt++;
            if (rowCnt < 2) { y++; continue; }
            int y2 = y;
            while (y2 + 1 < eh) {
                int c = 0;
                for (int x = 0; x < ew; x++) if (hit[y2 + 1][x]) c++;
                if (c < 2) break;
                y2++;
            }
            // 行带 [y, y2] 内按列切段
            int x = 0;
            while (x < ew) {
                int colCnt = 0;
                for (int yy = y; yy <= y2; yy++) if (hit[yy][x]) colCnt++;
                if (colCnt == 0) { x++; continue; }
                int x2 = x;
                int gap = 0;
                while (x2 + 1 < ew) {
                    int c = 0;
                    for (int yy = y; yy <= y2; yy++) if (hit[yy][x2 + 1]) c++;
                    if (c == 0) { if (++gap > Math.max(6, (y2 - y + 1))) break; }
                    else gap = 0;
                    x2++;
                }
                int bw = x2 - x, bh = y2 - y + 1;
                if (bw >= 4 && bh >= 4) {
                    int l = (int) (x * kx), t = (int) (y * ky);
                    int r = (int) ((x2 + 1) * kx), b = (int) ((y2 + 1) * ky);
                    // 上下各留 10% 余量，避免切掉笔画
                    int pad = Math.max(2, bh / 10);
                    t = Math.max(0, t - (int) (pad * ky));
                    b = Math.min(H, b + (int) (pad * ky));
                    if (scoreOf(m, x, y, x2, y2) >= BOX_TH) boxes.add(new int[]{l, t, r, b});
                }
                x = x2 + 2;
            }
            y = y2 + 2;
        }
        return boxes;
    }

    private static float scoreOf(float[][] m, int x1, int y1, int x2, int y2) {
        float sum = 0; int n = 0;
        for (int y = y1; y <= y2; y++)
            for (int x = x1; x <= x2; x++) { sum += m[y][x]; n++; }
        return n == 0 ? 0 : sum / n;
    }

    // ============ rec ============

    private static Object[] recRun(Bitmap sub) throws Exception {
        int h = sub.getHeight(), w = sub.getWidth();
        float ratio = (float) w / h;
        int rw = Math.min(REC_W, Math.max(8, (int) Math.ceil(REC_H * ratio)));
        float[] buf = new float[3 * REC_H * REC_W];
        java.util.Arrays.fill(buf, -1f);          // pad 归一化后 = -1
        Bitmap rs = Bitmap.createScaledBitmap(sub, rw, REC_H, true);
        int[] px = new int[rw * REC_H];
        rs.getPixels(px, 0, rw, 0, 0, rw, REC_H);
        rs.recycle();
        int plane = REC_H * REC_W;
        for (int y = 0; y < REC_H; y++) {
            for (int x = 0; x < rw; x++) {
                int p = px[y * rw + x];
                int r = (p >> 16) & 0xFF, g = (p >> 8) & 0xFF, b = p & 0xFF;
                buf[y * REC_W + x] = r / 127.5f - 1f;
                buf[plane + y * REC_W + x] = g / 127.5f - 1f;
                buf[2 * plane + y * REC_W + x] = b / 127.5f - 1f;
            }
        }
        OnnxTensor in = OnnxTensor.createTensor(env, FloatBuffer.wrap(buf), new long[]{1, 3, REC_H, REC_W});
        OrtSession.Result res = recS.run(Collections.singletonMap(recInName, in));
        OnnxTensor o = (OnnxTensor) res.get(0);
        long[] sh = o.getInfo().getShape();      // [1, T, C]
        int T = (int) sh[1], C = (int) sh[2];
        FloatBuffer fb = o.getFloatBuffer();
        StringBuilder sb = new StringBuilder();
        float scoreSum = 0; int scoreN = 0;
        int prev = -1;
        for (int t = 0; t < T; t++) {
            int best = 0;
            float bestV = -1f;
            int base = t * C;
            for (int c = 0; c < C; c++) {
                float v = fb.get(base + c);
                if (v > bestV) { bestV = v; best = c; }
            }
            if (best != 0 && best != prev) {
                if (best < keys.length && keys[best] != null) sb.append(keys[best]);
                scoreSum += bestV; scoreN++;
            }
            prev = best;
        }
        res.close(); in.close();
        return new Object[]{sb.toString(), scoreN == 0 ? 0f : scoreSum / scoreN};
    }
}
