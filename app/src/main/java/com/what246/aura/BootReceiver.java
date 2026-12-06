package com.what246.aura;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent intent) {
        String a = intent == null ? null : intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(a) || "android.intent.action.QUICKBOOT_POWERON".equals(a)) {
            Intent s = new Intent(c, AuraService.class);
            s.setAction(AuraService.ACTION_BOOT);
            c.startForegroundService(s);
        } else if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)) {
            AuraService.start(c);
        }
    }
}
