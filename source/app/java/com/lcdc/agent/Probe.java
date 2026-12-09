package com.lcdc.agent;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.util.Log;

import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * 立橙守护的探活：只探「立橙数据中心」，不探自己、不探老端。
 *
 * 判据很朴素——数据中心自带同网服务端监听 8899，进程活着这个口就在，
 * 比读进程列表更可靠（华为/小米的 getRunningAppProcesses 都被限成只能看到自己）。
 *
 * 每 15 分钟醒一次；掉线就发一条通知，点通知直接把数据中心拉回前台。
 * 守护自己不长驻轮询，全靠 AlarmManager，耗电极低。
 */
public class Probe {

    private static final String TAG = "LcdcProbe";
    public static final String ACTION = "com.lcdc.agent.PROBE";
    private static final String CH = "lcdc_probe";
    private static final int NOTIF_ID = 2001;
    private static final long PERIOD_MS = 15 * 60 * 1000L;
    private static final String DC_PKG = "com.licheng.datacenter";

    public static void start(Context c) {
        schedule(c, PERIOD_MS);
    }

    private static void schedule(Context c, long delayMs) {
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            PendingIntent pi = pending(c);
            if (Build.VERSION.SDK_INT >= 23) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + delayMs, pi);
            } else {
                am.set(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + delayMs, pi);
            }
        } catch (Throwable t) {
            Log.w(TAG, "schedule fail " + t.getMessage());
        }
    }

    private static PendingIntent pending(Context c) {
        Intent i = new Intent(c, ProbeReceiver.class);
        i.setAction(ACTION);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(c, 2001, i, flags);
    }

    /** 线上一轮：探数据中心 → 发通知 → 排下一轮 */
    public static void tick(final Context c) {
        // 广播是在主线程回调的，HTTP 不能放这儿，否则直接 NetworkOnMainThread
        final Context app = c.getApplicationContext();
        new Thread(new Runnable() {
            @Override public void run() {
                boolean alive = dcAlive();
                notifyState(app, alive);
                schedule(app, PERIOD_MS);
                Log.i(TAG, "probe dc alive=" + alive);
            }
        }, "lcdc-probe").start();
    }

    /**
     * 判据换成人话版：直接问 ECS 的 /devs，里面有没有 dc- 开头的自握通道在线。
     * 比本机端口靠谱——数据中心是出站连 ECS 的，本地不监听，端口探不出来。
     */
    private static boolean dcAlive() {
        java.net.HttpURLConnection c = null;
        try {
            c = (java.net.HttpURLConnection) new java.net.URL(
                    "http://101.200.229.90:18898/devs").openConnection();
            c.setConnectTimeout(2500);
            c.setReadTimeout(2500);
            java.io.InputStream in = c.getInputStream();
            StringBuilder sb = new StringBuilder();
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(in, "UTF-8"));
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            r.close();
            String body = sb.toString();
            // 只看有没有任何 dc- 设备 online=true
            int i = 0;
            while (true) {
                i = body.indexOf("\"dc-", i);
                if (i < 0) break;
                int seg = body.indexOf("online", i);
                if (seg > 0 && body.indexOf("true", seg) > 0
                        && body.indexOf("true", seg) - seg < 40) return true;
                i += 3;
            }
            return false;
        } catch (Throwable t) {
            Log.w(TAG, "dcAlive http fail " + t.getMessage());
            return false;
        } finally {
            try { if (c != null) c.disconnect(); } catch (Throwable ignored) { }
        }
    }

    private static void notifyState(Context c, boolean alive) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(CH, "立橙探活", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(true);
                nm.createNotificationChannel(ch);
            }
            Intent open = new Intent();
            open.setClassName(DC_PKG, DC_PKG + ".MainActivity");
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent pi;
            int f = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) f |= PendingIntent.FLAG_IMMUTABLE;
            try {
                pi = PendingIntent.getActivity(c, 2002, open, f);
            } catch (Throwable t) {
                // 数据中心没装：退回应用市场/详情页
                Intent alt = new Intent(Intent.ACTION_VIEW, Uri.parse("package:" + DC_PKG));
                pi = PendingIntent.getActivity(c, 2002, alt, f);
            }
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(c, CH) : new Notification.Builder(c);
            b.setContentTitle(alive ? "数据中心在线" : "数据中心掉线")
                    .setContentText(alive ? "点这里回到数据中心" : "点这里把数据中心拉起来")
                    .setSmallIcon(android.R.drawable.stat_notify_sync)
                    .setContentIntent(pi)
                    .setOngoing(alive)
                    .setAutoCancel(!alive);
            nm.notify(NOTIF_ID, b.build());
        } catch (Throwable t) {
            Log.w(TAG, "notify fail " + t.getMessage());
        }
    }
}
