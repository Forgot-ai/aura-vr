package com.what246.aura;

import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.Closeable;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class AuraService extends Service implements Store.Listener, AdbManager.Listener {
    interface EventSink {
        void onEvent(String name, JSONObject data);
    }

    static final String ACTION_BOOT = "com.what246.aura.BOOT";
    static final String CHANNEL = "aura";
    private static final Pattern LOGCAT_PKG = Pattern.compile("_resumed_activity[^\\[]*\\[\\d+,([A-Za-z0-9_.]+)/");
    private static final CopyOnWriteArrayList<EventSink> sinks = new CopyOnWriteArrayList<>();

    static volatile AuraService instance;
    static volatile String foreground = "";
    static volatile long unlockAllowedUntil;
    static volatile String overridePkg = "";
    static volatile String lastApp = "";
    static volatile boolean proxForced;
    static volatile long proxSince;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService actions = Executors.newSingleThreadExecutor();
    private volatile boolean running;
    private Thread monitor;
    private Store store;
    private AdbManager adb;
    private Quest quest;
    private WebServer server;
    private String serverConfig = "";
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private volatile Closeable logcat;
    private long lastQuery;
    private long lastResumeTs;
    private String activeProfilePkg = "";
    private final Set<String> appliedKeys = new HashSet<>();
    private long lastKioskLaunch;
    private long nextReconnect;
    private int reconnectDelay = 5000;
    private String notifText = "";
    private final AtomicBoolean kioskPending = new AtomicBoolean();
    private long lastTick;
    private long lastSample;
    private String homeCache = "";
    private long homeCacheAt;
    private Stats stats;
    private long accessOffSince;
    private long lastGuard;

    void exec(Runnable r) {
        try {
            actions.execute(() -> {
                try {
                    r.run();
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }

    static void notice(String message) {
        try {
            JSONObject ev = new JSONObject();
            ev.put("message", message);
            emit("notice", ev);
        } catch (Exception ignored) {
        }
    }

    static void addSink(EventSink s) {
        if (!sinks.contains(s)) sinks.add(s);
    }

    static void removeSink(EventSink s) {
        sinks.remove(s);
    }

    static void emit(String name, JSONObject data) {
        for (EventSink s : sinks) {
            try {
                s.onEvent(name, data == null ? new JSONObject() : data);
            } catch (Exception ignored) {
            }
        }
    }

    static void start(Context c) {
        Intent i = new Intent(c, AuraService.class);
        c.startForegroundService(i);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        store = Store.get(this);
        adb = AdbManager.get(this);
        quest = Quest.get(this);
        stats = Stats.get(getFilesDir());
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Aura background engine", NotificationManager.IMPORTANCE_LOW));
        startForeground(1, buildNotification("Starting"));
        store.addListener(this);
        adb.addListener(this);
        running = true;
        monitor = new Thread(this::monitorLoop, "aura-monitor");
        monitor.setDaemon(true);
        monitor.start();
        adb.connectAsync();
        exec(this::configureServer);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_BOOT.equals(intent.getAction())) {
            Thread t = new Thread(() -> {
                try {
                    onBoot();
                } catch (Throwable ignored) {
                }
            }, "aura-boot");
            t.setDaemon(true);
            t.start();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        instance = null;
        store.removeListener(this);
        adb.removeListener(this);
        stopLogcat();
        if (stats != null) stats.saveNow();
        if (server != null) server.stop();
        releaseLocks();
        actions.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_manage)
                .setContentTitle("Aura")
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(pi)
                .build();
    }

    private void refreshNotification() {
        StringBuilder sb = new StringBuilder();
        sb.append(adb.isConnected() ? "ADB connected" : "ADB offline");
        JSONObject s = store.obj("settings");
        if (s.optBoolean("engine", true)) sb.append(" · profiles on");
        if (store.secureBool("kioskArmed")) sb.append(" · kiosk");
        if (server != null && server.isRunning()) sb.append(" · sharing :").append(server.port());
        String t = sb.toString();
        if (t.equals(notifText)) return;
        notifText = t;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(1, buildNotification(t));
    }

    @Override
    public void onChanged(List<String> sections) {
        if (sections.contains("server")) exec(this::configureServer);
        if (sections.contains("settings")) exec(this::stopLogcat);
        if (sections.contains("secure")) main.post(KioskKeyService::refreshFlags);
        main.post(this::refreshNotification);
    }

    @Override
    public void onAdbState() {
        if (adb.isConnected()) {
            reconnectDelay = 5000;
            exec(() -> {
                JSONObject p = quest.permissions();
                if (!p.optBoolean("secureSettings") || !p.optBoolean("usage") || !p.optBoolean("battery")) {
                    try {
                        quest.autoGrant();
                    } catch (Exception ignored) {
                    }
                }
            });
        }
        emit("adb", adb.status());
        main.post(this::refreshNotification);
    }

    private void onBoot() {
        try {
            JSONObject k = store.obj("kiosk");
            proxForced = false;
            if (k.optBoolean("failOpen", true) && store.secureBool("kioskArmed")) store.setSecure("kioskArmed", false);
        } catch (Exception ignored) {
        }
        long bootAt = System.currentTimeMillis();
        long previousBoot = store.secureLong("lastBootAt");
        boolean quickRestart = previousBoot > 0 && bootAt - previousBoot < 10 * 60000L;
        try {
            store.setSecure("lastBootAt", bootAt);
        } catch (Exception ignored) {
        }
        for (int i = 0; i < 30 && !adb.isConnected(); i++) {
            try {
                adb.connectBlocking();
            } catch (Exception e) {
                sleep(2000);
            }
        }
        JSONObject settings = store.obj("settings");
        if (settings.optBoolean("applyGlobalOnBoot")) {
            if (quickRestart) {
                notice("The headset restarted twice within 10 minutes, so Aura did not re-apply your display settings this time.");
            } else {
                sleep(45000);
                if (adb.isConnected()) {
                    try {
                        JSONObject props = store.obj("global").optJSONObject("props");
                        if (props != null && props.length() > 0) quest.setProps(props);
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        JSONObject st = store.obj("startup");
        String pkg = st.optString("pkg");
        if (st.optBoolean("on") && !pkg.isEmpty()) {
            sleep(Math.max(0, st.optInt("delay", 8)) * 1000L);
            try {
                quest.launch(pkg);
            } catch (Exception ignored) {
            }
        }
    }

    private void monitorLoop() {
        while (running) {
            try {
                String detect = store.str("settings", "detect", "usage");
                if (detect.equals("usage")) {
                    stopLogcat();
                    String p = pollUsage();
                    if (p != null) report(p);
                } else if (detect.equals("logcat")) {
                    if (logcat == null && adb.isConnected()) startLogcat();
                } else {
                    stopLogcat();
                }
                long now = System.currentTimeMillis();
                if (!adb.isConnected() && now > nextReconnect && adb.shouldAutoConnect()) {
                    nextReconnect = now + reconnectDelay;
                    reconnectDelay = Math.min(reconnectDelay * 2, 60000);
                    adb.connectAsync();
                }
                if (store.secureBool("kioskArmed")) {
                    String f = foreground;
                    if (!f.isEmpty() && kioskPending.compareAndSet(false, true)) {
                        exec(() -> {
                            try {
                                enforceKiosk(f);
                            } finally {
                                kioskPending.set(false);
                            }
                        });
                    }
                }
                tickStats(now);
                if (now - lastGuard >= 5000) {
                    lastGuard = now;
                    safetyChecks(now);
                }
                sleep(interactive() ? Math.max(200, Math.min(3000, store.num("settings", "pollMs", 500))) : 3000);
            } catch (Throwable e) {
                sleep(1000);
            }
        }
    }

    private void tickStats(long now) {
        try {
            long dt = lastTick == 0 ? 0 : now - lastTick;
            lastTick = now;
            if (dt > 0 && dt <= 5000) {
                String t = playTarget(foreground, now);
                if (t != null && interactive()) stats.addPlay(t, dt, now);
            }
            if (now - lastSample >= Stats.SAMPLE_MS || now < lastSample) {
                lastSample = now;
                float[] b = quest.battery();
                if (b != null) stats.sample(now, b[0], b[1], b[2] > 0);
            }
            stats.maybeSave(now);
        } catch (Exception ignored) {
        }
    }

    private void safetyChecks(long now) {
        if (store.secureBool("kioskArmed")) {
            String kp = store.str("kiosk", "pkg", "");
            boolean access = quest.accessibilityEnabled();
            if (access) accessOffSince = 0;
            else if (accessOffSince == 0) accessOffSince = now;
            String why = null;
            if (kp.isEmpty() || !quest.installed(kp)) why = "Kiosk Mode turned itself off because its app is no longer installed.";
            else if (accessOffSince > 0 && now - accessOffSince > 10000) why = "Kiosk Mode turned itself off because the volume-button unlock was switched off, so you can't get locked out.";
            if (why != null) {
                try {
                    store.setSecure("kioskArmed", false);
                } catch (Exception ignored) {
                }
                accessOffSince = 0;
                notice(why);
            }
        } else {
            accessOffSince = 0;
        }
        if (proxForced) {
            float[] b = quest.battery();
            boolean low = b != null && b[0] < 15 && b[2] == 0;
            if ((proxSince > 0 && now - proxSince > 60 * 60000L) || low) {
                try {
                    if (adb.isConnected()) quest.proximity(false);
                    proxForced = false;
                    notice(low ? "Keep screen on turned off by itself because the battery is low." : "Keep screen on turned off by itself after an hour to save battery.");
                } catch (Exception ignored) {
                }
            }
        }
    }

    private boolean interactive() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        return pm == null || pm.isInteractive();
    }

    private String home() {
        long now = System.currentTimeMillis();
        if (now - homeCacheAt > 60000) {
            homeCacheAt = now;
            try {
                homeCache = quest.homePackage();
            } catch (Exception ignored) {
            }
        }
        return homeCache;
    }

    private String bgGame = "";
    private boolean bgOpen = false;
    private long bgChecked = 0;

    private String playTarget(String f, long now) {
        if (f.isEmpty()) return null;
        if (countsAsPlay(f)) return f;
        String g = lastApp;
        if (g.isEmpty() || !(f.equals(getPackageName()) || systemScreen(f))) return null;
        if (!g.equals(bgGame) || now - bgChecked >= 5000 || now < bgChecked) {
            bgGame = g;
            bgChecked = now;
            bgOpen = stillOpen(g);
        }
        return bgOpen ? g : null;
    }

    private boolean systemScreen(String pkg) {
        String p = pkg.toLowerCase(Locale.US);
        return pkg.equals(home()) || p.startsWith("com.oculus.") || p.startsWith("com.meta.") || p.equals("com.android.systemui");
    }

    private boolean stillOpen(String pkg) {
        try {
            if (!adb.isConnected()) return false;
            return adb.out("dumpsys activity activities | grep -m1 -F " + AdbManager.q(" " + pkg + "/") + " >/dev/null && echo open || echo closed").trim().equals("open");
        } catch (Exception e) {
            return false;
        }
    }

    private boolean countsAsPlay(String pkg) {
        String p = pkg.toLowerCase(Locale.US);
        if (pkg.equals(getPackageName()) || pkg.equals(home())) return false;
        if (p.startsWith("com.oculus.") || p.startsWith("com.android.") || p.startsWith("com.meta.") || p.equals("android")) return false;
        return !kioskExempt(pkg);
    }

    private String pollUsage() {
        UsageStatsManager usm = (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
        if (usm == null) return null;
        long now = System.currentTimeMillis();
        long from = lastQuery == 0 ? now - 60000 : lastQuery - 2000;
        lastQuery = now;
        UsageEvents events = usm.queryEvents(from, now + 1000);
        if (events == null) return null;
        UsageEvents.Event e = new UsageEvents.Event();
        String latest = null;
        long latestTs = lastResumeTs;
        while (events.hasNextEvent()) {
            events.getNextEvent(e);
            if (e.getEventType() == UsageEvents.Event.ACTIVITY_RESUMED && e.getTimeStamp() >= latestTs) {
                latestTs = e.getTimeStamp();
                latest = e.getPackageName();
            }
        }
        if (latest != null) lastResumeTs = latestTs;
        return latest;
    }

    private synchronized void startLogcat() {
        if (logcat != null) return;
        final StringBuilder buf = new StringBuilder();
        try {
            logcat = adb.stream("logcat -b events -v brief -T 1 wm_set_resumed_activity:I am_set_resumed_activity:I '*:S'", new AdbConnection.ChunkListener() {
                @Override
                public void onChunk(String text) {
                    buf.append(text);
                    int nl;
                    while ((nl = buf.indexOf("\n")) >= 0) {
                        String line = buf.substring(0, nl);
                        buf.delete(0, nl + 1);
                        Matcher m = LOGCAT_PKG.matcher(line);
                        if (m.find()) report(m.group(1));
                    }
                }

                @Override
                public void onEnd(int exitCode) {
                    logcat = null;
                }
            });
        } catch (Exception e) {
            logcat = null;
        }
    }

    private synchronized void stopLogcat() {
        Closeable c = logcat;
        logcat = null;
        if (c != null) {
            try {
                c.close();
            } catch (Exception ignored) {
            }
        }
    }

    static void reportFromAccessibility(String pkg) {
        AuraService s = instance;
        if (s == null) return;
        if (!"access".equals(s.store.obj("settings").optString("detect"))) return;
        s.report(pkg);
    }

    void report(final String pkg) {
        if (pkg == null || pkg.isEmpty() || pkg.equals(foreground)) return;
        exec(() -> onForeground(pkg));
    }

    private void onForeground(String pkg) {
        String previous = foreground;
        foreground = pkg;
        try {
            JSONObject ev = new JSONObject();
            ev.put("pkg", pkg);
            ev.put("label", quest.label(pkg));
            emit("foreground", ev);
        } catch (Exception ignored) {
        }
        if (countsAsPlay(pkg)) lastApp = pkg;
        if (pkg.equals(getPackageName())) return;
        if (store.secureBool("kioskArmed")) {
            if (enforceKiosk(pkg)) return;
        }
        if (enforceLists(pkg)) return;
        if (applyRedirect(pkg)) return;
        applyProfiles(pkg, previous);
    }

    private boolean kioskExempt(String pkg) {
        String p = pkg.toLowerCase(Locale.US);
        return p.equals("com.android.systemui") || p.contains("guardian") || p.contains("boundary") || p.contains("inputmethod")
                || p.contains("keyboard") || p.contains("permissioncontroller") || p.contains("packageinstaller");
    }

    private boolean enforceKiosk(String pkg) {
        if (!store.secureBool("kioskArmed")) return false;
        String kioskPkg = store.str("kiosk", "pkg", "");
        if (kioskPkg.isEmpty() || pkg.equals(kioskPkg)) return false;
        if (pkg.equals(getPackageName()) && System.currentTimeMillis() < unlockAllowedUntil) return false;
        if (kioskExempt(pkg)) return false;
        if (!pkg.equals(home()) && !pkg.equals(getPackageName()) && !quest.userFacing(pkg)) return false;
        if (!quest.installed(kioskPkg)) return false;
        long now = System.currentTimeMillis();
        if (now - lastKioskLaunch < 1500) return true;
        lastKioskLaunch = now;
        try {
            quest.launch(kioskPkg);
        } catch (Exception ignored) {
        }
        return true;
    }

    private boolean isEssential(String pkg) {
        String p = pkg.toLowerCase(Locale.US);
        return pkg.equals(getPackageName()) || p.equals("com.android.systemui") || p.equals("com.oculus.vrshell") || p.equals("com.oculus.shellenv")
                || p.equals("com.oculus.systemux") || p.equals("android") || pkg.equals(home()) || kioskExempt(pkg);
    }

    private boolean enforceLists(String pkg) {
        JSONObject l = store.obj("lists");
        String mode = l.optString("mode", "off");
        if (mode.equals("off") || isEssential(pkg) || quest.isCritical(pkg) || !quest.userFacing(pkg)) return false;
        boolean blocked;
        if (mode.equals("white")) blocked = !contains(l.optJSONArray("white"), pkg);
        else if (mode.equals("black")) blocked = contains(l.optJSONArray("black"), pkg);
        else return false;
        if (!blocked) return false;
        final String label = quest.label(pkg);
        try {
            if (l.optString("method", "stop").equals("home")) {
                quest.goHome();
                sleep(400);
            }
            if (adb.isConnected()) {
                quest.forceStop(pkg);
            } else {
                quest.goHome();
                ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
                if (am != null) am.killBackgroundProcesses(pkg);
            }
        } catch (Exception ignored) {
        }
        main.post(() -> Toast.makeText(this, label + " is blocked", Toast.LENGTH_SHORT).show());
        try {
            JSONObject ev = new JSONObject();
            ev.put("pkg", pkg);
            ev.put("label", label);
            emit("blocked", ev);
        } catch (Exception ignored) {
        }
        return true;
    }

    private boolean applyRedirect(String pkg) {
        JSONArray rules = store.arr("redirects");
        for (int i = 0; i < rules.length(); i++) {
            JSONObject r = rules.optJSONObject(i);
            if (r == null || !r.optBoolean("on", true)) continue;
            if (!pkg.equals(r.optString("from"))) continue;
            String to = r.optString("to");
            if (to.isEmpty() || quest.isProtected(pkg) || isEssential(pkg)) continue;
            try {
                if (adb.isConnected()) quest.forceStop(pkg);
                quest.launch(to);
            } catch (Exception ignored) {
            }
            return true;
        }
        return false;
    }

    private void applyProfiles(String pkg, String previous) {
        JSONObject settings = store.obj("settings");
        if (!settings.optBoolean("engine", true)) return;
        if (!adb.isConnected()) return;
        if (pkg.equals(overridePkg)) {
            activeProfilePkg = pkg;
            return;
        }
        if (!overridePkg.isEmpty() && !isTransient(pkg)) overridePkg = "";
        JSONObject profile = defaultProfileFor(pkg);
        if (profile != null) {
            JSONObject props = profile.optJSONObject("props");
            if (props == null) props = new JSONObject();
            try {
                JSONObject merged = new JSONObject();
                for (String k : appliedKeys) merged.put(k, "");
                JSONObject base = store.obj("global").optJSONObject("props");
                if (base != null) {
                    Iterator<String> bi = base.keys();
                    while (bi.hasNext()) {
                        String k = bi.next();
                        if (appliedKeys.contains(k)) merged.put(k, base.optString(k));
                    }
                }
                Iterator<String> it = props.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    merged.put(k, props.optString(k));
                }
                JSONObject res = quest.setProps(merged);
                appliedKeys.clear();
                Iterator<String> it2 = props.keys();
                while (it2.hasNext()) appliedKeys.add(it2.next());
                activeProfilePkg = pkg;
                JSONObject ev = new JSONObject();
                ev.put("pkg", pkg);
                ev.put("label", quest.label(pkg));
                ev.put("profile", profile.optString("name"));
                ev.put("failed", res.optJSONArray("failed"));
                emit("profileApplied", ev);
            } catch (Exception ignored) {
            }
            return;
        }
        if (settings.optBoolean("revert", true) && !activeProfilePkg.isEmpty() && !isTransient(pkg)) {
            revertToBaseline();
        }
    }

    private boolean isTransient(String pkg) {
        String p = pkg.toLowerCase(Locale.US);
        return p.equals("com.android.systemui") || p.contains("inputmethod") || p.contains("keyboard") || p.contains("guardian") || p.contains("boundary");
    }

    private void revertToBaseline() {
        try {
            JSONObject merged = new JSONObject();
            for (String k : appliedKeys) merged.put(k, "");
            JSONObject base = store.obj("global").optJSONObject("props");
            if (base != null) {
                Iterator<String> bi = base.keys();
                while (bi.hasNext()) {
                    String k = bi.next();
                    if (appliedKeys.contains(k)) merged.put(k, base.optString(k));
                }
            }
            if (merged.length() > 0) quest.setProps(merged);
            appliedKeys.clear();
            String was = activeProfilePkg;
            activeProfilePkg = "";
            JSONObject ev = new JSONObject();
            ev.put("pkg", was);
            emit("profileReverted", ev);
        } catch (Exception ignored) {
        }
    }

    private JSONObject defaultProfileFor(String pkg) {
        String id = store.obj("defaults").optString(pkg, "");
        if (id.isEmpty()) return null;
        JSONArray profiles = store.arr("profiles");
        for (int i = 0; i < profiles.length(); i++) {
            JSONObject p = profiles.optJSONObject(i);
            if (p != null && id.equals(p.optString("id"))) return p;
        }
        return null;
    }

    static void markRunOverride(String pkg, Set<String> keys) {
        overridePkg = pkg;
        AuraService s = instance;
        if (s != null) {
            s.exec(() -> {
                s.appliedKeys.clear();
                s.appliedKeys.addAll(keys);
                s.activeProfilePkg = pkg;
            });
        }
    }

    static void requestUnlock(Context c) {
        unlockAllowedUntil = System.currentTimeMillis() + 90000;
        Intent i = new Intent(c, MainActivity.class);
        i.putExtra("unlock", true);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        c.startActivity(i);
    }

    private static boolean contains(JSONArray a, String v) {
        if (a == null) return false;
        for (int i = 0; i < a.length(); i++) if (v.equals(a.optString(i))) return true;
        return false;
    }

    private void configureServer() {
        JSONObject cfg = store.obj("server");
        String sig = cfg.toString();
        boolean on = cfg.optBoolean("on");
        if (!on) {
            if (server != null) server.stop();
            server = null;
            serverConfig = "";
            releaseLocks();
        } else if (server == null || !sig.equals(serverConfig) || !server.isRunning()) {
            if (server != null) server.stop();
            server = new WebServer(this, cfg);
            try {
                server.start();
                serverConfig = sig;
            } catch (Exception e) {
                server = null;
                serverConfig = "";
                try {
                    JSONObject ev = new JSONObject();
                    ev.put("message", "File sharing could not start: " + e.getMessage());
                    emit("error", ev);
                } catch (Exception ignored) {
                }
            }
            if (cfg.optBoolean("keepAwake", true)) acquireLocks();
            else releaseLocks();
        }
        emit("server", serverStatus());
        main.post(this::refreshNotification);
    }

    JSONObject serverStatus() {
        JSONObject o = new JSONObject();
        try {
            boolean up = server != null && server.isRunning();
            o.put("running", up);
            if (up) {
                String ip = Quest.wifiIp();
                o.put("url", "http://" + ip + ":" + server.port() + "/");
                o.put("uploadUrl", "http://" + ip + ":" + server.port() + "/upload");
            }
        } catch (Exception ignored) {
        }
        return o;
    }

    private void acquireLocks() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "aura:server");
                wakeLock.acquire();
            }
            if (wifiLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "aura:server");
                wifiLock.acquire();
            }
        } catch (Exception ignored) {
        }
    }

    private void releaseLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) {
        }
        wakeLock = null;
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignored) {
        }
        wifiLock = null;
    }

    JSONObject engineStatus() {
        JSONObject o = new JSONObject();
        try {
            o.put("foreground", foreground);
            o.put("foregroundLabel", foreground.isEmpty() ? "" : quest.label(foreground));
            o.put("activeProfilePkg", activeProfilePkg);
            o.put("override", overridePkg);
            String la = lastApp;
            o.put("lastApp", la);
            o.put("lastAppLabel", la.isEmpty() ? "" : quest.label(la));
            o.put("logcat", logcat != null);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
