package com.lcdc.agent;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 开机自动拉起常驻服务 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            AgentService.start(ctx);
            com.lcdc.agent.Probe.start(ctx);   // 开机就排上探活闹钟（只探数据中心）
        }
    }
}
