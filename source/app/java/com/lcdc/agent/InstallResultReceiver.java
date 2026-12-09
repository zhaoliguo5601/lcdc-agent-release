package com.lcdc.agent;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.util.Log;

/** 静态接收器：安装结束后系统广播会把进程冷启动起来，这里先把服务拉起、再把界面打开 */
public class InstallResultReceiver extends BroadcastReceiver {

    static final String TAG = "LcdcUpdate";

    @Override public void onReceive(Context c, Intent it) {
        int st = it.getIntExtra(PackageInstaller.EXTRA_STATUS, -1);
        Log.i(TAG, "static install result " + st);
        if (st == PackageInstaller.STATUS_SUCCESS) {
            try {
                AgentService.start(c);
            } catch (Throwable e) {
                Log.w(TAG, "start service fail " + e.getMessage());
            }
            try {
                Intent i = new Intent(c, GlobeActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                c.startActivity(i);
            } catch (Throwable e) {
                Log.w(TAG, "open ui fail " + e.getMessage());
            }
        }
    }
}
