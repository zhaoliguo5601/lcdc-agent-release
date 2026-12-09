package com.lcdc.agent;

import android.content.Context;
import android.content.pm.PackageManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 整机自检：脑（服务/WS）、眼（dump + 截图）、手（手势）、嘴（TTS）、耳（录音）、腿（拉起 App）。
 * 能自修的先自修，修不了的如实上报，交给蓝牙互拉或人工。
 */
public class SelfCheck {

    private static final String TAG = "LcdcSelf";

    public static String run(Context c, boolean fix) {
        JSONObject o = new JSONObject();
        JSONArray fixes = new JSONArray();
        try {
            // 脑：服务 + WS 心跳
            boolean brain = AgentService.isRunning() && AgentService.wsAlive();
            o.put("brain", brain);

            // 眼一：无障碍可用（能读界面）
            boolean eyeDump = AgentAccessibility.get() != null && AccGuard.isSelfEnabled(c);
            if (!eyeDump && fix) {
                if (AccGuard.trySilentEnable(c)) {
                    Thread.sleep(400);
                    eyeDump = AgentAccessibility.get() != null && AccGuard.isSelfEnabled(c);
                    if (eyeDump) fixes.put("无障碍已静默重写");
                }
            }
            o.put("eye_dump", eyeDump);

            // 眼二：MediaProjection 截图
            boolean capReady = ScreenCap.isReady();
            long capAge = ScreenCap.lastAgeMs();
            o.put("eye_cap", capReady);
            o.put("cap_age_ms", capAge);

            // 手：能派发手势（无障碍实例在即可）
            boolean hand = AgentAccessibility.get() != null;
            o.put("hand", hand);

            // 嘴：TTS
            boolean mouth = AudioUtil.tts(c) != null;
            o.put("mouth", mouth ? true : "unknown");

            // 耳：录音权限
            boolean ear = c.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED;
            o.put("ear", ear);

            // 腿：能拉起目标 App
            boolean leg = c.getPackageManager().getLaunchIntentForPackage("com.huawei.smarthome") != null
                    || c.getPackageManager().getLaunchIntentForPackage("com.midea.ai") != null
                    || c.getPackageManager().getLaunchIntentForPackage("com.lcdc.agent") != null;
            o.put("leg", leg);

            // 网络守护状态
            o.put("net", NetGuard.stateText());
            o.put("bt", BtBridge.stateText());

            o.put("fixes", fixes);
            try { o.put("caps", Caps.json(c)); } catch (Throwable ignored) { }
            o.put("ok", brain && eyeDump && capReady && hand && ear && leg);
        } catch (Throwable e) {
            Log.e(TAG, "selfcheck fail", e);
            try { o.put("err", String.valueOf(e.getMessage())); } catch (Exception ignored) { }
        }
        return o.toString();
    }
}
