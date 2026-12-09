package com.lcdc.agent;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.view.View;

/**
 * 标题旁边那条心跳线：一条 P-QRS-T 波形持续向左流。
 * 只关心一件事 —— 让人一眼看出"这台机器还活着"，所以在跑。
 */
public class EcgView extends View {

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private float phase = 0f;
    private boolean running = false;

    public EcgView(Context c) {
        super(c);
        init();
    }

    public EcgView(Context c, AttributeSet a) {
        super(c, a);
        init();
    }

    private void init() {
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
        p.setColor(0xFFFF8A3D);
        p.setStrokeWidth(getResources().getDisplayMetrics().density * 2f);
    }

    /** 停 / 走：断网时把线停下来，比一直画着更诚实 */
    public void setRunning(boolean r) {
        if (running == r) return;
        running = r;
        if (r) {
            phase = 0f;
            postInvalidateOnAnimation();
        } else {
            invalidate();
        }
    }

    public void tick() {
        if (!running) return;
        phase = (phase + 0.012f) % 1f;
        postInvalidateOnAnimation();
    }

    /** 一个心动周期，横轴 0..1，纵轴 0..1（0.5 是基线） */
    private float beat(float t) {
        t = t - (float) Math.floor(t);
        if (t < 0.10f) return 0f;                                     // 等电位
        if (t < 0.16f) return 0.10f * wave(t, 0.10f, 0.16f);          // P 波
        if (t < 0.22f) return 0f;
        if (t < 0.25f) return -0.14f * wave(t, 0.22f, 0.25f);         // Q
        if (t < 0.30f) return 0.95f * wave(t, 0.25f, 0.30f);          // R 尖
        if (t < 0.35f) return -0.34f * wave(t, 0.30f, 0.35f);         // S
        if (t < 0.42f) return 0f;
        if (t < 0.60f) return 0.26f * wave(t, 0.42f, 0.60f);          // T 波
        return 0f;
    }

    private float wave(float t, float a, float b) {
        return (float) Math.sin(Math.PI * (t - a) / (b - a));
    }

    @Override
    protected void onDraw(Canvas cv) {
        super.onDraw(cv);
        float w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        float base = h * 0.58f;
        float amp = h * 0.62f;
        int cycles = 2;
        path.reset();
        for (int i = 0; i <= (int) w; i++) {
            float x = i;
            float t = (x / w) * cycles + phase;
            float y = base - beat(t) * amp;
            if (i == 0) path.moveTo(x, y);
            else path.lineTo(x, y);
        }
        cv.drawPath(path, p);

        // 线头一个小亮点，让"流"这个感觉更明确
        float hx = w;
        float ht = cycles + phase;
        float hy = base - beat(ht) * amp;
        p.setStyle(Paint.Style.FILL);
        cv.drawCircle(hx - 1f, hy, getResources().getDisplayMetrics().density * 1.6f, p);
        p.setStyle(Paint.Style.STROKE);
    }
}
