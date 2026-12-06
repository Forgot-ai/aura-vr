package com.what246.aura;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.ComponentName;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

public final class KioskKeyService extends AccessibilityService {
    private static volatile KioskKeyService current;
    private int count;
    private long first;

    @Override
    protected void onServiceConnected() {
        current = this;
        applyFlags();
    }

    @Override
    public void onDestroy() {
        if (current == this) current = null;
        super.onDestroy();
    }

    static void refreshFlags() {
        KioskKeyService s = current;
        if (s != null) s.applyFlags();
    }

    private void applyFlags() {
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info == null) return;
            boolean armed = Store.get(this).secureBool("kioskArmed");
            if (armed) info.flags |= AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
            else info.flags &= ~AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
            info.eventTypes |= AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED;
            setServiceInfo(info);
        } catch (Exception ignored) {
        }
    }

    @Override
    protected boolean onKeyEvent(KeyEvent e) {
        if (e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP && e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
            Store st = Store.get(this);
            if (st.secureBool("kioskArmed")) {
                long now = SystemClock.uptimeMillis();
                if (now - first > 3000) {
                    first = now;
                    count = 0;
                }
                count++;
                int need = Math.max(3, Math.min(10, st.num("kiosk", "presses", 5)));
                if (count >= need) {
                    count = 0;
                    first = 0;
                    AuraService.requestUnlock(this);
                }
            }
        }
        return false;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent ev) {
        if (ev == null || ev.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        CharSequence p = ev.getPackageName();
        CharSequence c = ev.getClassName();
        if (p == null || c == null) return;
        try {
            getPackageManager().getActivityInfo(new ComponentName(p.toString(), c.toString()), 0);
            AuraService.reportFromAccessibility(p.toString());
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onInterrupt() {
    }
}
