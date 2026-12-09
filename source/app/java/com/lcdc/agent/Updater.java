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
    static boolean doneClicked = false;
    static boolean pickClicked = false;
    static boolean pwdDone = false;

    public static File apkFile(Context c) {
        return new File(c.getFilesDir(), FILE);
    }


    /**
     * 数据中心版本对照：{本地已装 versionCode, 线上清单 versionCode}
     * 查不到就是 -1。装升级前先问一句，别再"装完了又下一遍"。
     */
    public static int[] dataCenterVersion(Context c) {
        int local = -1, remote = -1;
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo("com.licheng.datacenter", 0);
            local = pi.versionCode;
        } catch (Exception ignored) { }
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL("https://lcdc.pages.dev/version.json").openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            conn.setInstanceFollowRedirects(true);
            if (conn.getResponseCode() == 200) {
                InputStream is = conn.getInputStream();
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = is.read(buf)) != -1) bo.write(buf, 0, n);
                is.close();
                remote = new org.json.JSONObject(bo.toString("UTF-8")).optInt("versionCode", -1);
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Exception ignored) { }
        }
        return new int[]{local, remote};
    }

    public static String version(Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return pi.versionName + "(" + pi.versionCode + ")";
        } catch (Exception e) {
            return "?";
        }
    }

    static long contentTotal(String cr) {
        if (cr == null) return -1;
        int i = cr.lastIndexOf('/');
        if (i < 0) return -1;
        try { return Long.parseLong(cr.substring(i + 1).trim()); } catch (Exception e) { return -1; }
    }

    /** 下载：Range 断点续传 + 最多 5 次重试。先写 .part，md5 过了才改名。返回 "字节数B" */
    public static String download(Context c, String url, String md5) throws Exception {
        return downloadTo(url, md5, apkFile(c));
    }

    /** 下载到指定文件；Range 断点续传 + 最多 5 次重试。返回 "字节数B" */
    public static String downloadTo(String url, String md5, File out) throws Exception {
        File part = new File(out.getAbsolutePath() + ".part");
        Exception last = null;
        for (int attempt = 1; attempt <= 5; attempt++) {
            long have = part.exists() ? part.length() : 0L;
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(30000);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestProperty("Accept-Encoding", "identity");
                if (have > 0) conn.setRequestProperty("Range", "bytes=" + have + "-");

                int code = conn.getResponseCode();
                if (code == 416) {
                    if (md5 == null || md5.length() == 0 || md5(part).equalsIgnoreCase(md5)) {
                        if (out.exists()) out.delete();
                        if (!part.renameTo(out)) throw new Exception("rename 失败");
                        return out.length() + "B";
                    }
                    part.delete();
                    throw new Exception("416 且校验不过");
                }
                if (code == 206) {
                    Log.i(TAG, "resume from " + have + "B");
                } else if (code == 200) {
                    if (have > 0) { have = 0L; part.delete(); Log.i(TAG, "no-range, restart"); }
                } else {
                    throw new Exception("http " + code);
                }

                long total = contentTotal(conn.getHeaderField("Content-Range"));
                if (total <= 0) {
                    long cl = conn.getContentLength();
                    total = cl > 0 ? cl + have : -1L;
                }

                InputStream in = conn.getInputStream();
                FileOutputStream fo = new FileOutputStream(part, have > 0);
                long got = have;
                byte[] buf = new byte[32768];
                int n;
                try {
                    while ((n = in.read(buf)) > 0) { fo.write(buf, 0, n); got += n; }
                } finally {
                    try { fo.flush(); } catch (Exception ignored) { }
                    try { fo.close(); } catch (Exception ignored) { }
                    try { in.close(); } catch (Exception ignored) { }
                }
                if (total > 0 && got < total) throw new Exception("短 " + (total - got) + "B");

                if (md5 != null && md5.length() > 0) {
                    String g = md5(part);
                    if (!g.equalsIgnoreCase(md5)) { part.delete(); throw new Exception("md5 不符 " + g); }
                }
                if (out.exists()) out.delete();
                if (!part.renameTo(out)) throw new Exception("rename 失败");
                Log.i(TAG, "downloaded " + got + "B @attempt" + attempt);
                return got + "B";
            } catch (Exception e) {
                last = e;
                Log.i(TAG, "download attempt " + attempt + " 失败: " + e);
                if (attempt < 5) {
                    try { Thread.sleep(1500L * attempt); } catch (InterruptedException ie) { break; }
                }
            } finally {
                if (conn != null) try { conn.disconnect(); } catch (Exception ignored) { }
            }
        }
        throw new Exception("下载 5 次均失败: " + (last == null ? "?" : last.getMessage()));
    }

    /** 读 APK 自己的包名/版本，用来核对"下到的到底是谁"，防止装错包 */
    static String pkgOf(Context c, File f) {
        try {
            android.content.pm.PackageInfo pi = c.getPackageManager()
                    .getPackageArchiveInfo(f.getAbsolutePath(), 0);
            if (pi == null) return "? 0(0)";
            return pi.packageName + " " + pi.versionName + "(" + pi.versionCode + ")";
        } catch (Throwable e) {
            return "? " + e.getMessage();
        }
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
        doneClicked = false;
        pickClicked = false;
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

    /**
     * 装「别人的」包：只把系统安装器拉起来，自己不点按钮。
     * 点「更新/仍然安装/完成」的活儿交给对面那台（它这时还活着）。
     */
    public static String installApk(Context c, File f) {
        if (!f.exists() || f.length() < 10000) return "no_apk";
        if (Build.VERSION.SDK_INT >= 26 && !c.getPackageManager().canRequestPackageInstalls()) {
            return "need_permission";
        }
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(Uri.parse("content://" + c.getPackageName() + ".files/" + f.getName()),
                    "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
            return "installer_opened";
        } catch (Exception e) {
            return "error: " + e.getMessage();
        }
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
        if (round > 60) return;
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
                } else {
                    // ② 安装收尾：小米安装成功页只印「完成 / 打开」，没有「安装完成」四个字。
                    //    装完的包不靠手点图标——PeerGuard 的 PACKAGE_ADDED 广播会把对面拉起来，
                    //    这里只负责把「完成」点掉，别把自己卡在安装器上。
                    if (!doneClicked) {
                        try {
                            if (acc.tapText("完成", 0)) { doneClicked = true; Log.i(TAG, "点 完成"); }
                            else if (acc.tapText("打开", 0)) { doneClicked = true; Log.i(TAG, "点 打开"); }
                        } catch (Exception ignored) { }
                    }
                    // ③ 投屏授权：对面起来约 1.5 秒后会自己申请投影。先在选择器里选中它，再点开始。
                    //    这一步必须守在「完成」之后，所以整段窗口要够长（见下面的轮数上限）。
                    if (doneClicked) {
                        if (!pickClicked) {
                            for (String nm : new String[]{"立橙数据中心", "立橙端到端"}) {
                                try { if (acc.tapText(nm, 0)) { pickClicked = true; Log.i(TAG, "选 " + nm); break; } } catch (Exception ignored) { }
                            }
                        }
                        for (String w : new String[]{"开始录制或投放", "开始录制", "立即开始", "立即开始录制", "允许"}) {
                            try { if (acc.tapText(w, 0)) { Log.i(TAG, "点 " + w); break; } } catch (Exception ignored) { }
                        }
                    }
                }
                autoClick(round + 1);
            }
        }, 1200);
    }
}
