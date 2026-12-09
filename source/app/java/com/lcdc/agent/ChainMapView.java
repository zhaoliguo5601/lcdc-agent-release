package com.lcdc.agent;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;

/**
 * 链路导图：一条通道 + 两只眼 + 一只手 + 一条老备线。
 * 每段连线都标真实技术（协议/端口/进程），竖屏纵向、平板横屏横向。
 * 数据是写死的真实栈，不做动画、不造假值。
 */
public class ChainMapView extends View {

    private static final int TXT = 0xFFE8EAED;
    private static final int DIM = 0xFF9AA0A6;
    private static final int CYAN = 0xFF22D3EE;
    private static final int GREEN = 0xFF22C55E;
    private static final int ORANGE = 0xFFFF8A3D;
    private static final int BLUE = 0xFF3B82F6;
    private static final int PURPLE = 0xFFA78BFA;
    private static final int GREY = 0xFF4B5563;
    private static final int BOX = 0xFF232730;

    private final Paint pBox = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pEdge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pLine = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pSub = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pTag = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pSec = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rf = new RectF();

    private float d;
    private boolean land;

    /** 一节：标题 + 节点链 + 每段连线上的技术标注 */
    private static class Sec {
        String name; int color; N[] nodes; String[] links; boolean compact;
        Sec(String n, int c, N[] ns, String[] ls) { this(n, c, ns, ls, false); }
        Sec(String n, int c, N[] ns, String[] ls, boolean cp) {
            name = n; color = c; nodes = ns; links = ls; compact = cp;
        }
    }

    private static class N {
        String t, s; int c;
        N(String t, String s, int c) { this.t = t; this.s = s; this.c = c; }
    }

    private Sec[] secs;

    public ChainMapView(Context c) {
        super(c);
        d = getResources().getDisplayMetrics().density;

        pBox.setStyle(Paint.Style.FILL);
        pEdge.setStyle(Paint.Style.STROKE);
        pEdge.setStrokeWidth(1.1f * d);
        pLine.setStyle(Paint.Style.STROKE);
        pLine.setStrokeWidth(1.8f * d);
        pLine.setStrokeCap(Paint.Cap.ROUND);
        pLine.setPathEffect(new android.graphics.DashPathEffect(new float[]{5f * d, 4f * d}, 0));
        pText.setColor(TXT);
        pText.setTextSize(11f * d);
        pText.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        pSub.setColor(DIM);
        pSub.setTextSize(8.5f * d);
        pTag.setColor(0xFF7DD3FC);
        pTag.setTextSize(8.5f * d);
        pSec.setTextSize(9f * d);
        pSec.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));

        secs = new Sec[]{
            // ① 通道：从模型到设备，每一跳的技术
            new Sec("① 云端链路 · 通道", CYAN, new N[]{
                new N("豆包大模型", "意图 → 指令", PURPLE),
                new N("VM · 调用层", "lcdc_agent.py · Python3", CYAN),
                new N("阿里云 ECS · agentd", "aiohttp :8898 · 计划任务常驻", GREEN),
                new N("红米 / 平板", "com.lcdc.agent · WS 出站", ORANGE),
            }, new String[]{
                "HTTP 调用 · 自然语言转脚本",
                "公网 HTTPS :18898 → portproxy",
                "Tailscale/WireGuard · 100.x:8898 → serve",
            }),

            // ② 眼：两只看画面的方式
            new Sec("② 视觉链路 · 眼睛", GREEN, new N[]{
                new N("主眼 · dump（即时）", "getRootInActiveWindow → 节点树", GREEN),
                new N("辅眼 · 截图（按需）", "MediaProjection + ImageReader → JPEG", BLUE),
                new N("回传 agentd → VM", "同一条 WS · 压缩后回", CYAN),
            }, new String[]{
                "无障碍节点树 · 毫秒级、可点坐标",
                "截屏 200~400ms · 定宽 JPEG",
            }),

            // ③ 手：三个动作各用什么
            new Sec("③ 操作 · 手", ORANGE, new N[]{
                new N("点击 / 滑动", "dispatchGesture", ORANGE),
                new N("输入文字", "ACTION_SET_TEXT", ORANGE),
                new N("返回 / 主页", "performGlobalAction", ORANGE),
            }, new String[]{}, true),

            // ④ 老链路：ADB 备用，绕开 App
            new Sec("④ 老云端链路 · ADB 备用", GREY, new N[]{
                new N("ECS · adb.exe", "platform-tools", GREY),
                new N("TCP :5555", "无线调试 adbd", GREY),
                new N("设备 adbd", "input tap/text", GREY),
            }, new String[]{}, true),
        };
        setContentDescription("端到端链路导图：通道、视觉、操作、ADB 备用");
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        int w = MeasureSpec.getSize(wSpec);
        land = getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;
        int h = land ? measureLand(w) : measurePort(w);
        setMeasuredDimension(w, h);
    }

    /** 横竖屏切换：Activity 自己吃 configChanges，不重建，这里必须重排 */
    @Override
    public void onConfigurationChanged(Configuration cfg) {
        super.onConfigurationChanged(cfg);
        requestLayout();
        invalidate();
    }

    private int dp(float v) { return (int) (v * d); }

    private int nodeH() { return land ? dp(60) : dp(44); }

    private int measurePort(int w) {
        int h = dp(6);
        for (Sec s : secs) {
            h += dp(16);                       // 节标题
            if (s.compact) {
                h += dp(40);                   // 横排一行
            } else {
                h += s.nodes.length * nodeH();
                h += Math.max(0, s.nodes.length - 1) * dp(24);  // 连线空间
            }
            h += dp(8);                        // 节间距
        }
        return h + dp(4);
    }

    private int measureLand(int w) {
        int h = dp(4);
        for (Sec s : secs) {
            h += dp(16) + nodeH() + dp(20) + dp(10);
        }
        return h;
    }

    @Override
    protected void onDraw(Canvas cv) {
        float w = getWidth();
        float y = dp(6);
        if (land) {
            for (Sec s : secs) y = drawSecLand(cv, s, w, y);
        } else {
            for (Sec s : secs) y = drawSecPort(cv, s, w, y);
        }
    }

    /** 竖屏：节点竖着排，连线竖着画，标注贴在线上 */
    private float drawSecPort(Canvas cv, Sec s, float w, float y) {
        pSec.setColor(s.color);
        cv.drawText(s.name, dp(4), y + dp(11), pSec);
        y += dp(16);

        if (s.compact) {
            int n = s.nodes.length;
            float gap = dp(8);
            float total = w - dp(8);
            float nw = (total - gap * (n - 1)) / n;
            float nhh = dp(40);
            for (int i = 0; i < n; i++) {
                N nd = s.nodes[i];
                float x = dp(4) + i * (nw + gap);
                rf.set(x, y, x + nw, y + nhh);
                pBox.setColor(BOX);
                cv.drawRoundRect(rf, dp(8), dp(8), pBox);
                rf.set(x, y, x + dp(3), y + nhh);
                pBox.setColor(nd.c);
                cv.drawRoundRect(rf, dp(2), dp(2), pBox);
                pText.setTextSize(9.5f * d);
                cv.drawText(nd.t, x + dp(9), y + dp(15), pText);
                pText.setTextSize(11f * d);
                pSub.setColor(DIM);
                pSub.setTextSize(7.5f * d);
                cv.drawText(clip(nd.s, nw - dp(13)), x + dp(9), y + dp(29), pSub);
                pSub.setTextSize(8.5f * d);
            }
            return y + nhh + dp(8);
        }

        float left = dp(4), right = w - dp(4);
        float nh = nodeH();
        for (int i = 0; i < s.nodes.length; i++) {
            N n = s.nodes[i];
            rf.set(left, y, right, y + nh);
            pBox.setColor(BOX);
            cv.drawRoundRect(rf, dp(9), dp(9), pBox);
            // 左侧色条
            rf.set(left, y, left + dp(3.5f), y + nh);
            pBox.setColor(n.c);
            cv.drawRoundRect(rf, dp(2), dp(2), pBox);
            // 标题 + 副标题
            cv.drawText(n.t, left + dp(13), y + nh * 0.42f + dp(3.5f), pText);
            pSub.setColor(DIM);
            cv.drawText(n.s, left + dp(13), y + nh * 0.78f, pSub);

            if (i < s.nodes.length - 1) {
                float cx = left + dp(13);
                float y1 = y + nh, y2 = y + nh + dp(24);
                pLine.setColor(s.color);
                pLine.setAlpha(150);
                cv.drawLine(cx, y1, cx, y2, pLine);
                // 箭头
                cv.drawLine(cx, y2, cx - dp(3), y2 - dp(4), pLine);
                cv.drawLine(cx, y2, cx + dp(3), y2 - dp(4), pLine);
                // 标注
                String tag = i < s.links.length ? s.links[i] : "";
                if (tag.length() > 0) {
                    cv.drawText(tag, cx + dp(9), y + nh + dp(15.5f), pTag);
                }
            }
            y += nh + (i < s.nodes.length - 1 ? dp(24) : 0);
        }
        return y + dp(8);
    }

    /** 横屏：节点横着排，连线横着画 */
    private float drawSecLand(Canvas cv, Sec s, float w, float y) {
        pSec.setColor(s.color);
        cv.drawText(s.name, dp(4), y + dp(11), pSec);
        y += dp(16);

        int n = s.nodes.length;
        float gap = dp(26);
        float left = dp(4);
        float total = w - dp(8);
        float nw = (total - gap * (n - 1)) / n;
        float nh = nodeH();

        for (int i = 0; i < n; i++) {
            N nd = s.nodes[i];
            float x = left + i * (nw + gap);
            rf.set(x, y, x + nw, y + nh);
            pBox.setColor(BOX);
            cv.drawRoundRect(rf, dp(9), dp(9), pBox);
            rf.set(x, y, x + dp(3.5f), y + nh);
            pBox.setColor(nd.c);
            cv.drawRoundRect(rf, dp(2), dp(2), pBox);
            cv.drawText(nd.t, x + dp(11), y + nh * 0.42f + dp(3.5f), pText);
            pSub.setColor(DIM);
            cv.drawText(clip(nd.s, nw - dp(16)), x + dp(11), y + nh * 0.78f, pSub);

            if (i < n - 1) {
                float x1 = x + nw, x2 = x + nw + gap;
                float cy = y + nh / 2;
                pLine.setColor(s.color);
                pLine.setAlpha(150);
                cv.drawLine(x1, cy, x2, cy, pLine);
                cv.drawLine(x2, cy, x2 - dp(4), cy - dp(3), pLine);
                cv.drawLine(x2, cy, x2 - dp(4), cy + dp(3), pLine);
                String tag = i < s.links.length ? s.links[i] : "";
                if (tag.length() > 0) {
                    // 标注放连线下方，缩到能塞进 gap 里
                    pTag.setTextSize(7.5f * d);
                    cv.drawText(shortTag(tag), x1 - dp(2), y + nh + dp(11), pTag);
                    pTag.setTextSize(8.5f * d);
                }
            }
        }
        return y + nh + dp(20) + dp(10);
    }

    /** 太长的标注压短，宁可短也不糊 */
    private String shortTag(String t) {
        if (t.contains("WireGuard")) return "WG·100.x:8898";
        if (t.contains("18898")) return "HTTPS:18898";
        if (t.length() > 16) return t.substring(0, 15) + "…";
        return t;
    }

    private String clip(String s, float maxW) {
        if (pSub.measureText(s) <= maxW) return s;
        String r = s;
        while (r.length() > 3 && pSub.measureText(r + "…") > maxW) r = r.substring(0, r.length() - 1);
        return r + "…";
    }
}
