package com.lcdc.agent;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.TrafficStats;
import android.os.Build;
import android.os.Bundle;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.style.ForegroundColorSpan;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.graphics.drawable.GradientDrawable;
import android.content.Intent;

/**
 * 深空首页预览页（独立，不动 MainActivity）。
 *
 * 页面结构对标花瓣测速首页：左上状态 → 大标题 → 中央脉冲圆钮 → 底部地球 → 底栏。
 * 区别在于：这里的圆钮不是"开始测速"，是"链路体检"；数据全是自研链路。
 */
public class GlobeActivity extends Activity {

    private GlobeView globe;
    private PulseButton pulse;
    private boolean focused = false;

    private LinearLayout panel;
    private TextView bigNum, bigUnit, m1, m2, m3, v1, v2, v3;
    private TextView ipSelf, ipPeer;
    private SparkView spark;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            refresh();
            refreshInfo();
            ui.postDelayed(this, 800);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);

        // 本页是唯一入口（launcher），必须自己把常驻服务拉起来。
        // 之前只有 MainActivity 会 start，页面换成这一页后装完包/重启会一直"连接中…"。
        try { AgentService.start(getApplicationContext()); } catch (Throwable ignored) { }

        goImmersive();

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF03050A);

        globe = new GlobeView(this);
        root.addView(globe, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // ---------- 抬头：复刻老自检页头部（大字/副行/版本+状态/状态灯条）----------
        LinearLayout headBox = new LinearLayout(this);
        headBox.setOrientation(LinearLayout.VERTICAL);

        TextView bigTitle = new TextView(this);
        bigTitle.setText("立橙·守护·测试");
        bigTitle.setTextColor(0xFFF2F5FA);
        bigTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        bigTitle.setTypeface(Typeface.DEFAULT_BOLD);
        bigTitle.setLetterSpacing(0.01f);
        headBox.addView(bigTitle);

        TextView subLine = new TextView(this);
        subLine.setText("数据中心安装器 · 测试台 · " + Build.MODEL + " · " + wifiLabel());
        subLine.setTextColor(0xFF7A8494);
        subLine.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
        subLine.setSingleLine(true);
        subLine.setEllipsize(android.text.TextUtils.TruncateAt.END);
        subLine.setMaxWidth(dp(210));
        LinearLayout.LayoutParams slpSub = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slpSub.topMargin = dp(3);
        headBox.addView(subLine, slpSub);

        LinearLayout verRow = new LinearLayout(this);
        verRow.setGravity(Gravity.CENTER_VERTICAL);
        verTv = new TextView(this);
        verTv.setText("v" + Updater.version(this));
        verTv.setTextColor(0xFF7FD1FF);
        verTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        verRow.addView(verTv);
        verTv.post(new Runnable() {
            @Override public void run() {
                float w = verTv.getPaint().measureText(verTv.getText().toString());
                if (w <= 0) w = dp(80);
                android.graphics.LinearGradient lg = new android.graphics.LinearGradient(
                        0, 0, w, 0,
                        new int[]{0xFF5EE59A, 0xFF6FC3FF, 0xFFB08CFF}, null,
                        android.graphics.Shader.TileMode.CLAMP);
                verTv.getPaint().setShader(lg);
                verTv.invalidate();
            }
        });
        speedTv = new TextView(this);
        speedTv.setText("\u2191--  \u2193--");
        speedTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        speedTv.setTextColor(0xFF8B94A3);
        LinearLayout.LayoutParams splp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        splp.leftMargin = dp(14);
        verRow.addView(speedTv, splp);
        LinearLayout.LayoutParams vrlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        vrlp.topMargin = dp(3);
        headBox.addView(verRow, vrlp);

        statusBar2 = new View(this);
        GradientDrawable sbg2 = new GradientDrawable();
        sbg2.setColor(0xFF8B94A3);
        sbg2.setCornerRadius(dp(1) * 0.8f);
        statusBar2.setBackground(sbg2);
        int barW = (int) verTv.getPaint().measureText(verTv.getText().toString()) + dp(11);
        LinearLayout.LayoutParams sb2lp = new LinearLayout.LayoutParams(
                Math.max(dp(30), barW), dp(2));
        sb2lp.topMargin = dp(2);
        headBox.addView(statusBar2, sb2lp);

        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        hlp.leftMargin = dp(28);
        hlp.topMargin = statusBarH() + dp(6);
        root.addView(headBox, hlp);

        // IP 四行，右侧成一列：标签左对齐成列，IP 跟在后面
        LinearLayout ipBox = new LinearLayout(this);
        ipBox.setOrientation(LinearLayout.VERTICAL);
        ipSelf = tinyIp();
        ipPub = tinyIp();
        ipPeer = tinyIp();
        ipBox.addView(ipRow("本机", ipSelf));
        ipBox.addView(ipRow("公网", ipPub));
        ipBox.addView(ipRow("对端", ipPeer));
        // 左边界钉死：前缀始终对齐状态栏 VPN 胶囊左缘，值向右延展
        FrameLayout.LayoutParams iblp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
        iblp.leftMargin = dp(242);
        iblp.rightMargin = dp(10);
        iblp.topMargin = statusBarH() + dp(10);
        root.addView(ipBox, iblp);


        // ---------- 左侧数据面板（体检态才出现）----------
        // 竖屏（红米 720x1600）横向空间只有 360dp，面板要收窄、按钮要下移，否则全挤在一起
        boolean tall = getResources().getConfiguration().screenWidthDp < 500;

        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setAlpha(1f);
        panel.setVisibility(View.VISIBLE);

        TextView cap = new TextView(this);
        cap.setText("Mbps".equals("") ? "" : "毫秒");
        cap.setTextColor(0xFF5A6472);
        cap.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        panel.addView(cap);

        LinearLayout numRow = new LinearLayout(this);
        numRow.setOrientation(LinearLayout.HORIZONTAL);
        numRow.setGravity(Gravity.BOTTOM);
        bigNum = new TextView(this);
        bigNum.setText("--");
        bigNum.setTextColor(0xFFF4F7FC);
        bigNum.setTextSize(TypedValue.COMPLEX_UNIT_SP, tall ? 40 : 46);
        bigNum.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
        numRow.addView(bigNum);
        bigUnit = new TextView(this);
        bigUnit.setText(" ms");
        bigUnit.setTextColor(0xFF8A94A4);
        bigUnit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        numRow.addView(bigUnit);
        panel.addView(numRow);

        spark = new SparkView(this);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(dp(tall ? 190 : 240), dp(52));
        slp.topMargin = dp(10);
        panel.addView(spark, slp);

        LinearLayout metrics = new LinearLayout(this);
        metrics.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = dp(18);
        if (tall) {
            // 竖屏：三项指标独立成行钉在底栏上方，不要塞进左上那块窄区域
            FrameLayout.LayoutParams mblp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM | Gravity.START);
            mblp.leftMargin = dp(24);
            mblp.bottomMargin = dp(92);
            root.addView(metrics, mblp);
        } else {
            panel.addView(metrics, mlp);
        }

        m1 = addMetric(metrics, "链路");
        v1 = (TextView) ((LinearLayout) metrics.getChildAt(0)).getChildAt(1);
        m2 = addMetric(metrics, "命令");
        v2 = (TextView) ((LinearLayout) metrics.getChildAt(1)).getChildAt(1);
        m3 = addMetric(metrics, "失败");
        ((LinearLayout) metrics.getChildAt(0)).setClickable(true);
        ((LinearLayout) metrics.getChildAt(0)).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View x) {
                toast("正在重连…");
                AgentService.reconnectNow();
                ui.postDelayed(new Runnable() {
                    @Override public void run() { refresh(); refreshInfo(); }
                }, 2600);
            }
        });
        v3 = (TextView) ((LinearLayout) metrics.getChildAt(2)).getChildAt(1);

        FrameLayout.LayoutParams pnlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        pnlp.leftMargin = dp(30);
        pnlp.topMargin = dp(tall ? 250 : 206);
        root.addView(panel, pnlp);

        // ---------- 中央脉冲圆钮 ----------
        pulse = new PulseButton(this);
        pulse.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                focused = !focused;
                globe.setMode(focused ? GlobeView.MODE_FOCUS : GlobeView.MODE_AMBIENT);
                pulse.setLabel(focused ? "停止自检" : "开始自检");
                panel.animate().cancel();
                if (focused) {
                    panel.setVisibility(View.VISIBLE);
                    panel.setAlpha(0f);
                    panel.animate().alpha(1f).setDuration(380).start();
                    runCheck(false);
                } else {
                    panel.animate().alpha(1f).setDuration(200).start();
                }
                ui.post(tick);
            }
        });
        int sz = dp(280);
        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(sz, sz, Gravity.CENTER);
        plp.topMargin = dp(tall ? 90 : -40);
        root.addView(pulse, plp);

        buildInfoCard(root);
        buildOps(root);
        buildMapLayer(root);
        setContentView(root);
        // 一进页面就开始刷新，不能等点了体检才有数
        refresh();
        ui.post(tick);
        globe.setMode(GlobeView.MODE_AMBIENT);
        ui.post(tick);
    }

    /** 状态栏与背景融合：窗口底色铺到状态栏下，状态栏透明 */
    private void goImmersive() {
        try {
            android.view.Window w = getWindow();
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            w.clearFlags(android.view.WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                    | android.view.WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0xFF03050A));
            w.setStatusBarColor(android.graphics.Color.TRANSPARENT);
            w.setNavigationBarColor(0xFF03050A);
            w.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
            if (Build.VERSION.SDK_INT >= 28) {
                android.view.WindowManager.LayoutParams lp = w.getAttributes();
                lp.layoutInDisplayCutoutMode =
                        android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                w.setAttributes(lp);
            }
        } catch (Throwable ignored) {}
    }

    private int statusBarH() {
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        return id > 0 ? getResources().getDimensionPixelSize(id) : dp(24);
    }

    /** 当前 Wi-Fi 名 + 频段备注 */
    private String wifiLabel() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wm == null) return "Wi-Fi";
            WifiInfo wi = wm.getConnectionInfo();
            if (wi == null) return "Wi-Fi";
            String ssid = wi.getSSID();
            if (ssid != null) ssid = ssid.replace("\"", "");
            int f = wi.getFrequency();
            String band = f >= 4900 ? "5G" : (f >= 2400 ? "2.4G" : "");
            if (ssid == null || ssid.isEmpty() || ssid.contains("unknown")) {
                return band.isEmpty() ? "Wi-Fi" : "Wi-Fi " + band;
            }
            return "Wi-Fi " + ssid + (band.isEmpty() ? "" : "(" + band + ")");
        } catch (Throwable t) {
            return "Wi-Fi";
        }
    }

    // ================= 链路导图：首页左滑进入，右滑返回 =================
    private View mapLayer;
    private GestureDetector globeGd, mapGd;

    private void buildMapLayer(FrameLayout root) {
        final SwipeBack layer = new SwipeBack(this);
        layer.setBackgroundColor(0xFF03050A);
        layer.setClickable(true);

        TextView title = new TextView(this);
        title.setText("链路导图");
        title.setTextColor(0xFFF2F5FA);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        tlp.leftMargin = dp(22);
        tlp.topMargin = statusBarH() + dp(14);
        layer.addView(title, tlp);

        TextView hint = new TextView(this);
        hint.setText("右滑返回");
        hint.setTextColor(0xFF6E7A8C);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        FrameLayout.LayoutParams hlp2 = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        hlp2.rightMargin = dp(22);
        hlp2.topMargin = statusBarH() + dp(20);
        layer.addView(hint, hlp2);

        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        ChainMapView cm = new ChainMapView(this);
        sv.addView(cm, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        slp.topMargin = statusBarH() + dp(46);
        slp.bottomMargin = dp(18);
        layer.addView(sv, slp);

        layer.setVisibility(View.GONE);
        root.addView(layer, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        mapLayer = layer;

        layer.onBack = new Runnable() {
            @Override public void run() { showMap(false); }
        };

    }

    private float gx0, gy0;
    private boolean gTrack;

    @Override
    public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
        if (mapLayer == null || mapLayer.getVisibility() != View.VISIBLE) {
            switch (ev.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    gx0 = ev.getX(); gy0 = ev.getY(); gTrack = true;
                    break;
                case android.view.MotionEvent.ACTION_MOVE:
                    if (gTrack) {
                        float dx = ev.getX() - gx0, dy = ev.getY() - gy0;
                        if (dx < -dp(70) && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                            gTrack = false;
                            showMap(true);
                            return true;
                        }
                    }
                    break;
                case android.view.MotionEvent.ACTION_UP:
                case android.view.MotionEvent.ACTION_CANCEL:
                    gTrack = false;
                    break;
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    /** 整屏右滑返回：横向意图才拦截，竖滑留给 ScrollView */
    private class SwipeBack extends FrameLayout {
        Runnable onBack;
        private float x0, y0;
        private boolean tracking;

        SwipeBack(Context c) { super(c); }

        @Override public boolean onInterceptTouchEvent(android.view.MotionEvent e) {
            switch (e.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    x0 = e.getX(); y0 = e.getY(); tracking = true;
                    break;
                case android.view.MotionEvent.ACTION_MOVE:
                    if (!tracking) break;
                    float dx = e.getX() - x0, dy = e.getY() - y0;
                    if (dx > dp(28) && dx > Math.abs(dy) * 1.2f) {
                        tracking = false;
                        return true;
                    }
                    break;
                case android.view.MotionEvent.ACTION_UP:
                case android.view.MotionEvent.ACTION_CANCEL:
                    tracking = false;
                    break;
            }
            return super.onInterceptTouchEvent(e);
        }

        @Override public boolean onTouchEvent(android.view.MotionEvent e) {
            if (e.getActionMasked() == android.view.MotionEvent.ACTION_UP) {
                if (e.getX() - x0 > dp(70) && onBack != null) onBack.run();
            }
            return true;
        }
    }

    private void showMap(boolean on) {
        if (mapLayer == null) return;
        if (on) {
            mapLayer.setVisibility(View.VISIBLE);
            mapLayer.setAlpha(0f);
            mapLayer.animate().alpha(1f).setDuration(160).start();
        } else {
            mapLayer.animate().alpha(0f).setDuration(140)
                    .withEndAction(new Runnable() {
                        @Override public void run() { mapLayer.setVisibility(View.GONE); }
                    }).start();
        }
    }


    // ================= 底部操作行：透明细字，不挡地球 =================
    private void buildOps(FrameLayout root) {
        LinearLayout ops = new LinearLayout(this);
        ops.setOrientation(LinearLayout.HORIZONTAL);
        ops.setGravity(Gravity.CENTER_VERTICAL);
        String[] names = {"装数据中心", "日志", "诊断"};
        for (int i = 0; i < names.length; i++) {
            TextView tv = new TextView(this);
            tv.setText(names[i]);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            tv.setTextColor(0xFF8FA5F2);
            tv.setShadowLayer(3f, 0f, 1f, 0xE6000000);
            tv.setPadding(0, dp(12), dp(14), dp(12));
            final int idx = i;
            tv.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { onOp(idx); }
            });
            ops.addView(tv);
        }
        FrameLayout.LayoutParams olp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.START);
        olp.leftMargin = dp(24);
        olp.bottomMargin = dp(46);
        root.addView(ops, olp);
    }

    /** 体检：断链先重连、2.6 秒后自检；已通就直接自检，不乱断线 */

    /** 真正开下的那一步（版本已比对过） */
    private void doInstall(final String url, final String md5) {
        toast("下载中…");
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    Updater.download(GlobeActivity.this, url, md5);
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            toast("下载完成，正在安装");
                            Updater.install(GlobeActivity.this);
                        }
                    });
                } catch (Throwable e) {
                    runOnUiThread(new Runnable() {
                        @Override public void run() { toast("下载失败，稍后再试"); }
                    });
                }
            }
        }).start();
    }

    private void runCheck(boolean reconnected) {
        int ok = 0, total = 0;
        for (Caps.Item it : Caps.all(this)) {
            if ("bt".equals(it.key)) continue;
            total++;
            if (it.ok) ok++;
        }
        refresh();
        refreshInfo();
        toast((reconnected ? "已重连 · " : "") + "自检 " + ok + "/" + total);
    }

    private void onOp(int idx) {
        switch (idx) {
            case 0: {
                final String url = getSharedPreferences("lcdc", MODE_PRIVATE).getString("apkUrl", "");
                final String md5 = getSharedPreferences("lcdc", MODE_PRIVATE).getString("apkMd5", "");
                if (url == null || url.isEmpty()) { toast("还没有下发新版本，等云端推一次"); break; }
                toast("检查数据中心版本…");
                new Thread(new Runnable() {
                    @Override public void run() {
                        final int[] v = Updater.dataCenterVersion(GlobeActivity.this);
                        runOnUiThread(new Runnable() {
                            @Override public void run() {
                                if (v[1] > 0 && v[0] > 0 && v[1] <= v[0]) {
                                    toast("数据中心已是最新 " + v[0] + "，不用重装");
                                    return;
                                }
                                doInstall(url, md5);
                            }
                        });
                    }
                }).start();
                break;
            }
            case 1: {
                String raw = com.lcdc.agent.Runtime.logText();
                String t = (raw == null || raw.isEmpty()) ? "（还没有命令记录）" : raw;
                new android.app.AlertDialog.Builder(this)
                        .setTitle("最近命令")
                        .setMessage(t)
                        .setPositiveButton("复制", new android.content.DialogInterface.OnClickListener() {
                            @Override public void onClick(android.content.DialogInterface d, int w) {
                                copyToClip(com.lcdc.agent.Runtime.logText());
                                toast("日志已复制");
                            }
                        })
                        .setNegativeButton("关闭", null)
                        .show();
                break;
            }
            case 2:
                copyToClip(diagText());
                toast("诊断已复制");
                break;
            case 3:
                showAddrDialog();
                break;
        }
    }

    // 服务地址：老页面的入口搬过来，改完立刻重连
    private void showAddrDialog() {
        android.widget.EditText et = new android.widget.EditText(this);
        String cur = getSharedPreferences("lcdc", MODE_PRIVATE).getString("url", "");
        et.setText(cur);
        et.setSelection(et.getText().length());
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        et.setSingleLine(true);
        et.setHint("http://主机:端口");
        int pad = dp(16);
        android.widget.FrameLayout wrap = new android.widget.FrameLayout(this);
        wrap.setPadding(pad, dp(8), pad, 0);
        wrap.addView(et);
        new android.app.AlertDialog.Builder(this)
                .setTitle("服务地址")
                .setView(wrap)
                .setPositiveButton("保存并重连", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        String u = et.getText().toString().trim();
                        if (u.isEmpty()) { toast("地址不能为空"); return; }
                        getSharedPreferences("lcdc", MODE_PRIVATE).edit().putString("url", u).apply();
                        toast("已保存，正在重连");
                        AgentService.restart(GlobeActivity.this);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void copyToClip(String t) {
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("lcdc", t));
        } catch (Throwable ignored) {}
    }

    private String diagText() {
        StringBuilder sb = new StringBuilder();
        sb.append("立橙端到端诊断\n");
        sb.append("设备：").append(Build.MODEL).append(" / Android ")
                .append(Build.VERSION.SDK_INT).append('\n');
        sb.append("状态：").append(AgentService.stateText()).append('\n');
        sb.append("通道：").append(AgentService.channelText()).append('\n');
        sb.append("统计：").append(com.lcdc.agent.Runtime.brief("")).append('\n');
        try {
            sb.append("看门狗：").append(Watchdog.healthy() ? "正常" : "待修").append('\n');
            sb.append("网络：").append(NetGuard.stateText()).append('\n');
            sb.append("尾网：").append(tsText).append('\n');
        } catch (Throwable ignored) {}
        return sb.toString();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    // ================= 顶部信息卡：系统层 / 通信层 / 链路层 =================
    private TextView ipPub;
    private TextView[] sysTv, comTv;
    private final TextView[] infoVals = new TextView[8];

    private TextView tinyIp() {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.6f);
        t.setSingleLine(true);
        t.setGravity(Gravity.START);
        return t;
    }

    private LinearLayout ipRow(String label, TextView val) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        TextView n = new TextView(this);
        n.setText(label);
        n.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.6f);
        n.setTextColor(C_DIM);
        n.setSingleLine(true);
        // 标签等宽成列：四个 IP 的左缘才能对齐成一条竖线
        r.addView(n, new LinearLayout.LayoutParams(dp(30),
                LinearLayout.LayoutParams.WRAP_CONTENT));
        // 值与标签紧挨着左对齐，不留中间那片大空白
        val.setGravity(Gravity.START);
        val.setSingleLine(true);
        r.addView(val, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        return r;
    }

    private void buildInfoCard(FrameLayout root) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);

        // 系统层：4 列定宽（无障碍 | 自启 | 通知 | 电池）
        final int[] sx = {0, 70, 130, 168};
        sysTv = new TextView[4];
        FrameLayout sysRow = new FrameLayout(this);
        for (int i = 0; i < 4; i++) {
            TextView t = line(9.5f);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = dp(sx[i]);
            sysRow.addView(t, lp);
            sysTv[i] = t;
        }
        bindSysTap();
        card.addView(sysRow, rowLp(0, 0));

        // 通信层：只留网络自切（蓝牙握手/同网识别/声波互联属数据中心，守护不再显示）
        final int[] cx = {0};
        comTv = new TextView[1];
        FrameLayout comRow = new FrameLayout(this);
        for (int i = 0; i < 1; i++) {
            TextView t = line(9.5f);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = dp(cx[i]);
            comRow.addView(t, lp);
            comTv[i] = t;
        }
        card.addView(comRow, rowLp(6, 0));

        // 链路文字行整组撤掉：这条链在数据中心端到端里看，守护页只留身份+权限+人机数

        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        clp.leftMargin = dp(24);
        clp.rightMargin = dp(16);
        clp.topMargin = statusBarH() + dp(92);
        root.addView(card, clp);
    }


    private LinearLayout.LayoutParams rowLp(int top, int bottom) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(top);
        lp.bottomMargin = dp(bottom);
        return lp;
    }

    private TextView line(float sp) {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setSingleLine(true);
        return t;
    }

    private TextView name(String s, float w) {
        return name(s, w, 0xFF7A8494);
    }

    private TextView name(String s, float w, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(color);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        return t;
    }


    /** 云端链路 + 视觉链路同一行 */

    /** 系统层每格都能点：直接跳到对应系统设置页 */
    private void bindSysTap() {
        sysTv[0].setOnClickListener(v -> openSys(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
        sysTv[1].setOnClickListener(v -> openAppDetail());
        sysTv[2].setOnClickListener(v -> {
            try {
                android.content.Intent i = new android.content.Intent(
                        android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                i.putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, getPackageName());
                startActivity(i);
            } catch (Exception e) { openAppDetail(); }
        });
        sysTv[3].setOnClickListener(v -> {
            try {
                startActivity(new android.content.Intent(
                        android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception e) { openAppDetail(); }
        });
    }

    private void openSys(String action) {
        try { startActivity(new android.content.Intent(action)); }
        catch (Exception e) { toast("\u8fd9\u53f0\u673a\u5668\u6ca1\u6709\u8fd9\u4e2a\u8bbe\u7f6e\u9875"); }
    }

    private void openAppDetail() {
        try {
            android.content.Intent i = new android.content.Intent(
                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(android.net.Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) { openSys(android.provider.Settings.ACTION_SETTINGS); }
    }

    private void refreshInfo() {
        if (sysTv == null) return;
        java.util.List<Caps.Item> caps = Caps.all(this);

        String[] sysKeys = {"acc", "accAuto", "notif", "battery"};
        String[] sysNames = {"\u65e0\u969c\u788d", "\u81ea\u542f", "\u901a\u77e5", "\u7535\u6c60"};
        for (int i = 0; i < sysTv.length; i++) {
            Caps.Item it = find(caps, sysKeys[i]);
            boolean ok = it != null && it.ok;
            TextView t = sysTv[i];
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
            t.setText(sysNames[i] + (ok ? " \u2713" : " \u2717"));
            t.setTextColor(ok ? 0xFF5EE59A : 0xFF5A6472);
        }
        Caps.Item na = find(caps, "netAuto");
        boolean naOk = na != null && na.ok;
        comTv[0].setText("\u7f51\u7edc\u81ea\u5207" + (naOk ? " \u2713" : " \u2717"));
        comTv[0].setTextColor(naOk ? 0xFF5EE59A : 0xFF5A6472);

        // 链路层
        int lv = AgentService.stateLevel();
        String ch = AgentService.channelText();
        long ms = com.lcdc.agent.Runtime.lastMs;
        setVal(0, "WS\u203aECS\u203aSSH\u203aVM", lv == 2);
        pollTs();
        String tt = tsText;
        setVal(1, tt == null ? "Tailscale …" : tt, tt != null && tt.contains("/") && !tt.contains("0/"));
        updateRate();
        pollPing();
    }

    private boolean pingBusy = false;
    private long pingAt = 0;

    /** 主动测云端往返延迟：8 秒一次，直接打 agentd /ping */
    private void pollPing() {
        if (pingBusy) return;
        long now = SystemClock.elapsedRealtime();
        if (pingAt > 0 && now - pingAt < 8000) return;
        final String base = httpBase();
        if (base.isEmpty()) return;
        pingAt = now;
        pingBusy = true;
        new Thread(new Runnable() {
            @Override public void run() {
                long t0 = SystemClock.elapsedRealtime();
                long rtt = -1;
                java.net.HttpURLConnection c = null;
                try {
                    c = (java.net.HttpURLConnection) new java.net.URL(base + "/ping").openConnection();
                    c.setConnectTimeout(3000);
                    c.setReadTimeout(3000);
                    if (c.getResponseCode() == 200) rtt = SystemClock.elapsedRealtime() - t0;
                } catch (Exception ignored) {
                } finally {
                    if (c != null) c.disconnect();
                }
                final long v = rtt;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (v >= 0) com.lcdc.agent.Runtime.netMs = v;
                        pingBusy = false;
                    }
                });
            }
        }).start();
    }

    private String httpBase() {
        String u = getSharedPreferences("lcdc", MODE_PRIVATE).getString("url", "").trim();
        if (u.startsWith("ws://")) u = "http://" + u.substring(5);
        else if (u.startsWith("wss://")) u = "https://" + u.substring(6);
        int q = u.indexOf('?');
        if (q > 0) u = u.substring(0, q);
        int a = u.indexOf("/agent");
        if (a > 0) u = u.substring(0, a);
        return u;
    }

    /** 内网穿透：从 agentd /ts 拉 tailnet 在线设备数，30 秒一次 */
    private void pollTs() {
        long now = System.currentTimeMillis();
        if (tsBusy) return;
        if (tsAt > 0 && now - tsAt < 30000 && tsText != null) return;
        String base = httpBase();
        if (base.isEmpty()) { if (tsText == null) tsText = "Tailscale 未连"; return; }
        tsAt = now;
        tsBusy = true;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                            new java.net.URL(base + "/ts").openConnection();
                    c.setConnectTimeout(2500);
                    c.setReadTimeout(4500);
                    java.io.InputStream in = c.getInputStream();
                    java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                    in.close();
                    org.json.JSONObject j = new org.json.JSONObject(
                            new String(bo.toByteArray(), "UTF-8"));
                    int t = j.optInt("total", 0), o = j.optInt("online", 0);
                    tsText = t > 0 ? ("Tailscale " + o + "/" + t) : "Tailscale 未连";
                } catch (Throwable e) {
                    if (tsText == null) tsText = "Tailscale --";
                } finally {
                    tsBusy = false;
                }
            }
        }).start();
    }

    private long lastRx = 0, lastTx = 0, lastTs = 0;
    private String tsText = null;
    private long tsAt = 0;
    private boolean tsBusy = false;

    private void updateRate() {
        TextView v = speedTv;
        if (v == null) return;
        long now = SystemClock.elapsedRealtime();
        long rx = TrafficStats.getTotalRxBytes();
        long tx = TrafficStats.getTotalTxBytes();
        if (rx < 0 || tx < 0) {
            if (!"--".contentEquals(v.getText())) v.setText("--");
            v.setTextColor(0xFF5A6472);
            return;
        }
        if (lastTs > 0) {
            double dt = (now - lastTs) / 1000.0;
            if (dt >= 0.4) {
                double down = Math.max(0, rx - lastRx) / dt;
                double up = Math.max(0, tx - lastTx) / dt;
                String su = "\u2191" + kbps(up);
                String sd = "\u2193" + kbps(down);
                String s = su + "  " + sd;
                if (!s.contentEquals(String.valueOf(v.getText()))) {
                    android.text.SpannableString ss = new android.text.SpannableString(s);
                    ss.setSpan(new android.text.style.ForegroundColorSpan(0xFFFF9E64), 0, su.length(), 0);
                    ss.setSpan(new android.text.style.ForegroundColorSpan(0xFF5EE59A), su.length() + 2, s.length(), 0);
                    v.setText(ss);
                }
                lastRx = rx;
                lastTx = tx;
                lastTs = now;
            }
        } else {
            lastRx = rx;
            lastTx = tx;
            lastTs = now;
        }
    }

    private String kbps(double bps) {
        if (bps >= 1024 * 1024) return String.format("%.1fM/s", bps / 1024 / 1024);
        if (bps >= 1024) return String.format("%.0fK/s", bps / 1024);
        return String.format("%.0fB/s", bps);
    }

    private void setVal(int i, String text, boolean ok) {
        TextView v = infoVals[i];
        if (v == null) return;
        if (!text.contentEquals(v.getText())) v.setText(text);
        v.setTextColor(ok ? 0xFF5EE59A : 0xFF5A6472);
    }

    private Caps.Item find(java.util.List<Caps.Item> l, String key) {
        for (Caps.Item it : l) if (key.equals(it.key)) return it;
        return null;
    }

    // ================= 链路详情层：原自检页能力迁入 =================
    private TextView verTv, speedTv;
    private View statusBar2;
    @Override
    protected void onResume() {
        super.onResume();
        ui.removeCallbacks(tick);
        ui.post(tick);
        if (globe != null) globe.setSpin(true);
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (globe != null) globe.setSpin(false);
        ui.removeCallbacks(tick);
    }

    private TextView addMetric(LinearLayout parent, String label) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(74),
                LinearLayout.LayoutParams.WRAP_CONTENT);
        parent.addView(col, lp);

        TextView k = new TextView(this);
        k.setText(label);
        k.setTextColor(0xFF5A6472);
        k.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        col.addView(k);

        TextView v = new TextView(this);
        v.setText("--");
        v.setTextColor(0xFFE6EBF3);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        vlp.topMargin = dp(3);
        col.addView(v, vlp);
        return k;
    }

    private void refresh() {
        int lv = AgentService.stateLevel();
        AgentAccessibility acc0 = AgentAccessibility.get();
        boolean accOk = acc0 != null && acc0.isEnabledOnSystem();
        int sc = lv == 2 ? 0xFF22C55E : (lv == -1 ? 0xFFEF4444 : 0xFF8B94A3);
        {
            GradientDrawable g2 = new GradientDrawable();
            g2.setColor(sc);
            g2.setCornerRadius(dp(1));
            statusBar2.setBackground(g2);
        }
        long ms = com.lcdc.agent.Runtime.netMs;
        boolean on = AgentService.wsAlive();
        bigNum.setText(ms >= 0 ? String.valueOf(ms) : "\u2026");
        bigNum.setTextColor(ms < 0 ? 0xFF5A6472
                : (ms < 200 ? 0xFF5EE59A : (ms < 600 ? 0xFFFFC46B : 0xFFFF7A6B)));
        if (ms >= 0) spark.push((float) ms);
        // 三态：在线(绿) / 连接中(琥珀) / 离线(红)，"正在连"不要一律报成离线
        boolean online = lv >= 1;
        v1.setText(online ? "在线" : (lv < 0 ? "离线 \u21bb" : "连接中\u2026"));
        v1.setTextColor(online ? 0xFF22C55E : (lv < 0 ? 0xFFEF4444 : 0xFFFFC46B));
        v2.setText(String.valueOf(com.lcdc.agent.Runtime.total));
        v3.setText(String.valueOf(com.lcdc.agent.Runtime.fails));
        refreshIp();
    }

    private static final int C_LAN = 0xFF7FD1A8;   // 内网 绿
    private static final int C_TAIL = 0xFF8FA5F2;  // 尾网 蓝
    private static final int C_WAN = 0xFFF2B96A;   // 公网 橙
    private static final int C_DIM = 0xFF525C6A;

    private void refreshIp() {
        String lan = NativeNet.wifiIp();
        String tail = NativeNet.tailIp();
        String pub = NativeNet.publicIpCached();

        ipSelf.setText(lan == null ? "无内网" : lan);
        ipSelf.setTextColor(lan == null ? C_DIM : C_LAN);
        ipPub.setText(pub == null ? "获取中…" : pub);
        ipPub.setTextColor(pub == null ? C_DIM : C_WAN);

        String peer = null;
        try {
            for (java.util.Map.Entry<String, String> e : Peer.PEERS.entrySet()) {
                String h = e.getValue();
                if (h != null && !h.equals(lan)) { peer = h; break; }
            }
        } catch (Throwable ignored) {
        }
        ipPeer.setText(peer == null ? "同网未发现" : peer);
        ipPeer.setTextColor(peer == null ? C_DIM : C_LAN);
    }


    /** 最近 60 个采样的折线，量程自适应 */
    static class SparkView extends View {
        private final float[] data = new float[60];
        private int count = 0;
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);

        SparkView(Context c) {
            super(c);
            line.setStyle(Paint.Style.STROKE);
            line.setStrokeWidth(2.2f);
            line.setStrokeCap(Paint.Cap.ROUND);
            line.setColor(0xFF6D7CFF);
            fill.setStyle(Paint.Style.FILL);
        }

        void push(float v) {
            if (count < data.length) {
                data[count++] = v;
            } else {
                System.arraycopy(data, 1, data, 0, data.length - 1);
                data[data.length - 1] = v;
            }
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            int n = count;
            if (n < 3) return;
            float max = 1f;
            for (int i = 0; i < n; i++) max = Math.max(max, data[i]);
            float w = getWidth(), h = getHeight();
            float step = w / (n - 1);
            float ox = 0;
            android.graphics.Path p = new android.graphics.Path();
            for (int i = 0; i < n; i++) {
                float x = ox + step * i;
                float y = h - (data[i] / max) * (h - 6f) - 3f;
                if (i == 0) p.moveTo(x, y); else p.lineTo(x, y);
            }
            c.drawPath(p, line);
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    // ---------------------------------------------------------------- 圆钮

    /** 径向渐变主按钮 + 两层外扩光环，参考图里那颗蓝球的手感 */
    static class PulseButton extends View {

        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint icon = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float phase = 0f;
        private String label = "开始自检";
        // 声波发射：1.2 秒 = 两遍「哨 + 4bit + 哨」，每段 150ms，边框波纹与之一一对应
        private static final int SEG_MS = 150;
        private static final int SEG_COUNT = 8;
        private boolean emitting;
        private long emitT0;

        /** 发射态开关：开着就一直散波，握手结束由外部关掉 */
        void setEmitting(boolean on) {
            if (on == emitting) return;
            emitting = on;
            emitT0 = SystemClock.elapsedRealtime();
            invalidate();
        }

        PulseButton(Context c) {
            super(c);
            ring.setStyle(Paint.Style.STROKE);
            icon.setStyle(Paint.Style.STROKE);
            icon.setStrokeCap(Paint.Cap.ROUND);
            text.setColor(0xFFEFF3FB);
            text.setTextAlign(Paint.Align.CENTER);
            text.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        }

        void setLabel(String s) {
            label = s;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            float cx = w / 2f, cy = h / 2f;
            float r = Math.min(Math.min(w, h) / 2f - 16f, 67f * getResources().getDisplayMetrics().density);

            phase += 0.012f;
            if (phase > 1f) phase -= 1f;

            // 两层外扩光环（常态呼吸；发射时让位给声波）
            if (!emitting) {
                for (int k = 0; k < 2; k++) {
                    float p = (phase + k * 0.5f) % 1f;
                    ring.setColor(Color.argb((int) (70 * (1 - p)), 110, 145, 255));
                    ring.setStrokeWidth(2f);
                    c.drawCircle(cx, cy, r + 14f + p * 30f, ring);
                }
            } else {
                long t = SystemClock.elapsedRealtime() - emitT0;
                {
                    int cur = (int) (t / SEG_MS);
                    for (int i = Math.max(0, cur - 3); i <= cur; i++) {
                        float age = (t - i * (float) SEG_MS) / SEG_MS;
                        if (age < 0f || age > 1f) continue;
                        boolean guard = (i == 0 || i == 5);   // 起始/结束哨声更亮
                        int a = (int) ((guard ? 240 : 185) * Math.pow(1 - age, 0.6));
                        ring.setColor(Color.argb(a, guard ? 200 : 160, guard ? 230 : 205, 255));
                        ring.setStrokeWidth(guard ? 5.5f : 3.5f);
                        c.drawCircle(cx, cy, r + 10f + age * 120f, ring);
                    }
                }
            }

            if (emitting) {
                ring.setColor(Color.argb(120, 190, 225, 255));
                ring.setStrokeWidth(3f);
                c.drawCircle(cx, cy, r + 4f, ring);
            }

            // 主球体
            fill.setShader(new RadialGradient(cx - r * 0.22f, cy - r * 0.28f, r * 1.5f,
                    new int[]{0xFF8FA5F2, 0xFF5B6BE0, 0xFF3946B8},
                    new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
            c.drawCircle(cx, cy, r, fill);
            fill.setShader(null);

            // 信号波纹（三道弧）
            icon.setColor(0xFFFFFFFF);
            icon.setStrokeWidth(r * 0.085f);
            float base = cy + r * 0.12f;
            for (int i = 1; i <= 3; i++) {
                float rr = r * 0.17f * i;
                c.drawArc(new android.graphics.RectF(cx - rr, base - rr * 1.5f,
                        cx + rr, base + rr * 0.5f), 220f, 100f, false, icon);
            }
            icon.setStyle(Paint.Style.FILL);
            c.drawCircle(cx, base, r * 0.055f, icon);
            icon.setStyle(Paint.Style.STROKE);

            // 文案
            text.setTextSize(r * 0.26f);
            c.drawText(label, cx, cy + r * 0.72f, text);

            invalidate();
        }
    }
}
