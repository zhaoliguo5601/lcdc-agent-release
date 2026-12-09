package com.lcdc.agent;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.opengl.Matrix;
import android.util.Log;
import android.view.TextureView;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.Random;

/**
 * 深空 + 夜景地球。
 *
 * 视觉参考花瓣测速首页，实现完全自绘：
 * 贴图是 NASA 公有领域夜景灯光图，球体网格、着色、星空点阵均由本类生成。
 *
 * 用 TextureView 而不是 GLSurfaceView：GLSurfaceView 的 surface 在窗口下层，
 * 会被布局背景遮住；TextureView 是普通 View，能和其他控件同层叠放。
 *
 * 两种姿态（setMode 切换，内部线性插值）：
 *   MODE_AMBIENT —— 球停在屏幕下方，只露上缘（首页态）
 *   MODE_FOCUS   —— 球放大飞到右侧，左半留在屏内（工作态）
 */
public class GlobeView extends TextureView implements TextureView.SurfaceTextureListener {

    private static final String TAG = "GlobeView";

    public static final int MODE_AMBIENT = 0;
    public static final int MODE_FOCUS = 1;

    private final GlobeRenderer renderer;
    private RenderThread thread;
    private volatile boolean running;

    public GlobeView(Context c) {
        super(c);
        renderer = new GlobeRenderer(c.getApplicationContext());
        setSurfaceTextureListener(this);
        setOpaque(true);
    }

    public void setMode(int mode) {
        renderer.setModeInternal(mode);
    }

    public int getMode() {
        return renderer.targetMode;
    }

    public void setSpin(boolean on) {
        renderer.spin = on;
    }

    public void reset() {
        renderer.snapToTarget();
    }

    // ------------------------------------------------------- TextureView 回调

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
        // 必须显式指定缓冲区尺寸，否则 SurfaceTexture 用默认尺寸，
        // 画面被拉伸到 View 大小 —— 球会变成椭圆、贴图糊成色块
        st.setDefaultBufferSize(Math.max(1, w), Math.max(1, h));
        thread = new RenderThread(st, w, h);
        running = true;
        thread.start();
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
        st.setDefaultBufferSize(Math.max(1, w), Math.max(1, h));
        RenderThread t = thread;
        if (t != null) t.resize(w, h);
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
        running = false;
        RenderThread t = thread;
        thread = null;
        if (t != null) {
            t.quit();
            try {
                t.join(1500);
            } catch (Throwable ignored) {
            }
        }
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture st) {
    }

    // ---------------------------------------------------------- 渲染线程

    private class RenderThread extends Thread {

        private final SurfaceTexture surface;
        private EGLDisplay dpy = EGL14.EGL_NO_DISPLAY;
        private EGLContext ctx = EGL14.EGL_NO_CONTEXT;
        private EGLSurface surf = EGL14.EGL_NO_SURFACE;
        private volatile int vw, vh;

        RenderThread(SurfaceTexture st, int w, int h) {
            super("globe-gl");
            surface = st;
            vw = w;
            vh = h;
        }

        void resize(int w, int h) {
            vw = w;
            vh = h;
        }

        void quit() {
            running = false;
        }

        @Override
        public void run() {
            try {
                if (!initEgl()) return;
                renderer.initGl();
                int iw = Math.max(1, GlobeView.this.getWidth());
                int ih = Math.max(1, GlobeView.this.getHeight());
                renderer.reshape(iw, ih);
                long last = System.nanoTime();
                while (running) {
                    long now = System.nanoTime();
                    float dt = Math.min(0.05f, (now - last) / 1e9f);
                    last = now;
                    int fw = GlobeView.this.getWidth();
                    int fh = GlobeView.this.getHeight();
                    if (fw <= 0 || fh <= 0) {
                        sleepQuiet(16);
                        continue;
                    }
                    renderer.drawFrame(dt, fw, fh);
                    if (!EGL14.eglSwapBuffers(dpy, surf)) {
                        Log.w(TAG, "swap failed");
                    }
                    sleepQuiet(16);
                }
            } catch (Throwable e) {
                Log.w(TAG, "render thread died: " + e);
            } finally {
                releaseEgl();
            }
        }

        private void sleepQuiet(long ms) {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException ignored) {
            }
        }

        private boolean initEgl() {
            dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (dpy == EGL14.EGL_NO_DISPLAY) return false;
            int[] ver = new int[2];
            if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1)) {
                dpy = EGL14.EGL_NO_DISPLAY;
                return false;
            }
            int[] cfgAttr = {
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_DEPTH_SIZE, 16,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_NONE
            };
            EGLConfig[] cfgs = new EGLConfig[1];
            int[] num = new int[1];
            if (!EGL14.eglChooseConfig(dpy, cfgAttr, 0, cfgs, 0, 1, num, 0) || num[0] == 0) {
                return false;
            }
            int[] ctxAttr = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
            ctx = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT, ctxAttr, 0);
            if (ctx == EGL14.EGL_NO_CONTEXT) return false;
            int[] surfAttr = {EGL14.EGL_NONE};
            surf = EGL14.eglCreateWindowSurface(dpy, cfgs[0], surface, surfAttr, 0);
            if (surf == EGL14.EGL_NO_SURFACE) return false;
            if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) return false;
            return true;
        }

        private void releaseEgl() {
            if (dpy != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_CONTEXT);
                if (surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf);
                if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx);
                EGL14.eglTerminate(dpy);
            }
            dpy = EGL14.EGL_NO_DISPLAY;
            ctx = EGL14.EGL_NO_CONTEXT;
            surf = EGL14.EGL_NO_SURFACE;
        }
    }

    // ------------------------------------------------------------- renderer

    static class GlobeRenderer {

        private static final int SECT = 48;
        private static final int RING = 32;
        private static final int STARS = 900;

        private final Context ctx;

        private int globeProg, starProg;
        private int texId, texDayId;
        private int globeVbo, starVbo, indexVbo;
        private int starVCount;
        private int indexCount;

        private int uMvp, uModel, uTex, uTexDay, uCam, uGlow, aPos, aUv;
        private int sMvp, sTime, sPoint, sPos, sSeed;

        private final float[] proj = new float[16];
        private final float[] view = new float[16];
        private final float[] model = new float[16];
        private final float[] mvp = new float[16];
        private final float[] tmp = new float[16];

        private float curX, curY, curR = 1f;
        private float targetX, targetY, targetR = 1f;
        // 飞行：记录起点，用一段固定时长的缓动走完，而不是每帧追差值
        private float fx0, fy0, fr0;
        private float flightT = 1f;
        private long flyStartMs;
        // ==================== 动效基准版 v1（2026-12-05 定稿）====================
        // 这组参数是实机反复比对后定下来的：起步慢、中段顺、落位稳，
        // 全程无卡顿、无"上抛下放"的错觉。除非明确要求改观感，否则不要动。
        // 改之前先看 docs/动效定稿-v1.md，注意别把轨迹改回"绕屏幕中心的等半径圆弧"
        // ——那条弧凸向右下，看着像往下滑，方向是反的。
        private static final float FLIGHT_SEC = 1.75f;    // 飞行总时长（秒）
        private static final float BZ_LIFT = 0.95f;       // 贝塞尔控制点抬升，越大越拱
        private static final float BZ_SKEW = 0.12f;       // 控制点横向偏移（× Δy）
        private static final int   FLIGHT_MIN_FRAMES = 46; // 低帧兜底：至少这么多帧走完
        // ======================================================================

        volatile int targetMode = MODE_AMBIENT;
        volatile boolean spin = true;

        private float angle = 0f;
        private float time = 0f;
        private float aspect = 1f;
        private float density = 1f;
        private boolean ready = false;

        GlobeRenderer(Context c) {
            ctx = c;
            density = c.getResources().getDisplayMetrics().density;
            applyMode(true);
        }

        void setModeInternal(int m) {
            targetMode = m;
            fx0 = curX; fy0 = curY; fr0 = curR;
            applyMode(false);
            flyStartMs = android.os.SystemClock.uptimeMillis();
            flightT = 0f;
        }

        void snapToTarget() {
            curX = targetX;
            curY = targetY;
            curR = targetR;
            flightT = 1f;
        }

        /** 按宽高比选构图：横屏球在底部/右侧，竖屏球在底部/右上 */
        private void applyMode(boolean immediate) {
            // 构图参数：横屏（平板 2560x1600）为 v1 定稿；竖屏（红米 720x1600）为 v2 定稿。
            // 竖屏首页球心在屏下、直径约 0.45 屏宽；工作态球心压右边缘、垂直居中，
            // 直径 112% 屏宽、51% 屏高，右半屏被球铺满，是用户要的"压迫感"。
            boolean wide = aspect >= 1.15f;
            if (targetMode == MODE_AMBIENT) {
                // 首页：球顶落在屏高约 78% 处，只露上缘一道弧
                targetX = 0f;
                targetY = wide ? -1.65f : -1.42f;
                targetR = wide ? 0.87f : 0.62f;
            } else {
                // 工作态：横屏落右侧偏上；竖屏竖直居中、球心贴右边缘，
                // 只露左半边，球体比之前大一号（竖屏占比本来就小）
                targetX = wide ? 1.64f : 0.62f;
                targetY = wide ? 0.02f : 0f;
                targetR = wide ? 0.69f : 0.70f;   // 竖屏放大到铺满右半屏，制造压迫感
            }
            if (immediate) snapToTarget();
        }

        // ---------------------------------------------------------- GL 生命周期

        void initGl() {
            GLES20.glClearColor(0.011f, 0.017f, 0.031f, 1f);
            GLES20.glDisable(GLES20.GL_CULL_FACE);

            globeProg = buildProgram(VS_GLOBE, FS_GLOBE);
            if (globeProg == 0) {
                Log.w(TAG, "globe shader failed");
                return;
            }
            aPos = GLES20.glGetAttribLocation(globeProg, "aPos");
            aUv = GLES20.glGetAttribLocation(globeProg, "aUv");
            uMvp = GLES20.glGetUniformLocation(globeProg, "uMvp");
            uModel = GLES20.glGetUniformLocation(globeProg, "uModel");
            uTex = GLES20.glGetUniformLocation(globeProg, "uTex");
            uTexDay = GLES20.glGetUniformLocation(globeProg, "uTexDay");
            uCam = GLES20.glGetUniformLocation(globeProg, "uCam");
            uGlow = GLES20.glGetUniformLocation(globeProg, "uGlow");

            starProg = buildProgram(VS_STAR, FS_STAR);
            sPos = GLES20.glGetAttribLocation(starProg, "aPos");
            sSeed = GLES20.glGetAttribLocation(starProg, "aSeed");
            sMvp = GLES20.glGetUniformLocation(starProg, "uMvp");
            sTime = GLES20.glGetUniformLocation(starProg, "uTime");
            sPoint = GLES20.glGetUniformLocation(starProg, "uPoint");

            buildGlobe();
            buildStars();
            texId = loadTexture("earth/earth_lights_2048.png", 0);
            texDayId = loadTexture("earth/earth_atmos_2048.jpg", 1);
            ready = true;
        }

        void reshape(int w, int h) {
            GLES20.glViewport(0, 0, w, h);
            aspect = h > 0 ? (float) w / h : 1f;
            Matrix.perspectiveM(proj, 0, 45f, aspect, 0.5f, 200f);
            Matrix.setLookAtM(view, 0, 0f, 0f, 3.35f, 0f, 0f, 0f, 0f, 1f, 0f);
            applyMode(true);
        }

        void drawFrame(float dt, int w, int h) {
            if (!ready) {
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                return;
            }
            float cur = aspect;
            if (Math.abs(cur - (float) w / h) > 0.01f) reshape(w, h);

            time += dt;
            if (flightT < 1f) {
                // 时间与帧数双保险：高帧率按时间走满 1.6 秒，低帧率按帧数兜底
                float byTime = (android.os.SystemClock.uptimeMillis() - flyStartMs)
                        / (FLIGHT_SEC * 1000f);
                flightT = Math.min(1f, Math.max(flightT + 1f / FLIGHT_MIN_FRAMES, byTime));
                float t = flightT;
                // 双层 smoothstep：起步天然很慢，且全程一阶导数连续，
                // 没有分段缓动那种"接缝处速度归零"的停顿感。全程 2.4 秒。
                float e = t * t * (3f - 2f * t);
                e = e * e * (3f - 2f * e);
                // 上凸的二次贝塞尔：控制点抬到起终点连线的上方，
                // 球是"先扬起来、再往右落下"，而不是贴着右下角滑一道下弧。
                float it = 1f - e;
                float mx = (fx0 + targetX) * 0.5f;
                float my = (fy0 + targetY) * 0.5f;
                float qx = mx + (targetY - fy0) * BZ_SKEW;
                float qy = my + BZ_LIFT;
                curX = it * it * fx0 + 2f * it * e * qx + e * e * targetX;
                curY = it * it * fy0 + 2f * it * e * qy + e * e * targetY;
                curR = fr0 + (targetR - fr0) * e;
            }

            if (spin) angle += dt * 4.2f;
            if (angle > 360f) angle -= 360f;

            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);

            // 星空
            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            GLES20.glEnable(GLES20.GL_BLEND);
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
            if (starProg != 0) {
                GLES20.glUseProgram(starProg);
                Matrix.multiplyMM(tmp, 0, proj, 0, view, 0);
                GLES20.glUniformMatrix4fv(sMvp, 1, false, tmp, 0);
                GLES20.glUniform1f(sTime, time);
                GLES20.glUniform1f(sPoint, 2.6f * density);
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, starVbo);
                GLES20.glEnableVertexAttribArray(sPos);
                GLES20.glVertexAttribPointer(sPos, 3, GLES20.GL_FLOAT, false, 16, 0);
                GLES20.glEnableVertexAttribArray(sSeed);
                GLES20.glVertexAttribPointer(sSeed, 1, GLES20.GL_FLOAT, false, 16, 12);
                GLES20.glDrawArrays(GLES20.GL_POINTS, 0, starVCount);
                GLES20.glDisableVertexAttribArray(sPos);
                GLES20.glDisableVertexAttribArray(sSeed);
            }
            GLES20.glDisable(GLES20.GL_BLEND);

            // 地球
            GLES20.glEnable(GLES20.GL_DEPTH_TEST);

            Matrix.setIdentityM(model, 0);
            Matrix.translateM(model, 0, curX, curY, 0f);
            Matrix.scaleM(model, 0, curR, curR, curR);
            Matrix.rotateM(model, 0, angle, 0f, 1f, 0f);
            Matrix.rotateM(model, 0, 18f, 0f, 0f, 1f);
            Matrix.multiplyMM(tmp, 0, view, 0, model, 0);
            Matrix.multiplyMM(mvp, 0, proj, 0, tmp, 0);

            GLES20.glUseProgram(globeProg);
            GLES20.glUniformMatrix4fv(uMvp, 1, false, mvp, 0);
            GLES20.glUniformMatrix4fv(uModel, 1, false, model, 0);
            GLES20.glUniform3f(uCam, 0f, 0f, 3.35f);
            GLES20.glUniform1f(uGlow, 0f);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId);
            GLES20.glUniform1i(uTex, 0);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texDayId);
            GLES20.glUniform1i(uTexDay, 1);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);

            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, globeVbo);
            GLES20.glEnableVertexAttribArray(aPos);
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 20, 0);
            GLES20.glEnableVertexAttribArray(aUv);
            GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 20, 12);
            GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, indexVbo);
            GLES20.glDrawElements(GLES20.GL_TRIANGLES, indexCount, GLES20.GL_UNSIGNED_SHORT, 0);


            GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0);
            GLES20.glDisableVertexAttribArray(aPos);
            GLES20.glDisableVertexAttribArray(aUv);
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        }

        // ---------------------------------------------------------- 几何

        private void buildGlobe() {
            FloatBuffer buf = ByteBuffer.allocateDirect((RING + 1) * (SECT + 1) * 5 * 4)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
            for (int i = 0; i <= RING; i++) {
                double phi = Math.PI * i / RING;
                float sy = (float) Math.cos(phi);
                float sr = (float) Math.sin(phi);
                for (int j = 0; j <= SECT; j++) {
                    double th = 2 * Math.PI * j / SECT;
                    buf.put((float) (sr * Math.cos(th)));
                    buf.put(sy);
                    buf.put((float) (sr * Math.sin(th)));
                    buf.put(j / (float) SECT);
                    buf.put(i / (float) RING);
                }
            }
            buf.position(0);
            int[] id = new int[1];
            GLES20.glGenBuffers(1, id, 0);
            globeVbo = id[0];
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, globeVbo);
            GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, (RING + 1) * (SECT + 1) * 5 * 4, buf,
                    GLES20.GL_STATIC_DRAW);
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);

            // 索引：一次提交整个球，避免逐条带绘制在接缝处漏底
            ShortBuffer ib = ByteBuffer.allocateDirect(RING * SECT * 6 * 2)
                    .order(ByteOrder.nativeOrder()).asShortBuffer();
            for (int i = 0; i < RING; i++) {
                for (int j = 0; j < SECT; j++) {
                    short a = (short) (i * (SECT + 1) + j);
                    short b = (short) ((i + 1) * (SECT + 1) + j);
                    short c = (short) (i * (SECT + 1) + j + 1);
                    short d = (short) ((i + 1) * (SECT + 1) + j + 1);
                    ib.put(a).put(b).put(c);
                    ib.put(b).put(d).put(c);
                }
            }
            ib.position(0);
            indexCount = RING * SECT * 6;
            int[] iid = new int[1];
            GLES20.glGenBuffers(1, iid, 0);
            indexVbo = iid[0];
            GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, indexVbo);
            GLES20.glBufferData(GLES20.GL_ELEMENT_ARRAY_BUFFER, indexCount * 2, ib,
                    GLES20.GL_STATIC_DRAW);
            GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0);
        }

        private void buildStars() {
            FloatBuffer buf = ByteBuffer.allocateDirect(STARS * 4 * 4)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
            Random rnd = new Random(20261205L);
            for (int i = 0; i < STARS; i++) {
                double u = rnd.nextDouble() * 2 - 1;
                double phi = rnd.nextDouble() * Math.PI * 2;
                double sq = Math.sqrt(Math.max(0, 1 - u * u));
                double x = sq * Math.cos(phi);
                double y = u;
                double z = -Math.abs(sq * Math.sin(phi)) - 0.02;
                if (rnd.nextBoolean()) x = -x;
                float r = 30f + rnd.nextFloat() * 12f;
                buf.put((float) (x * r));
                buf.put((float) (y * r));
                buf.put((float) (z * r));
                buf.put(rnd.nextFloat());
            }
            buf.position(0);
            starVCount = STARS;
            int[] id = new int[1];
            GLES20.glGenBuffers(1, id, 0);
            starVbo = id[0];
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, starVbo);
            GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, STARS * 4 * 4, buf,
                    GLES20.GL_STATIC_DRAW);
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        }

        private int loadTexture(String asset, int slot) {
            int[] id = new int[1];
            GLES20.glGenTextures(1, id, 0);
            int t = id[0];
            try {
                InputStream is = ctx.getAssets().open(asset);
                Bitmap bmp = BitmapFactory.decodeStream(is);
                is.close();
                if (bmp == null) {
                    Log.w(TAG, "texture decode null: " + asset);
                    return t;
                }
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t);
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0);
                // 不用 mipmap：部分驱动上 generateMipmap 不完整会让整张贴图采样成黑
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,
                        GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,
                        GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,
                        GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_REPEAT);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,
                        GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
                Log.i(TAG, "tex " + asset + " " + bmp.getWidth() + "x" + bmp.getHeight()
                        + " -> id " + t);
                bmp.recycle();
            } catch (Throwable e) {
                Log.w(TAG, "texture load failed: " + asset + " " + e);
            }
            return t;
        }

        private int buildProgram(String vs, String fs) {
            int v = compile(GLES20.GL_VERTEX_SHADER, vs);
            int f = compile(GLES20.GL_FRAGMENT_SHADER, fs);
            if (v == 0 || f == 0) return 0;
            int p = GLES20.glCreateProgram();
            GLES20.glAttachShader(p, v);
            GLES20.glAttachShader(p, f);
            GLES20.glLinkProgram(p);
            int[] ok = new int[1];
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
            if (ok[0] == 0) {
                Log.w(TAG, "link failed: " + GLES20.glGetProgramInfoLog(p));
                GLES20.glDeleteProgram(p);
                return 0;
            }
            return p;
        }

        private int compile(int type, String src) {
            int s = GLES20.glCreateShader(type);
            GLES20.glShaderSource(s, src);
            GLES20.glCompileShader(s);
            int[] ok = new int[1];
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
            if (ok[0] == 0) {
                Log.w(TAG, "compile failed: " + GLES20.glGetShaderInfoLog(s));
                GLES20.glDeleteShader(s);
                return 0;
            }
            return s;
        }
    }

    private static final String VS_GLOBE =
            "uniform mat4 uMvp;\n" +
            "uniform mat4 uModel;\n" +
            "attribute vec3 aPos;\n" +
            "attribute vec2 aUv;\n" +
            "varying vec2 vUv;\n" +
            "varying vec3 vN;\n" +
            "varying vec3 vW;\n" +
            "void main(){\n" +
            "  vUv = aUv;\n" +
            "  vN = aPos;\n" +
            "  vW = (uModel * vec4(aPos,1.0)).xyz;\n" +
            "  gl_Position = uMvp * vec4(aPos,1.0);\n" +
            "}\n";

    private static final String FS_GLOBE =
            "precision mediump float;\n" +
            "uniform sampler2D uTex;\n" +
            "uniform sampler2D uTexDay;\n" +
            "uniform vec3 uCam;\n" +
            "uniform float uGlow;\n" +
            "varying vec2 vUv;\n" +
            "varying vec3 vN;\n" +
            "varying vec3 vW;\n" +
            "void main(){\n" +
            "  vec3 lights = texture2D(uTex, vUv).rgb;\n" +
            "  vec3 day = texture2D(uTexDay, vUv).rgb;\n" +
            "  vec3 N = normalize(vN);\n" +
            "  vec3 L = normalize(vec3(-0.42, 0.46, 0.78));\n" +
            "  vec3 V = normalize(uCam - vW);\n" +
            "  if (uGlow > 0.5) {\n" +
            "    float g = pow(1.0 - clamp(dot(N,V), 0.0, 1.0), 4.2);\n" +
            "    gl_FragColor = vec4(vec3(0.15,0.36,0.90), g * 0.24);\n" +
            "    return;\n" +
            "  }\n" +
            // 白天图只取明暗，用来勾出大陆与云层的轮廓，不带它的颜色
            "  float d = dot(day, vec3(0.299,0.587,0.114));\n" +
            // 地形只做极暗的青蓝底，陆地靠明暗微微起伏，绝不出颜色
            "  vec3 ocean = vec3(0.004,0.010,0.022);\n" +
            "  vec3 land  = vec3(0.014,0.024,0.042) * smoothstep(0.05, 0.30, d);\n" +
            "  vec3 terrain = ocean + land;\n" +
            // 城市灯单独成项，不跟着地形一起被衰减
            "  vec3 lamp = pow(lights, vec3(1.55)) * 2.60 * vec3(1.00, 0.93, 0.78);\n" +
            "  float ndl = clamp(dot(N,L), 0.0, 1.0);\n" +
            "  vec3 col = terrain * (0.12 + 0.40 * ndl);\n" +
            "  col += lamp * (0.45 + 0.55 * ndl);\n" +
            // 受光侧边缘：一道粗而亮的灰白弧，只出现在向阳面
            "  float e = 1.0 - clamp(dot(N,V), 0.0, 1.0);\n" +
            "  float arc = pow(e, 3.2) * pow(ndl, 1.6);\n" +
            "  col += vec3(0.78,0.81,0.88) * arc * 0.85;\n" +
            // 背光侧极薄的冷灰收边，避免直接切黑的锯齿
            "  col += vec3(0.10,0.13,0.20) * pow(e, 6.0) * 0.35;\n" +
            "  gl_FragColor = vec4(col, 1.0);\n" +
            "}\n";

    private static final String VS_STAR =
            "uniform mat4 uMvp;\n" +
            "uniform float uTime;\n" +
            "uniform float uPoint;\n" +
            "attribute vec3 aPos;\n" +
            "attribute float aSeed;\n" +
            "varying float vA;\n" +
            "void main(){\n" +
            "  gl_Position = uMvp * vec4(aPos,1.0);\n" +
            "  gl_PointSize = uPoint * (0.55 + aSeed * 1.5);\n" +
            "  vA = 0.26 + 0.74 * abs(sin(uTime * (0.5 + aSeed * 1.7) + aSeed * 41.0));\n" +
            "}\n";

    private static final String FS_STAR =
            "precision mediump float;\n" +
            "varying float vA;\n" +
            "void main(){\n" +
            "  vec2 d = gl_PointCoord - vec2(0.5);\n" +
            "  float r = length(d);\n" +
            "  if (r > 0.5) discard;\n" +
            "  gl_FragColor = vec4(0.84,0.89,1.0, vA * (1.0 - r * 1.5));\n" +
            "}\n";
}
