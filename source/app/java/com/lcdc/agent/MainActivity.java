package com.lcdc.agent;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;


import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

/**
 * 一屏看完：标题（心跳线）→ 状态胶囊（含八项能力）→ 连接 → 快捷修复 → 维护。
 * 不做上下滑动，红米竖屏和平板横屏都在一屏里；空间不够就砍文案，不砍功能。
 */
public class MainActivity extends Activity {

    static final String DEFAULT_TOKEN = "P6gqLr8qFvxSBAzdONgfdoVWjmGfepDh";
    static final int REQ_CAP = 1001;

    private static final int BG = 0xFF0F1115;
    private static final int CARD = 0xFF1A1D23;
    private static final int CARD2 = 0xFF232730;
    private static final int TXT = 0xFFE8EAED;
    private static final int DIM = 0xFF9AA0A6;
    private static final int ORANGE = 0xFFFF8A3D;
    private static final int GREEN = 0xFF22C55E;
    private static final int YELLOW = 0xFFEAB308;
    private static final int RED = 0xFFEF4444;

    static WeakReference<MainActivity> CUR = new WeakReference<MainActivity>(null);

    static String defaultUrl() {
        String dev = "MRX-AL09".equalsIgnoreCase(android.os.Build.MODEL) ? "tablet" : "redmi";
        // 公网为主：不依赖 Tailscale 是否在线/是否假在线
        return "ws://101.200.229.90:18898/agent?dev=" + dev;
    }

    /** 备端点：走 tailnet 内网，公网 IP 变动时兜底 */
    static String defaultUrl2() {
        String dev = "MRX-AL09".equalsIgnoreCase(android.os.Build.MODEL) ? "tablet" : "redmi";
        return "ws://100.127.164.19:8898/agent?dev=" + dev;
    }

    private TextView dot, title, sub, chanLine, selfTest;
    private View statusBar;
    private TextView verTv;
    private EditText urlEt, url2Et;
    private LinearLayout chipRow1, chipRow2;
    private TextView[] chips = new TextView[8];
    private HandsView btHands;
    private TextView btChipText;
    private TopoView topo;
    private TextView[] modVals = new TextView[8];
    private View page1Box, page2Box;
    private int curPage = 0;
    private GestureDetector pageGd;
    private LinearLayout connRow, opsRow;
    private Button saveBtn;
    private View[] pageDots = new View[0];
    private volatile boolean peerOk = false;
    private volatile String tsText = "Tailscale —";
    private volatile String linkText = "VM › ECS";
    private volatile String rttText = "";
    private volatile long tsAt = 0L;
    private volatile boolean tsBusy = false;
    private volatile long tsSyncAt = 0L;
    private long peerAt = 0L;
    private Button btnAcc, btnCap, btnBatt, btnNotif;
    // 互查显示：谁在查谁，用对方的 APP 图标当"眼睛"
    private ImageView peerIconSelf, peerIconOther;
    private TextView peerLine;
    private volatile String peerText = "互查中…";
    private volatile int peerAlarm = 0;   // 0 正常 1 有新版
    private volatile long peerSyncAt = 0L;
    private volatile boolean peerBusy = false;
    private float d;
    private boolean tallScreen = false;

    private volatile boolean animatingCaps = false;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable ticker = new Runnable() {
        @Override public void run() { refresh(); ui.postDelayed(this, 1000); }
    };
    private final Runnable beat = new Runnable() {
        @Override public void run() {
            if (topo != null) topo.tick();
            ui.postDelayed(this, 40);
        }
    };

    /** 云端发 selfcheck 时，让本地也跟着亮一遍，看得见才有意义 */
    static void pokeSelfCheck() {
        final MainActivity a = CUR.get();
        if (a == null) return;
        a.ui.post(new Runnable() {
            @Override public void run() { a.startSelfCheckAnim(); }
        });
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (pageGd != null) pageGd.onTouchEvent(ev);
        return super.dispatchTouchEvent(ev);
    }

    /** 卡片翻页：0 摘要 / 1 链路导图（两页各自独立，摘要页高度随内容） */
    private void showPage(int i) {
        if (page1Box == null || page2Box == null || i < 0 || i > 1) return;
        if (curPage == i) return;
        curPage = i;
        boolean p2 = i == 1;
        page1Box.setVisibility(p2 ? View.GONE : View.VISIBLE);
        page2Box.setVisibility(p2 ? View.VISIBLE : View.GONE);
        ViewGroup.LayoutParams lp = page2Box.getLayoutParams();
        if (lp != null) {
            int hPx = getResources().getDisplayMetrics().heightPixels;
            lp.height = Math.min(dp(724), hPx - dp(70));
            page2Box.setLayoutParams(lp);
        }
        for (int k = 0; k < pageDots.length; k++) {
            GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.OVAL);
            g.setColor(k == i ? ORANGE : 0xFF3A3F4A);
            pageDots[k].setBackground(g);
        }
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        CUR = new WeakReference<MainActivity>(this);
        d = getResources().getDisplayMetrics().density;
        tallScreen = getResources().getDisplayMetrics().heightPixels
                > getResources().getDisplayMetrics().widthPixels * 1.4f;
        goFullscreen();
        askOverlayOnce();

        // 仍然用 ScrollView，但内容压到一屏：正常不需要滑，极端小屏也不至于截断
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(BG);
        sv.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int p = dp(14);
        int wpx = getResources().getDisplayMetrics().widthPixels;
        int maxW = tallScreen ? dp(760) : dp(1120);
        int padH = wpx > maxW ? (wpx - maxW) / 2 : p;
        root.setPadding(padH, Math.max(dp(6), statusBarH() - dp(12)), padH, dp(6));
        sv.addView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        // ---------- 标题：心跳线 + 立橙端到端 ----------
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        topo = new TopoView(this, TcpServer.localDev());
        LinearLayout logoBox = new LinearLayout(this);
        logoBox.setGravity(Gravity.CENTER);
        GradientDrawable lg = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{0x2E22D3EE, 0x2EFF8A3D});
        lg.setCornerRadius(dp(14));
        logoBox.setBackground(lg);
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(dp(92), dp(66));
        elp.rightMargin = dp(9);
        logoBox.addView(topo, new LinearLayout.LayoutParams(dp(82), dp(58)));
        head.addView(logoBox, elp);

        LinearLayout headText = new LinearLayout(this);
        headText.setOrientation(LinearLayout.VERTICAL);
        TextView big = text("立橙·守护", tallScreen ? 22 : 20, TXT, true);
        headText.addView(big);

        // 第二行：设备信息
        sub = text("物种进化守护端 · " + Build.MODEL, 9, DIM, false);
        LinearLayout.LayoutParams slp0 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp0.topMargin = dp(1);
        headText.addView(sub, slp0);

        // 第三行：版本号 + 状态（状态比版本号小一号，缩在后面）
        LinearLayout verRow = new LinearLayout(this);
        verRow.setOrientation(LinearLayout.HORIZONTAL);
        verRow.setGravity(Gravity.CENTER_VERTICAL);
        verTv = text("v" + Updater.version(this), 9, DIM, false);
        verRow.addView(verTv);
        title = text("服务未启动", 11, TXT, false);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.leftMargin = dp(12);
        verRow.addView(title, tlp);
        chanLine = text("", 8, DIM, false);  // 不再上屏，云端链路行已标明通道
        LinearLayout.LayoutParams vrlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        vrlp.topMargin = dp(1);
        headText.addView(verRow, vrlp);

        // 互查行（我图标·查·对方图标）按用户要求撤掉，页面只留版本与链路；
        // 后台 kickPeerCheck 保留，用来判断谁落后、谁该帮谁装。

        // 版本号正下方那条短横线 = 通联状态灯（代替原来的绿点）
        dot = text("●", 1, GREEN, true);
        statusBar = new View(this);
        GradientDrawable sbg0 = new GradientDrawable();
        sbg0.setColor(GREEN);
        sbg0.setCornerRadius(dp(1));
        statusBar.setBackground(sbg0);
        LinearLayout.LayoutParams sblp = new LinearLayout.LayoutParams(
                Math.max(dp(30), (int) verTv.getPaint().measureText(verTv.getText().toString())),
                dp(3));
        sblp.topMargin = dp(1);
        headText.addView(statusBar, sblp);

        head.addView(headText, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.setContentDescription("立橙端到端，物种进化守护端");
        // head 并入卡片首屏，省下顶部一大块

        // ---------- 状态胶囊（唯一的大胶囊，八项都塞这里） ----------
        LinearLayout card = card();
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.topMargin = dp(8);
        card.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(card, cardLp);

        LinearLayout page1 = new LinearLayout(this);
        page1.setOrientation(LinearLayout.VERTICAL);
        page1.addView(head);


        // 两行四列，通绿、断灰，不铺别的颜色
        chipRow1 = new LinearLayout(this);
        chipRow1.setOrientation(LinearLayout.HORIZONTAL);
        chipRow2 = new LinearLayout(this);
        chipRow2.setOrientation(LinearLayout.HORIZONTAL);
        chipRow2.setVisibility(View.GONE);   // 守护只留第一排：无障碍/截图/自启/通知/电池
        LinearLayout.LayoutParams crlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        crlp.topMargin = dp(8);
        page1.addView(chipRow1, crlp);
        LinearLayout.LayoutParams crlp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        crlp2.topMargin = dp(6);
        page1.addView(chipRow2, crlp2);
        buildChips();

        // ---------- 六个模块一屏看全：谁在跑、谁掉了 ----------
        LinearLayout modBox = new LinearLayout(this);
        modBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams mbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mbLp.topMargin = dp(10);
        page1.addView(modBox, mbLp);
        String[] names = {"云端链路", "内网穿透", "无障碍服务", "截图通道", "蓝牙通道", "看门狗", "网络守卫", "视觉链路"};
        for (int i = 0; i < names.length; i++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(30));
            if (i > 0) rlp.topMargin = dp(1);
            TextView k = text(names[i], 12, DIM, false);
            row.addView(k, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView v = text("—", 12, DIM, false);
            v.setSingleLine(true);
            modVals[i] = v;
            row.addView(v);
            final int mi = i;
            row.setClickable(true);
            row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { openModule(mi); }
            });
            modBox.addView(row, rlp);
            if ("看门狗".equals(names[i])) {
                // 互检行：纯文字、无图标，紧随看门狗下方；内容由 kickPeerCheck 落进 peerText
                LinearLayout pr = new LinearLayout(this);
                pr.setOrientation(LinearLayout.HORIZONTAL);
                pr.setGravity(Gravity.CENTER_VERTICAL);
                LinearLayout.LayoutParams prp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(30));
                prp.topMargin = dp(1);
                pr.addView(text("互检", 12, DIM, false),
                        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                peerLine = text("互查中…", 12, DIM, false);
                peerLine.setSingleLine(true);
                pr.addView(peerLine);
                modBox.addView(pr, prp);
            }
        }

        selfTest = text("", 11, DIM, false);
        LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stlp.topMargin = dp(8);
        selfTest.setVisibility(View.GONE);
        page1.addView(selfTest, stlp);

        // ---------- 深空预览入口（新首页试做，独立页，不影响本页任何功能）----------
        TextView globeEntry = text("深空预览 · 地球首页", 12, 0xFF9FB4E8, false);
        globeEntry.setPadding(0, dp(10), 0, dp(4));
        globeEntry.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    startActivity(new Intent(MainActivity.this, GlobeActivity.class));
                } catch (Throwable t) {
                    toast("预览页打不开：" + t.getMessage());
                }
            }
        });
        page1.addView(globeEntry, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---------- 卡片两页：第1页摘要（高度随内容），第2页只放导图 ----------
        page1Box = page1;
        int hp1 = getResources().getDisplayMetrics().heightPixels;
        card.addView(page1, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                tallScreen ? (hp1 - dp(58)) : ViewGroup.LayoutParams.WRAP_CONTENT));

        ScrollView mapScroll = new ScrollView(this);
        mapScroll.setFillViewport(true);
        ChainMapView chainMap = new ChainMapView(this);
        mapScroll.addView(chainMap, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        page2Box = mapScroll;
        int hp2 = getResources().getDisplayMetrics().heightPixels;
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.min(dp(724), hp2 - dp(70)));
        card.addView(mapScroll, flp);
        mapScroll.setVisibility(View.GONE);

        LinearLayout dotsRow = new LinearLayout(this);
        dotsRow.setOrientation(LinearLayout.HORIZONTAL);
        dotsRow.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams drlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        drlp.topMargin = dp(4);
        card.addView(dotsRow, drlp);
        pageDots = new View[2];
        for (int pi = 0; pi < 2; pi++) {
            View pv = new View(this);
            GradientDrawable pg = new GradientDrawable();
            pg.setShape(GradientDrawable.OVAL);
            pg.setColor(pi == 0 ? ORANGE : 0xFF3A3F4A);
            pv.setBackground(pg);
            LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(dp(6), dp(6));
            vlp.leftMargin = dp(4);
            vlp.rightMargin = dp(4);
            dotsRow.addView(pv, vlp);
            pageDots[pi] = pv;
            final int target = pi;
            pv.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View x) { showPage(target); }
            });
        }

        pageGd = new GestureDetector(this,
                new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                if (e1 == null || e2 == null) return false;
                float dx = e2.getX() - e1.getX();
                float dy = e2.getY() - e1.getY();
                if (Math.abs(dx) < dp(50)) return false;
                if (Math.abs(dx) < Math.abs(dy) * 1.5f) return false;  // 竖滑交给列表
                if (Math.abs(vx) < 100) return false;
                if (dx < 0) showPage(1); else showPage(0);
                return true;
            }
        });

        // ---------- 连接：两个端点挤一行 ----------
        SharedPreferences sp = getSharedPreferences("lcdc", MODE_PRIVATE);
        // 竖屏：八行与底部操作区之间留弹性空档，让操作区贴底，上下对称
        if (tallScreen) {
            View spacer = new View(this);
            page1.addView(spacer, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        }

        connRow = new LinearLayout(this);
        connRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams connLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        connLp.topMargin = dp(10);
        page1.addView(connRow, connLp);

        urlEt = field("主端点");
        urlEt.setText(sp.getString("url", defaultUrl()));
        LinearLayout.LayoutParams u1 = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1.45f);
        u1.rightMargin = dp(6);
        connRow.addView(urlEt, u1);

        url2Et = field("备端点可空");
        url2Et.setText(sp.getString("url2", defaultUrl2()));
        LinearLayout.LayoutParams u2 = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        connRow.addView(url2Et, u2);

        // 保存并重连：贴着端点，不独占一行
        Button save = miniBtn("保存并重连", true);
        saveBtn = save;
        LinearLayout.LayoutParams svlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(36));
        svlp.topMargin = dp(6);
        page1.addView(save, svlp);
        save.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                getSharedPreferences("lcdc", MODE_PRIVATE).edit()
                        .putString("url", urlEt.getText().toString().trim())
                        .putString("url2", url2Et.getText().toString().trim())
                        .putString("token", DEFAULT_TOKEN)
                        .apply();
                AgentService.restart(MainActivity.this);
                toast("已保存，正在重连");
                refresh();
            }
        });

        // ---------- 四个能力小胶囊直接点就修，不再重复占一整行 ----------
        bindChipClicks();

        // ---------- 维护：一行四个 ----------
        opsRow = new LinearLayout(this);
        opsRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams opsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        opsLp.topMargin = dp(8);
        page1.addView(opsRow, opsLp);

        Button selfBtn = miniBtn("◎ 自检", true);
        Button upBtn = miniBtn("装数据中心", false);
        Button logBtn = miniBtn("日志", false);
        Button diagBtn = miniBtn("诊断", false);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, dp(56), 1.9f);
        slp.rightMargin = dp(6);
        GradientDrawable sg = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{0xFFFF8A3D, 0xFFFFB067});
        sg.setCornerRadius(dp(13));
        sg.setStroke(dp(1), 0xFFFFD2A8);
        selfBtn.setBackground(sg);
        selfBtn.setTextColor(0xFF14161B);
        selfBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        selfBtn.setTypeface(selfBtn.getTypeface(), android.graphics.Typeface.BOLD);
        selfBtn.setContentDescription("总自检：开机即跑，逐项点亮");
        opsRow.addView(selfBtn, slp);
        addEven(opsRow, upBtn);
        addEven(opsRow, logBtn);
        addEven(opsRow, diagBtn);

        selfBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startSelfCheckAnim(); }
        });
        upBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { installNow(); }
        });
        logBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String raw = Runtime.logText();
                final String t = raw.isEmpty() ? "（还没有命令记录）" : raw;
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("最近命令（最多 200 条）")
                        .setMessage(t)
                        .setPositiveButton("复制", (dd, w) -> { clip(t); toast("日志已复制"); })
                        .setNegativeButton("关闭", null)
                        .show();
            }
        });
        diagBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { copyDiag(); }
        });

        setContentView(sv);
        AgentService.start(this);
        startSelfCheckAnim();
        // 覆盖安装后截图授权必丢：版本变了或久未弹过，就自动弹一次
        final SharedPreferences spCap = getSharedPreferences("lcdc", MODE_PRIVATE);
        int vcNow = 0;
        try { vcNow = getPackageManager().getPackageInfo(getPackageName(), 0).versionCode; } catch (Exception ignored) { }
        // 覆盖安装后截图授权必丢；还有一种更阴的：授权还在，但采集流死了（切网、息屏后常见），
        // 表现是 capinfo 说已授权、capture 一直返回同一张旧图。两种情况都重开一次。
        boolean stale = ScreenCap.isReady() && ScreenCap.lastAgeMs() > 60000L;
        if (stale) ScreenCap.stop();
        boolean needAsk = (!ScreenCap.isReady())
                && (stale
                    || spCap.getInt("capAskVc", -1) != vcNow
                    || System.currentTimeMillis() - spCap.getLong("capAskAt", 0) > 30L * 60 * 1000);
        if (needAsk) {
            spCap.edit().putInt("capAskVc", vcNow).putLong("capAskAt", System.currentTimeMillis()).apply();
            ui.postDelayed(new Runnable() {
                @Override public void run() {
                    if (!ScreenCap.isReady()) ScreenCap.launchRequest(MainActivity.this, REQ_CAP);
                }
            }, 1500);
        }

        // 蓝牙权限：Android 12+ 不给就发现不到已配对设备
        if (Build.VERSION.SDK_INT >= 31) {
            List<String> need = new ArrayList<String>();
            if (checkSelfPermission("android.permission.BLUETOOTH_CONNECT")
                    != android.content.pm.PackageManager.PERMISSION_GRANTED)
                need.add("android.permission.BLUETOOTH_CONNECT");
            if (checkSelfPermission("android.permission.BLUETOOTH_SCAN")
                    != android.content.pm.PackageManager.PERMISSION_GRANTED)
                need.add("android.permission.BLUETOOTH_SCAN");
            if (!need.isEmpty()) {
                ui.postDelayed(new Runnable() {
                    @Override public void run() {
                        requestPermissions(need.toArray(new String[0]), 3);
                    }
                }, 800);
            }
        }

        // 录音权限（语音对讲要用）
        if (checkSelfPermission("android.permission.RECORD_AUDIO")
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            ui.postDelayed(new Runnable() {
                @Override public void run() {
                    requestPermissions(new String[]{"android.permission.RECORD_AUDIO"}, 2);
                }
            }, 2200);
        }
    }

    // ---------- 全屏：干掉系统标题栏，内容顶到状态栏下沿，不再浪费一条 ----------
    private int statusBarH() {
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        return id > 0 ? getResources().getDimensionPixelSize(id) : dp(24);
    }

    private void askOverlayOnce() {
        if (PeerGuard.canStartFromBackground(this)) return;
        SharedPreferences sp = getSharedPreferences("lcdc", MODE_PRIVATE);
        if (sp.getBoolean("overlayAsked", false)) return;
        sp.edit().putBoolean("overlayAsked", true).apply();
        try {
            new android.app.AlertDialog.Builder(this)
                    .setTitle("需要一项权限")
                    .setMessage("立橙数据中心被更新或清理后，本机要把它拉回来，需要「显示在其他应用上层」。\n\n不开也能用，只是拉不回来时改为弹通知。")
                    .setPositiveButton("去开启", (d, w) -> PeerGuard.openOverlaySettings(this))
                    .setNegativeButton("以后再说", null)
                    .show();
        } catch (Exception ignored) {}
    }

    private void goFullscreen() {
        try {
            android.view.Window w = getWindow();
            w.requestFeature(android.view.Window.FEATURE_NO_TITLE);
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            w.clearFlags(android.view.WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                    | android.view.WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
            // 真沉浸：让窗口自己的底色铺到状态栏底下，才不会出现"上面一条浅灰"
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(BG));
            w.setStatusBarColor(android.graphics.Color.TRANSPARENT);
            w.setNavigationBarColor(BG);
            w.getDecorView().setSystemUiVisibility(
                    android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
            if (Build.VERSION.SDK_INT >= 28) {
                android.view.WindowManager.LayoutParams lp = w.getAttributes();
                lp.layoutInDisplayCutoutMode =
                        android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                w.setAttributes(lp);
            }
        } catch (Throwable ignored) { }
    }

    // ---------- 自检：一项一项亮 ----------
    private void startSelfCheckAnim() {
        final List<Caps.Item> items = Caps.all(this);
        animatingCaps = true;
        selfTest.setVisibility(View.VISIBLE);
        selfTest.setTextColor(DIM);
        selfTest.setText("自检中…");
        for (int i = 0; i < chips.length; i++) {
            TextView c = chips[i];
            if (c == null) continue;
            if (i == 4) { setBtChip(false, true); continue; }
            String label = i < items.size() ? items.get(i).label : "";
            c.setText(label + " ·");
            c.setTextColor(DIM);
            paintChip(c, CARD2);
        }
        for (int i = 0; i < items.size() && i < chips.length; i++) {
            final int idx = i;
            ui.postDelayed(new Runnable() {
                @Override public void run() {
                    Caps.Item it = items.get(idx);
                    TextView c = chips[idx];
                    if (idx == 4) { setBtChip(it.ok, false); return; }
                    if (c == null) return;
                    c.setText(it.label + (it.ok ? " ✓" : " ✗"));
                    c.setTextColor(it.ok ? GREEN : DIM);
                    paintChip(c, it.ok ? 0xFF16261C : CARD2);
                }
            }, 260L * (i + 1));
        }
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                animatingCaps = false;
                int ok = 0;
                StringBuilder bad = new StringBuilder();
                for (Caps.Item it : items) {
                    if (it.ok) ok++;
                    else bad.append(bad.length() == 0 ? "" : " · ").append(it.label).append(" ").append(it.hint);
                }
                selfTest.setTextColor(bad.length() == 0 ? GREEN : DIM);
                selfTest.setText(bad.length() == 0
                        ? "自检全绿 " + ok + "/" + items.size()
                        : "自检 " + ok + "/" + items.size() + "　待补：" + bad);
            }
        }, 260L * (items.size() + 1));
    }


    /** 蓝牙这一格：两环扣上才算握手，光有蓝牙没连上是灰的 */
    private void setBtChip(boolean ok, boolean pending) {
        if (btHands != null) btHands.setLinked(ok && !pending);
        if (btChipText != null) {
            btChipText.setText(pending ? "蓝牙 ·" : (ok ? "已握手" : "蓝牙"));
            btChipText.setTextColor(ok ? GREEN : DIM);
            View parent = (View) btChipText.getParent();
            if (parent != null) parent.setBackground(null);
            if (parent != null) parent.setContentDescription(
                    "蓝牙握手 " + (pending ? "检测中" : (ok ? "已连" : "未连")));
        }
    }

    private void renderChips() {
        if (animatingCaps) return;
        List<Caps.Item> items = Caps.all(this);
        for (int i = 0; i < chips.length; i++) {
            TextView c = chips[i];
            if (c == null) continue;
            if (i == 8) {  // 声波互联：留口子，不参与统计
                c.setVisibility(View.VISIBLE);
                c.setText("声波互联");
                c.setTextColor(DIM);
                paintChip(c, CARD2);
                continue;
            }
            if (i >= items.size()) { c.setVisibility(View.GONE); continue; }
            Caps.Item it = items.get(i);
            if (i == 4) { setBtChip(it.ok, false); continue; }
            c.setText(it.label + (it.ok ? " ✓" : " ✗"));
            c.setTextColor(it.ok ? GREEN : DIM);
            paintChip(c, it.ok ? 0xFF16261C : CARD2);
        }
    }

    private void paintChip(TextView c, int color) {
        // 胶囊不再铺底色：通=绿字，断=灰字，靠颜色说话，界面更干净
        c.setBackground(null);
    }

    // ---------- 每秒刷新 ----------
    static final String PEER_PKG = "com.licheng.datacenter";

    /** 取 APP 图标；对面没装就给个灰底块，界面不留空 */
    private android.graphics.drawable.Drawable appIcon(String pkg, boolean self) {
        try {
            return getPackageManager().getApplicationIcon(pkg);
        } catch (Throwable e) {
            GradientDrawable g = new GradientDrawable();
            g.setColor(self ? 0xFF1B2430 : 0xFF2A2F38);
            g.setCornerRadius(dp(4));
            return g;
        }
    }

    /** 端端查数据中心：问一次版本，结果落进 peerText，界面每秒照读 */
    private void kickPeerCheck() {
        if (peerBusy || System.currentTimeMillis() - peerSyncAt < 30000) return;
        peerBusy = true;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    int[] v = Updater.dataCenterVersion(MainActivity.this);   // {本地 code, 线上 code}
                    int alarm = 0;
                    String t;
                    if (v[0] <= 0) t = "数据中心未装";
                    else if (v[1] <= 0) t = "数据中心 " + v[0];
                    else if (v[1] > v[0]) { t = "数据中心 " + v[0] + " 有新版 " + v[1]; alarm = 1; }
                    else t = "数据中心 " + v[0] + " 最新";
                    peerText = t;
                    peerAlarm = alarm;
                } catch (Throwable e) {
                    peerText = "互查失败";
                } finally {
                    peerBusy = false;
                    peerSyncAt = System.currentTimeMillis();
                }
            }
        }).start();
    }

    private void refresh() {
        // 互查横幅：谁在查谁，看图标和这句话就够
        kickPeerCheck();
        if (peerLine != null) {
            if (!peerText.equals(peerLine.getText().toString())) peerLine.setText(peerText);
            peerLine.setTextColor(peerAlarm == 1 ? ORANGE : DIM);
        }
        AgentAccessibility acc = AgentAccessibility.get();
        boolean accOn = acc != null && acc.isEnabledOnSystem();

        int level = AgentService.stateLevel();
        int color = level == 2 ? GREEN : (level == 1 ? YELLOW : (level == -1 ? RED : DIM));
        dot.setTextColor(color);
        if (statusBar != null) {
            GradientDrawable sbg = new GradientDrawable();
            sbg.setColor(color);
            sbg.setCornerRadius(dp(1));
            statusBar.setBackground(sbg);
            ViewGroup.LayoutParams blpNow = statusBar.getLayoutParams();
            if (blpNow instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams bl = (LinearLayout.LayoutParams) blpNow;
                int wpx = (int) sub.getPaint().measureText("v" + Updater.version(this));
                if (wpx > 0 && bl.width != wpx) {
                    bl.width = Math.max(dp(24), wpx);
                    statusBar.setLayoutParams(bl);
                }
            }
        }
        probePeer();
        if (topo != null) topo.setStates(level == 2, peerOk);
        title.setText(AgentService.stateText());
        title.setTextColor(color);
        chanLine.setText(AgentService.channelText().replace("长连接", "").replace("·", "·"));

        sub.setText("物种进化守护端 · " + Build.MODEL);
        if (verTv != null) verTv.setText("v" + Updater.version(this));
        if (statusBar != null && verTv != null) {
            ViewGroup.LayoutParams blpNow = statusBar.getLayoutParams();
            if (blpNow instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams bl = (LinearLayout.LayoutParams) blpNow;
                int wpx = (int) verTv.getPaint().measureText(verTv.getText().toString());
                if (wpx > 0 && bl.width != wpx) {
                    bl.width = Math.max(dp(30), wpx);
                    statusBar.setLayoutParams(bl);
                }
            }
        }

        boolean cap = ScreenCap.isReady();
        if (btnAcc != null) {
            btnAcc.setText(accOn ? "无障碍 ✓" : "无障碍 ✗");
            btnAcc.setTextColor(accOn ? GREEN : DIM);
        }
        if (btnCap != null) {
            btnCap.setText(cap ? "截图 ✓" : "截图 ✗");
            btnCap.setTextColor(cap ? GREEN : DIM);
        }
        if (btnBatt != null) {
            boolean b2 = battOk();
            btnBatt.setText(b2 ? "电池 ✓" : "电池 ✗");
            btnBatt.setTextColor(b2 ? GREEN : DIM);
        }
        if (btnNotif != null) {
            boolean n2 = notifOn();
            btnNotif.setText(n2 ? "通知 ✓" : "通知 ✗");
            btnNotif.setTextColor(n2 ? GREEN : DIM);
        }

        renderChips();
        paintModules(accOn, cap);
        pollTs();
        syncSelfTest();

        String err = AgentService.lastError;
        if (err != null && !err.isEmpty() && level != 2 && !animatingCaps) {
            selfTest.setVisibility(View.VISIBLE);
            selfTest.setTextColor(RED);
            selfTest.setText("最近错误：" + err);
        }
    }

    private void mod(int i, String v, boolean ok) {
        if (i < 0 || i >= modVals.length || modVals[i] == null) return;
        modVals[i].setText(v);
        modVals[i].setTextColor(ok ? GREEN : DIM);
    }

    private void paintModules(boolean accOn, boolean cap) {
        String ch = AgentService.channelText();
        // 数据流向：App --WS(Tailscale)--> ECS --SSH 反向隧道--> VM
        String tail = ch.contains("重连") || ch.contains("未启动"
                ) ? " · 重连中" : (rttText.isEmpty() ? "" : " · " + rttText);
        mod(0, "WS›ECS›SSH›VM" + tail, AgentService.stateLevel() == 2);
        String ts = tsText;
        mod(1, ts, ts.contains("Tailscale") && !ts.contains("未连"));
        mod(2, accOn ? "运行中" : "未开启", accOn);
        int[] sz = ScreenCap.size();
        mod(3, cap ? ("已授权 " + sz[0] + "×" + sz[1]) : "未授权", cap);
        boolean btOn = BtBridge.connected();
        mod(4, btOn ? "已握手" : BtBridge.stateText(), btOn);
        boolean wdOk = Watchdog.healthy();
        mod(5, wdOk ? "正常" : "待修", wdOk);
        String net = NetGuard.stateText();
        mod(6, net, net.contains("在线"));
        // 视觉链路：主眼看结构（dump 即时），辅眼看图（截图按需取帧）
        mod(7, "dump 即时 · 截图 按需", accOn && cap);
    }

    /** 内网穿透概况：从 agentd 的 /ts 拉，30 秒一次 */
    /** 主动实测链路往返：不靠别人发命令，自己打一次 /health，数字才一直新鲜 */
    private volatile long rttAt = 0;
    private volatile boolean rttBusy = false;
    private void measureLink() {
        long now = System.currentTimeMillis();
        if (rttBusy || now - rttAt < 20000) return;
        final String base = httpBase();
        if (base.isEmpty()) return;
        rttAt = now; rttBusy = true;
        new Thread(new Runnable() {
            @Override public void run() {
                java.net.HttpURLConnection c = null;
                try {
                    long t0 = System.nanoTime();
                    c = (java.net.HttpURLConnection) new java.net.URL(base + "/ping").openConnection();
                    c.setConnectTimeout(4000); c.setReadTimeout(4000);
                    c.getResponseCode();
                    long ms = (System.nanoTime() - t0) / 1000000L;
                    rttText = ms + "ms";
                } catch (Throwable e) {
                    // 测不通就保留上一次真值，不编数字
                } finally {
                    if (c != null) try { c.disconnect(); } catch (Throwable ignored) { }
                    rttBusy = false;
                }
            }
        }, "rtt").start();
    }

    private void pollTs() {
        long now = System.currentTimeMillis();
        if (tsBusy) return;
        if (now - tsAt < 30000 && !"Tailscale —".equals(tsText)) return;
        tsAt = now;
        tsBusy = true;
        measureLink();
        final String base = httpBase();
        if (base.isEmpty()) return;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    java.net.URL u = new java.net.URL(base + "/ts");
                    java.net.HttpURLConnection c = (java.net.HttpURLConnection) u.openConnection();
                    c.setConnectTimeout(2500); c.setReadTimeout(4500);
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
                    // 链路面包屑：VM › ECS，外加本机最近一次真实往返
                    org.json.JSONArray ch = j.optJSONArray("chain");
                    if (ch != null && ch.length() > 0) {
                        StringBuilder sb = new StringBuilder();
                        for (int k = 0; k < ch.length(); k++) {
                            if (k > 0) sb.append(" › ");
                            sb.append(ch.getString(k));
                        }
                        linkText = sb.toString();
                    }
                    org.json.JSONObject rt = j.optJSONObject("rtt");
                    String me = TcpServer.localDev();
                    if (rt != null && rt.has(me)) {
                        rttText = Math.round(rt.optDouble(me, 0)) + "ms";
                    }
                } catch (Throwable e) {
                    if ("Tailscale —".equals(tsText)) tsText = "Tailscale 未连";
                } finally {
                    tsBusy = false;
                }
            }
        }, "ts-poll").start();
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

    /** 自检结果实时跟随：三秒一算，全绿就不显示那行字，保持一屏极简 */
    private void syncSelfTest() {
        if (animatingCaps) return;
        long now = System.currentTimeMillis();
        if (now - tsSyncAt < 3000) return;
        tsSyncAt = now;
        try {
            java.util.List<Caps.Item> items = Caps.all(this);
            int ok = 0;
            StringBuilder bad = new StringBuilder();
            for (Caps.Item it : items) {
                if (it.ok) ok++;
                else bad.append(bad.length() == 0 ? "" : " · ").append(it.label);
            }
            if (bad.length() == 0) {
                selfTest.setVisibility(View.GONE);
            } else {
                selfTest.setVisibility(View.VISIBLE);
                selfTest.setTextColor(DIM);
                selfTest.setText("自检 " + ok + "/" + items.size() + "　待补：" + bad);
            }
        } catch (Throwable ignored) { }
    }

    /** 对端在线：本机那台的 8899 能不能连上，6 秒一次，别把电池抽干 */
    private void probePeer() {
        long now = System.currentTimeMillis();
        if (now - peerAt < 6000) return;
        peerAt = now;
        final String[] ips = "redmi".equals(TcpServer.localDev())
                ? new String[]{"100.72.16.8", "192.168.1.132"}
                : new String[]{"100.88.232.80", "192.168.1.69"};
        new Thread(new Runnable() {
            @Override public void run() {
                boolean ok = false;
                for (String ip : ips) {
                    java.net.Socket s = new java.net.Socket();
                    try {
                        s.connect(new java.net.InetSocketAddress(ip, 8899), 1200);
                        ok = true;
                    } catch (Throwable ignored) {
                    } finally {
                        try { s.close(); } catch (Exception ignored) { }
                    }
                    if (ok) break;
                }
                peerOk = ok;
            }
        }, "peer-probe").start();
    }

    private boolean battOk() {
        if (Build.VERSION.SDK_INT < 23) return true;
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        return pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    private boolean notifOn() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        return nm == null || nm.areNotificationsEnabled();
    }

    // ---------- 诊断 ----------
    private void copyDiag() {
        StringBuilder sb = new StringBuilder();
        sb.append("立橙端到端诊断\n");
        sb.append("设备：").append(Build.MODEL).append(" / Android ").append(Build.VERSION.SDK_INT).append('\n');
        sb.append("状态：").append(AgentService.stateText()).append('\n');
        sb.append("通道：").append(AgentService.channelText()).append('\n');
        sb.append("统计：").append(Runtime.brief("")).append('\n');
        sb.append("主端点：").append(urlEt.getText().toString().trim()).append('\n');
        sb.append("备端点：").append(url2Et.getText().toString().trim()).append('\n');
        sb.append("能力：").append(Caps.line(this)).append('\n');
        sb.append("蓝牙：").append(BtBridge.stateText()).append('\n');
        sb.append("网络：").append(NetGuard.stateText()).append('\n');
        int[] sz = ScreenCap.size();
        sb.append("截图：").append(ScreenCap.isReady() ? (sz[0] + "x" + sz[1]) : "未授权").append('\n');
        sb.append("最近错误：").append(AgentService.lastError == null ? "-" : AgentService.lastError).append('\n');
        sb.append("最近命令：\n").append(Runtime.tail(8));
        clip(sb.toString());
        toast("诊断已复制");
    }

    private volatile boolean updating = false;

    /** 装/升级数据中心：先对一次版本，别装完了又下一遍 */
    private void installNow() {
        final String url = getSharedPreferences("lcdc", MODE_PRIVATE).getString("apkUrl", "");
        if (url.isEmpty()) { toast("还没有下发 APK 地址，等云端推一次"); return; }
        if (updating) { toast("正在下载中，稍等"); return; }
        selfTest.setVisibility(View.VISIBLE);
        selfTest.setTextColor(DIM);
        selfTest.setText("检查数据中心版本…");
        new Thread(new Runnable() {
            @Override public void run() {
                final int[] v = Updater.dataCenterVersion(MainActivity.this);
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (v[1] > 0 && v[0] > 0 && v[1] <= v[0]) {
                            new AlertDialog.Builder(MainActivity.this)
                                    .setTitle("已是最新")
                                    .setMessage("数据中心已是 " + v[0] + "，线上也是 " + v[1] + "。\n还要按原地址再下一遍吗？")
                                    .setPositiveButton("仍然下载", new android.content.DialogInterface.OnClickListener() {
                                        @Override public void onClick(android.content.DialogInterface d, int w) { doInstall(url); }
                                    })
                                    .setNegativeButton("取消", new android.content.DialogInterface.OnClickListener() {
                                        @Override public void onClick(android.content.DialogInterface d, int w) { selfTest.setVisibility(View.GONE); }
                                    })
                                    .show();
                        } else {
                            doInstall(url);
                        }
                    }
                });
            }
        }).start();
    }

    private void doInstall(final String url) {
        if (updating) return;
        updating = true;
        final String md5 = getSharedPreferences("lcdc", MODE_PRIVATE).getString("apkMd5", "");
        selfTest.setVisibility(View.VISIBLE);
        selfTest.setTextColor(DIM);
        selfTest.setText("下载中…");
        new Thread(new Runnable() {
            @Override public void run() {
                StringBuilder sb = new StringBuilder();
                try {
                    String sz = Updater.download(MainActivity.this, url, md5);
                    sb.append("下载完成 ").append(sz).append("，拉起安装器…");
                    sb.append("\n").append(Updater.install(MainActivity.this));
                } catch (Throwable e) {
                    sb.append("失败：").append(e.getMessage());
                } finally {
                    updating = false;
                }
                final String out = sb.toString();
                ui.post(new Runnable() {
                    @Override public void run() {
                        selfTest.setTextColor(TXT);
                        selfTest.setText(out);
                    }
                });
            }
        }).start();
    }

    private void clip(String s) {        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("lcdc", s));
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private void open(String action) {
        try { startActivity(new Intent(action)); } catch (Exception ignored) { }
    }

    // ---------- 控件工厂 ----------
    private int dp(int v) { return (int) (v * d); }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        return t;
    }

    private LinearLayout card() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        int p = dp(13);
        l.setPadding(p, p, p, p);
        GradientDrawable g = new GradientDrawable();
        g.setColor(CARD);
        g.setCornerRadius(dp(16));
        l.setBackground(g);
        return l;
    }

    private EditText field(String hint) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setHintTextColor(0xFF6B7280);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        e.setTextColor(TXT);
        e.setSingleLine(true);
        GradientDrawable g = new GradientDrawable();
        g.setColor(CARD);
        g.setCornerRadius(dp(10));
        e.setBackground(g);
        e.setPadding(dp(9), dp(7), dp(9), dp(7));
        return e;
    }

    private Button miniBtn(String label, boolean primary) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        b.setAllCaps(false);
        b.setMinHeight(0);
        b.setMinWidth(0);
        b.setPadding(0, 0, 0, 0);
        GradientDrawable g = new GradientDrawable();
        g.setColor(primary ? ORANGE : CARD2);
        g.setCornerRadius(dp(12));
        if (primary) g.setStroke(dp(2), 0xFFFFB27A);
        b.setBackground(g);
        b.setTextColor(primary ? 0xFF111318 : TXT);
        return b;
    }

    private void addEven(LinearLayout row, Button b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(42), 1f);
        lp.rightMargin = dp(6);
        row.addView(b, lp);
    }

    /** 创建小胶囊，2 行 × 4 格：第1行 无障碍/截图/无障自启/通知·电池（同格），第2行 已握手/同网识别/网络自切/声波互联 */
    private void buildChips() {
        chips = new TextView[9];

        // 第一行
        addTextChip(chipRow1, 0);
        addTextChip(chipRow1, 1);
        addTextChip(chipRow1, 6);
        addNotifBattCell();

        // 第二行：蓝牙握手/同网识别/网络自切/声波互联已整体移交「立橙数据中心」，守护不再保留入口
        // addBtCell(); addWifiCell(); addTextChip(chipRow2, 7); addTextChip(chipRow2, 8);
    }

    private LinearLayout.LayoutParams cellLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.rightMargin = dp(5);
        return lp;
    }

    private void addTextChip(LinearLayout row, int idx) {
        TextView c = text("", 10, DIM, false);
        c.setGravity(Gravity.CENTER);
        c.setSingleLine(true);
        c.setPadding(dp(2), dp(6), dp(2), dp(6));
        paintChip(c, CARD2);
        chips[idx] = c;
        row.addView(c, cellLp());
    }

    /** 通知 + 电池 挤在同一格里，样式各自不变 */
    private void addNotifBattCell() {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.HORIZONTAL);
        cell.setGravity(Gravity.CENTER);
        cell.setPadding(dp(1), dp(5), dp(1), dp(5));
        TextView a = text("", 9, DIM, false);
        a.setSingleLine(true);
        a.setPadding(0, 0, dp(3), 0);
        TextView b = text("", 9, DIM, false);
        b.setSingleLine(true);
        cell.addView(a);
        cell.addView(b);
        cell.setContentDescription("通知 电池");
        chips[2] = a;
        chips[3] = b;
        chipRow1.addView(cell, cellLp());
    }

    /** 蓝牙那格是"两环相扣"，不用对号 */
    private void addBtCell() {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.HORIZONTAL);
        cell.setGravity(Gravity.CENTER);
        cell.setPadding(dp(2), dp(5), dp(2), dp(5));
        btHands = new HandsView(this);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(dp(20), dp(14));
        hp.rightMargin = dp(3);
        cell.addView(btHands, hp);
        btChipText = text("蓝牙", 10, DIM, false);
        btChipText.setSingleLine(true);
        cell.addView(btChipText);
        cell.setContentDescription("蓝牙握手 未连");
        chips[4] = btChipText;
        chipRow2.addView(cell, cellLp());
    }

    /** 同网识别：镂空绿 WiFi 扇形紧贴文字 */
    private void addWifiCell() {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.HORIZONTAL);
        cell.setGravity(Gravity.CENTER);
        cell.setPadding(dp(2), dp(5), dp(2), dp(5));
        android.widget.ImageView iv = new android.widget.ImageView(this);
        iv.setImageResource(R.drawable.ic_wifi);
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(dp(12), dp(12));
        ip.rightMargin = dp(1);
        cell.addView(iv, ip);
        TextView tx = text("同网识别", 10, DIM, false);
        tx.setSingleLine(true);
        tx.setPadding(0, 0, 0, 0);
        cell.addView(tx);
        cell.setContentDescription("同网识别");
        chips[5] = tx;
        chipRow2.addView(cell, cellLp());
    }

    /** 点「无障碍 / 截图 / 通知 / 电池」这四个小胶囊，就地修 */
    private void bindChipClicks() {
        for (int i = 0; i < 4 && i < chips.length; i++) {
            final int idx = i;
            if (chips[i] == null) continue;
            chips[i].setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { quickFix(idx); }
            });
        }
    }

    /** 模块行本身就是入口：哪项不通，点它直接跳到对应设置页 */
    private void openModule(int i) {
        switch (i) {
            case 0: {
                getSharedPreferences("lcdc", MODE_PRIVATE).edit()
                        .putString("token", DEFAULT_TOKEN).apply();
                AgentService.restart(this);
                toast("正在重连云端链路");
                refresh();
                return;
            }
            case 1:
                tsAt = 0L;
                pollTs();
                toast("正在刷新内网穿透…");
                return;
            case 2: quickFix(0); return;
            case 3: quickFix(1); return;
            case 4: open(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS); return;
            case 5: quickFix(3); return;
            case 6: open(android.provider.Settings.ACTION_WIFI_SETTINGS); return;
            case 7:
                new android.app.AlertDialog.Builder(this)
                        .setTitle("视觉链路")
                        .setMessage("主眼 · 无障碍节点树（dump）\n"
                                + "读当前窗口每个控件的 text/bounds，落点取边界中心，即取即有。\n\n"
                                + "辅眼 · 截屏（MediaProjection）\n"
                                + "按需抓单帧，JPEG 压缩后回传；一次约 1~3 秒，不做连续监看。\n\n"
                                + "原则：能 dump 就 dump，dump 说不清才截图，操作完回读验证。")
                        .setPositiveButton("知道了", null).show();
                return;
            default: return;
        }
    }

    private void quickFix(int i) {
        if (i == 0) {
            if (AccGuard.trySilentEnable(this)) { toast("已静默写回无障碍"); refresh(); }
            else open(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS);
        } else if (i == 1) {
            ScreenCap.launchRequest(this, REQ_CAP);
        } else if (i == 2) {
            if (Build.VERSION.SDK_INT >= 33) {
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
            } else toast("系统无需申请");
        } else if (i == 3) {
            try {
                Intent it = new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                it.setData(android.net.Uri.parse("package:" + getPackageName()));
                startActivity(it);
            } catch (Exception e) {
                open(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
            }
        }
    }

    private void paintBg(View v, int color) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(8));
        v.setBackground(g);
    }

    // ---------- 生命周期 ----------
    @Override
    protected void onActivityResult(int req, int code, Intent data) {
        super.onActivityResult(req, code, data);
        if (req == REQ_CAP) {
            if (code == RESULT_OK && data != null) ScreenCap.start(this, code, data);
            refresh();
        }
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] p, int[] g) {
        super.onRequestPermissionsResult(req, p, g);
        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        ui.removeCallbacks(ticker);
        ui.post(ticker);
        ui.removeCallbacks(beat);
        ui.post(beat);
    }

    @Override
    protected void onPause() {
        super.onPause();
        ui.removeCallbacks(ticker);
        ui.removeCallbacks(beat);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        CUR = new WeakReference<MainActivity>(null);
    }
}
