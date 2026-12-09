package com.lcdc.agent;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Context;
import android.content.Intent;
import android.provider.Settings;
import android.util.Log;
import android.view.accessibility.AccessibilityManager;

import java.util.List;

/** 无障碍自修：定时核对本服务是否还在系统启用列表里；能静默重写就重写，不行就报警 */
public class AccGuard {

    private static final String TAG = "LcdcAccGuard";
    public static volatile String lastReport = "未检测";

    /** 真实的系统启用状态（不要信 onServiceConnected 的一次性回调，系统会静默掐掉） */
    public static boolean isSelfEnabled(Context ctx) {
        try {
            AccessibilityManager am = (AccessibilityManager)
                    ctx.getSystemService(Context.ACCESSIBILITY_SERVICE);
            if (am == null) return false;
            List<AccessibilityServiceInfo> list =
                    am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK);
            if (list == null) return false;
            for (AccessibilityServiceInfo i : list) {
                String id = i.getId();
                if (id != null && id.contains(ctx.getPackageName())) return true;
            }
        } catch (Throwable e) {
            Log.w(TAG, "probe fail " + e.getMessage());
        }
        return false;
    }

    /** 静默重开：需要 WRITE_SECURE_SETTINGS（adb 一次性授予），没权限会抛 SecurityException */
    public static boolean trySilentEnable(Context ctx) {
        try {
            String me = ctx.getPackageName() + "/" + AgentAccessibility.class.getName();
            String cur = Settings.Secure.getString(ctx.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (cur == null) cur = "";
            if (cur.contains(me)) return true;
            String next = cur.isEmpty() ? me : cur + ":" + me;
            Settings.Secure.putString(ctx.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next);
            Settings.Secure.putInt(ctx.getContentResolver(),
                    Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            Log.i(TAG, "silent enable ok");
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "silent enable fail: " + e.getMessage());
            return false;
        }
    }

    public static Intent settingsIntent() {
        Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return i;
    }

    /** 周期性自检，返回一段短状态给云端上报 */
    public static String check(Context ctx) {
        if (isSelfEnabled(ctx)) {
            AgentService.setAccReady(true);
            lastReport = "ok";
            return lastReport;
        }
        AgentService.setAccReady(false);
        if (trySilentEnable(ctx)) {
            lastReport = "silent-fix";
            Log.i(TAG, "无障碍被关，已静默重开");
            return lastReport;
        }
        lastReport = "off";
        AgentService.warnAccessibilityOff();
        return lastReport;
    }
}
