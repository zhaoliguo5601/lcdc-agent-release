package com.lcdc.agent;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;

/**
 * 两个环：扣在一起 = 已握手（绿），分开 = 没握上（灰）。
 * 用在"蓝牙"这一项上，代替对号 —— 对号只能表示"能动"，扣环表示"跟谁对上了"。
 */
public class HandsView extends View {

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private boolean linked = false;

    public HandsView(Context c) { super(c); init(); }
    public HandsView(Context c, AttributeSet a) { super(c, a); init(); }

    private void init() {
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(getResources().getDisplayMetrics().density * 1.9f);
        p.setColor(0xFF9AA0A6);
    }

    public void setLinked(boolean b) {
        if (linked == b) return;
        linked = b;
        p.setColor(b ? 0xFF22C55E : 0xFF9AA0A6);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas cv) {
        super.onDraw(cv);
        float w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        float r = Math.min(h * 0.31f, w * 0.28f);
        float cy = h / 2f;
        // 扣上时两环重叠，分开时各退一步，中间留一道缝
        float gap = linked ? r * 0.72f : r * 1.28f;
        float cx1 = w / 2f - gap;
        float cx2 = w / 2f + gap;
        float sw = p.getStrokeWidth();
        if (cx1 - r < sw / 2f) { cx1 = r + sw / 2f; }
        if (cx2 + r > w - sw / 2f) { cx2 = w - r - sw / 2f; }
        cv.drawCircle(cx1, cy, r, p);
        cv.drawCircle(cx2, cy, r, p);
    }
}
