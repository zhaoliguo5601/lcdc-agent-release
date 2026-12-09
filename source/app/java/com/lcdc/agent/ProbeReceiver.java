package com.lcdc.agent;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** 探活闹钟的落地端：醒了就干一轮，然后自己再排下一轮 */
public class ProbeReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context c, Intent i) {
        try {
            Probe.tick(c);
        } catch (Throwable t) {
            Log.w("LcdcProbe", "tick fail " + t.getMessage());
        }
    }
}
