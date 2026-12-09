package com.lcdc.agent;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.view.View;

/**
 * 实时拓扑：上面云端（豆包/ECS），左本机、右对端。
 * - 线 = 真连通，断就没有线，不是装饰动画
 * - 外环绿/灰 = 该节点在线/离线
 * - 中心孔上色区分身份：红米红、平板蓝、云端青
 */
public class TopoView extends View {

    private static final int GREEN = 0xFF22C55E;
    private static final int GREY = 0xFF4B5563;
    private static final int CLOUD = 0xFF22D3EE;
    private static final int REDMI = 0xFFEF4444;
    private static final int TABLET = 0xFF3B82F6;

    private final int selfColor;
    private final int peerColor;

    private boolean cloud = false;
    private boolean peer = false;

    private float phase = 0f;

    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint node = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint core = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint halo = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pulse = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float d = 2f;

    public TopoView(Context c, String dev) {
        super(c);
        boolean redmi = !"tablet".equalsIgnoreCase(dev);
        selfColor = redmi ? REDMI : TABLET;
        peerColor = redmi ? TABLET : REDMI;
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(2.4f);
        line.setStrokeCap(Paint.Cap.ROUND);
        d = getResources().getDisplayMetrics().density;
        setContentDescription("端到端实时拓扑");
    }

    public void setStates(boolean cloud, boolean peer) {
        if (this.cloud == cloud && this.peer == peer) return;
        this.cloud = cloud;
        this.peer = peer;
        invalidate();
    }

    public void tick() {
        phase += 0.08f;
        if (phase > 6.2832f) phase -= 6.2832f;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas cv) {
        float w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        float r = Math.min(w, h) * 0.135f;
        float cx = w * 0.5f, cy = h * 0.23f;
        float lx = w * 0.25f, ly = h * 0.81f;
        float rx = w * 0.75f, ry = h * 0.81f;

        // 线只画真正通的那一条
        if (cloud) {
            drawLine(cv, cx, cy, lx, ly);                     // 云端 ↔ 本机
            drawPulse(cv, cx, cy, lx, ly, 0xD934D399, 0f);    // 下行：云 → 本机
            drawPulse(cv, lx, ly, cx, cy, 0xD922D3EE, 0.5f);  // 上行：本机 → 云
        }
        if (cloud && peer) {
            drawLine(cv, cx, cy, rx, ry);                     // 云端 ↔ 对端
            drawPulse(cv, cx, cy, rx, ry, 0xD934D399, 0.25f);
            drawPulse(cv, rx, ry, cx, cy, 0xD922D3EE, 0.75f);
        }
        if (peer) {
            drawLine(cv, lx, ly, rx, ry);                     // 本机 ↔ 对端
            drawPulse(cv, lx, ly, rx, ry, 0xD934D399, 0.1f);
            drawPulse(cv, rx, ry, lx, ly, 0xD922D3EE, 0.6f);
        }

        drawNode(cv, cx, cy, r, cloud, CLOUD);
        drawNode(cv, lx, ly, r, true, selfColor);
        drawNode(cv, rx, ry, r, peer, peerColor);
    }

    private void drawLine(Canvas cv, float x1, float y1, float x2, float y2) {
        float a = 130f + 55f * (float) Math.sin(phase);
        line.setColor(GREEN);
        line.setAlpha((int) Math.max(80, Math.min(200, a)));
        cv.drawLine(x1, y1, x2, y2, line);
    }

    /** 一颗沿边走的光点：绿=下行下达，青=上行回传 */
    private void drawPulse(Canvas cv, float x1, float y1, float x2, float y2, int color, float offset) {
        float p = (phase / 6.2832f * 1.7f + offset) % 1f;
        if (p < 0f) p += 1f;
        float fade = (float) Math.sin(Math.PI * p);
        float x = x1 + (x2 - x1) * p;
        float y = y1 + (y2 - y1) * p;

        pulse.setColor(color);
        // 传导点比三个主节点明显小，只做脉冲尾迹
        pulse.setAlpha((int) (80 * fade));
        cv.drawCircle(x - (x2 - x1) * 0.07f, y - (y2 - y1) * 0.07f, 1.3f * d, pulse);
        pulse.setAlpha((int) (225 * fade));
        cv.drawCircle(x, y, 2.3f * d, pulse);
        pulse.setAlpha((int) (95 * fade));
        cv.drawCircle(x, y, 4.0f * d, pulse);
    }

    private void drawNode(Canvas cv, float x, float y, float r, boolean on, int color) {
        if (on) {
            float k = 1.85f + 0.12f * (float) Math.sin(phase);
            halo.setShader(new RadialGradient(x, y, r * k * 2.2f,
                    new int[]{(color & 0x00FFFFFF) | 0x55000000, color & 0x00FFFFFF},
                    null, Shader.TileMode.CLAMP));
            cv.drawCircle(x, y, r * k * 2.2f, halo);
            halo.setShader(null);
            node.setColor(GREEN);
        } else {
            node.setColor(GREY);
        }
        cv.drawCircle(x, y, r, node);
        // 中心孔：按身份上色，离线时压暗
        core.setColor(on ? color : (color & 0x00FFFFFF) | 0x66000000);
        cv.drawCircle(x, y, r * 0.46f, core);
    }
}
