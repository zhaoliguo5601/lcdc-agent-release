package com.lcdc.agent;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.app.PendingIntent;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Base64;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;

/** 自更新：下载 APK → 拉起系统安装器 → 无障碍代点确认 */
public class Updater {

    static final String TAG = "LcdcUpdate";
    static final String FILE = "lcdc-update.apk";
    static boolean riskChecked = false;
    static boolean pwdDone = false;

    public static File apkFile(Context c) {
        return new File(c.getFilesDir(), FILE);
    }

    public static String version(Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return pi.versionName + "(" + pi.versionCode + ")";
        } catch (Exception e) {
            return "?";
        }
    }

    /** 下载并校验；返回 "字节数B" */
    public static String download(Context c, String url, String md5) throws Exception {
        File f = apkFile(c);
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(90000);
        conn.connect();
        int code = conn.getResponseCode();
        if (code != 200) throw new Exception("http " + code);
        InputStream in = conn.getInputStream();
        FileOutputStream out = new FileOutputStream(f);
        byte[] buf = new byte[16384];
        int n;
        long total = 0;
        try {
            while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); total += n; }
        } finally {
            try { out.close(); } catch (Exception ignored) { }
            try { in.close(); } catch (Exception ignored) { }
            conn.disconnect();
        }
        if (md5 != null && md5.length() > 0) {
            String got = md5(f);
            if (!got.equalsIgnoreCase(md5)) throw new Exception("md5 不符 " + got);
        }
        Log.i(TAG, "downloaded " + total + "B");
        return total + "B";
    }

    static String md5(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        in.close();
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    /** 拉起安装器；返回 installing / need_permission / no_apk */
    public static String install(Context c) {
        File f = apkFile(c);
        if (!f.exists() || f.length() < 10000) return "no_apk";
        if (Build.VERSION.SDK_INT >= 26 && !c.getPackageManager().canRequestPackageInstalls()) {
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + c.getPackageName()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                c.startActivity(i);
            } catch (Exception ignored) { }
            return "need_permission";
        }
        riskChecked = false;
        pwdDone = false;
        // 先走 PackageInstaller 会话：系统自己的安装 UI，不易被应用市场接管
        try {
            sessionInstall(c);
            return "installing(session)";
        } catch (Throwable e) {
            Log.w(TAG, "session install fail: " + e.getMessage());
        }
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(Uri.parse("content://" + c.getPackageName() + ".files/" + FILE),
                    "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
        } catch (Exception e) {
            Log.e(TAG, "install intent fail", e);
            return "error: " + e.getMessage();
        }
        autoClick(0);
        return "installing(view)";
    }

    /** 会话式安装：写入 Session 后由系统弹一次确认，不再走 ACTION_VIEW */
    static void sessionInstall(Context c) throws Exception {
        File f = apkFile(c);
        PackageInstaller pi = c.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams sp = new PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        sp.setAppPackageName(c.getPackageName());
        int sid = pi.createSession(sp);
        PackageInstaller.Session s = pi.openSession(sid);
        try {
            InputStream in = new java.io.FileInputStream(f);
            OutputStream out = s.openWrite("base.apk", 0, f.length());
            try {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                out.flush();
                // fsync 必须在流关闭前：关了再 fsync 会直接抛，导致整个会话装不上
                try { s.fsync(out); } catch (Throwable ignored) { }
            } finally {
                try { in.close(); } catch (Exception ignored) { }
                try { out.close(); } catch (Exception ignored) { }
            }
            final String act = c.getPackageName() + ".INSTALL_RESULT";
            BroadcastReceiver rec = new BroadcastReceiver() {
                @Override public void onReceive(Context ctx, Intent it) {
                    int st = it.getIntExtra(PackageInstaller.EXTRA_STATUS, -1);
                    String msg = it.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                    Log.i(TAG, "session status " + st + " " + msg);
                    if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                        Intent confirm = (Intent) it.getParcelableExtra(Intent.EXTRA_INTENT);
                        if (confirm != null) {
                            confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            try { ctx.startActivity(confirm); } catch (Exception e) { Log.w(TAG, "confirm start fail", e); }
                            autoClick(0);
                        }
                    }
                    try { ctx.unregisterReceiver(this); } catch (Exception ignored) { }
                }
            };
            c.registerReceiver(rec, new IntentFilter(act));
            Intent res = new Intent(act).setPackage(c.getPackageName());
            res.setClass(c, InstallResultReceiver.class);
            PendingIntent pit = PendingIntent.getBroadcast(c, sid, res,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
            s.commit(pit.getIntentSender());
            Log.i(TAG, "session committed " + sid);
        } finally {
            try { s.close(); } catch (Exception ignored) { }
        }
        autoClick(0);
    }

    /** 安装器在前台时，代点「继续安装 / 安装 / 允许」 */
    static void autoClick(final int round) {
        if (round > 40) return;
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() {
                AgentAccessibility acc = AgentAccessibility.get();
                if (acc == null) { autoClick(round + 1); return; }
                String pkg = acc.currentPkg();
                if (pkg == null) { autoClick(round + 1); return; }
                boolean installer = pkg.contains("packageinstaller")
                        || pkg.contains("hwid")
                        || pkg.contains("systemmanager")
                        || pkg.contains("appmarket")
                        || pkg.contains("install");
                if (pkg.contains("hwid")) {
                    // 华为账号侧载验证页：自动填密码并确认，省掉人手输入
                    if (!pwdDone) {
                        Context c = AgentService.ctx();
                        String enc = c == null ? "" : c.getSharedPreferences("lcdc", Context.MODE_PRIVATE)
                                .getString("hwPwd", "");
                        if (!enc.isEmpty()) {
                            try {
                                String pwd = new String(Base64.decode(enc, Base64.NO_WRAP), "UTF-8");
                                if (acc.typeIntoFirstEdit(pwd)) {
                                    pwdDone = true;
                                    Log.i(TAG, "已填入华为账号密码");
                                    try { acc.tapText("确定", 0); } catch (Exception ignored) { }
                                    autoClick(round + 1);
                                    return;
                                }
                            } catch (Throwable e) {
                                Log.w(TAG, "填密码失败 " + e.getMessage());
                            }
                        }
                    }
                }
                if (installer) {
                    // 华为侧载确认页有一个必勾的「已了解此应用未经检测」，不勾则"继续安装"无效
                    if (!riskChecked) {
                        try {
                            if (acc.tapText("已了解此应用未经检测", 0)) {
                                riskChecked = true;
                                Log.i(TAG, "勾选 已了解此应用未经检测");
                            }
                        } catch (Exception ignored) { }
                    }
                    String[] words = {"继续安装", "继续更新", "仍然安装", "仍要安装", "允许", "确定"};
                    for (String w : words) {
                        try { if (acc.tapText(w, 0)) { Log.i(TAG, "点 " + w); break; } } catch (Exception ignored) { }
                    }
                }
                autoClick(round + 1);
            }
        }, 1200);
    }
}
