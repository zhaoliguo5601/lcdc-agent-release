package com.lcdc.agent;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

/**
 * 同机双包互拉的另一半：立橙执行端（本包）拉起立橙数据中心（com.licheng.datacenter）。
 *
 * 覆盖安装会杀掉整个包的所有进程，自己救不了自己。数据中心是另一个包，
 * 它装完/被清理时由本 App 拉；本 App 装完/被清理时由它拉。两边各管一半。
 */
public class PeerGuard {

    public static final String PEER_PKG = "com.licheng.datacenter";
    private static final String PEER_ACT = "com.licheng.datacenter.MainActivity";
    private static final String CH_ID = "peer_guard";
    private static final int NOTI_ID = 8802;

    public static class PeerReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context ctx, Intent it) {
            if (ctx == null || it == null || it.getAction() == null) return;
            Uri data = it.getData();
            String pkg = data == null ? null : data.getSchemeSpecificPart();
            if (pkg == null || !PEER_PKG.equals(pkg)) return;
            if (Intent.ACTION_PACKAGE_REMOVED.equals(it.getAction())) {
                // 覆盖安装中间态的移除，交给后面的 ADDED 处理
                if (it.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return;
            }
            final Context app = ctx.getApplicationContext();
            // 装完立刻拉一次，再隔 3 秒补一次：第一次可能撞上安装器还没退
            post(app, 600L, "包变更");
            post(app, 3500L, "包变更补拉");
        }
    }

    private static void post(final Context app, long delayMs, final String why) {
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() {
                launchPeer(app, why);
            }
        }, delayMs);
    }

    public static boolean launchPeer(Context ctx, String why) {
        if (ctx == null) return false;
        try {
            Intent i = new Intent();
            i.setClassName(PEER_PKG, PEER_ACT);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            if (ctx instanceof Activity) ((Activity) ctx).startActivity(i);
            else ctx.startActivity(i);
            return true;
        } catch (Exception e) {
            notifyManual(ctx, why);
            return false;
        }
    }

    /** 后台拉起被系统拦时，至少留一条通知能点。 */
    public static void notifyManual(Context ctx, String why) {
        try {
            NotificationManager nm = (NotificationManager)
                    ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = new NotificationChannel(
                        CH_ID, "数据中心互拉", NotificationManager.IMPORTANCE_HIGH);
                nm.createNotificationChannel(ch);
            }
            Intent open = new Intent();
            open.setClassName(PEER_PKG, PEER_ACT);
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getActivity(ctx, 8802, open, flags);

            Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(ctx, CH_ID)
                    : new Notification.Builder(ctx);
            b.setSmallIcon(android.R.drawable.stat_notify_sync)
                    .setContentTitle("数据中心没在跑")
                    .setContentText("点这里把它拉回来（" + why + "）")
                    .setAutoCancel(true)
                    .setContentIntent(pi);
            nm.notify(NOTI_ID, b.build());
        } catch (Exception ignored) {}
    }

    public static boolean canStartFromBackground(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        try { return Settings.canDrawOverlays(ctx); } catch (Exception e) { return false; }
    }

    public static void openOverlaySettings(Activity a) {
        try {
            a.startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + a.getPackageName())));
        } catch (Exception e) {
            try { a.startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)); }
            catch (Exception ignored) {}
        }
    }
}
