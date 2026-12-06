package com.what246.aura;

import android.Manifest;
import android.app.AppOpsManager;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.PowerManager;
import android.os.Process;
import android.os.StatFs;
import android.provider.Settings;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class Quest {
    interface Progress {
        void update(String stage, double fraction);
    }

    static final String SD = "/storage/emulated/0";
    static final String BACKUP_ROOT = SD + "/Aura/Backups";
    static final String LEGACY_BACKUP_ROOT = SD + "/MCP/Backups";
    static final String OVR_PKG = "com.oculus.ovrmonitormetricsservice";
    private static final Pattern PROP_LINE = Pattern.compile("^\\[([^\\]]+)\\]: \\[(.*)\\]$");
    private static final Pattern PROP_KEY = Pattern.compile("^[A-Za-z0-9_.\\-]+$");

    private static Quest instance;
    final Context app;
    final AdbManager adb;
    final Store store;
    private final Map<String, String> iconCache = Collections.synchronizedMap(new HashMap<>());

    static synchronized Quest get(Context c) {
        if (instance == null) instance = new Quest(c.getApplicationContext());
        return instance;
    }

    private Quest(Context app) {
        this.app = app;
        this.adb = AdbManager.get(app);
        this.store = Store.get(app);
    }

    static JSONObject headsetDefaults(String product) {
        JSONObject o = new JSONObject();
        try {
            String p = product == null ? "" : product.toLowerCase(Locale.US);
            int w = 1440, h = 1584;
            int[] rates = {72, 80, 90, 120};
            String name = "Meta Quest";
            if (p.contains("monterey")) {
                w = 1216;
                h = 1344;
                rates = new int[]{60, 72};
                name = "Quest 1";
            } else if (p.contains("hollywood")) {
                rates = new int[]{60, 72, 80, 90, 120};
                name = "Quest 2";
            } else if (p.contains("seacliff")) {
                rates = new int[]{72, 80, 90};
                name = "Quest Pro";
            } else if (p.contains("eureka")) {
                w = 1680;
                h = 1760;
                name = "Quest 3";
            } else if (p.contains("panther")) {
                w = 1680;
                h = 1760;
                name = "Quest 3S";
            }
            o.put("name", name);
            o.put("width", w);
            o.put("height", h);
            JSONArray r = new JSONArray();
            for (int v : rates) r.put(v);
            o.put("rates", r);
            o.put("extendedRates", p.contains("eureka"));
        } catch (Exception ignored) {
        }
        return o;
    }

    JSONObject deviceInfo() {
        JSONObject o = new JSONObject();
        try {
            o.put("model", Build.MODEL);
            o.put("product", Build.PRODUCT);
            o.put("device", Build.DEVICE);
            o.put("android", Build.VERSION.RELEASE);
            o.put("sdk", Build.VERSION.SDK_INT);
            o.put("build", Build.DISPLAY);
            o.put("headset", headsetDefaults(Build.PRODUCT + " " + Build.DEVICE));
            Intent b = app.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (b != null) {
                int level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                int status = b.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                o.put("battery", scale > 0 ? Math.round(level * 100f / scale) : level);
                o.put("charging", status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL);
                o.put("temp", b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0);
            }
            StatFs fs = new StatFs(Environment.getExternalStorageDirectory().getPath());
            o.put("storageFree", fs.getAvailableBytes());
            o.put("storageTotal", fs.getTotalBytes());
            o.put("ip", wifiIp());
            WifiManager wm = (WifiManager) app.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                WifiInfo wi = wm.getConnectionInfo();
                if (wi != null) {
                    o.put("rssi", wi.getRssi());
                    o.put("signal", WifiManager.calculateSignalLevel(wi.getRssi(), 5));
                    String ssid = wi.getSSID();
                    if (ssid != null && !ssid.contains("unknown ssid")) o.put("ssid", ssid.replace("\"", ""));
                }
            }
        } catch (Exception ignored) {
        }
        return o;
    }

    String wifiSsidViaShell() {
        try {
            String s = adb.sh("cmd -w wifi status 2>/dev/null", 8000).output;
            Matcher m = Pattern.compile("connected to \"([^\"]*)\"").matcher(s);
            if (m.find()) return m.group(1);
        } catch (Exception ignored) {
        }
        return "";
    }

    static String wifiIp() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    String h = a.getHostAddress();
                    if (h != null && h.indexOf(':') < 0 && ni.getName().startsWith("wlan")) return h;
                }
            }
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    String h = a.getHostAddress();
                    if (h != null && h.indexOf(':') < 0) return h;
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    JSONObject readProps(JSONArray keys) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < keys.length(); i++) {
            String k = keys.getString(i);
            if (!PROP_KEY.matcher(k).matches()) continue;
            sb.append("echo \"").append(k).append("=$(getprop ").append(k).append(")\";");
        }
        JSONObject o = new JSONObject();
        if (sb.length() == 0) return o;
        for (String line : adb.out(sb.toString()).split("\n")) {
            int eq = line.indexOf('=');
            if (eq > 0) o.put(line.substring(0, eq), line.substring(eq + 1).trim());
        }
        return o;
    }

    JSONObject tweakedProps() throws Exception {
        JSONObject o = new JSONObject();
        for (String line : adb.out("getprop").split("\n")) {
            Matcher m = PROP_LINE.matcher(line.trim());
            if (!m.matches()) continue;
            String k = m.group(1);
            String lk = k.toLowerCase(Locale.US);
            if (lk.startsWith("debug.oculus.") || lk.startsWith("debug.meta.")) {
                if (m.group(2).length() > 0) o.put(k, m.group(2));
            }
        }
        return o;
    }

    static final String[][] LIMITS = {
            {"debug.oculus.textureWidth", "256", "4096", "Resolution width"},
            {"debug.oculus.textureHeight", "256", "4096", "Resolution height"},
            {"debug.oculus.refreshRate", "60", "144", "Refresh rate"},
            {"debug.oculus.cpuLevel", "0", "5", "CPU level"},
            {"debug.oculus.gpuLevel", "0", "5", "GPU level"},
            {"debug.oculus.foveation.level", "0", "4", "Edge detail level"},
            {"debug.oculus.foveation.dynamic", "0", "1", "Dynamic edge detail"},
            {"debug.oculus.adaclocks.force", "0", "1", "Adaptive clocks"},
            {"debug.oculus.swapInterval", "1", "4", "Frame rate divider"},
            {"debug.oculus.capture.width", "256", "4096", "Recording width"},
            {"debug.oculus.capture.height", "256", "4096", "Recording height"},
            {"debug.oculus.capture.bitrate", "1000000", "150000000", "Recording quality"},
            {"debug.oculus.capture.fps", "1", "144", "Recording frame rate"},
            {"debug.oculus.fullRateCapture", "0", "1", "Full-rate capture"},
            {"debug.oculus.screenCaptureEye", "0", "2", "Recording eye"},
            {"debug.oculus.eyeFovUp", "10", "90", "Crop up"},
            {"debug.oculus.eyeFovDown", "10", "90", "Crop down"},
            {"debug.oculus.eyeFovInward", "10", "90", "Crop inward"},
            {"debug.oculus.eyeFovOutward", "10", "90", "Crop outward"},
            {"debug.oculus.enableVideoCapture", "0", "1", "Recording switch"}
    };

    static void checkSafe(String k, String v) throws IOException {
        if (v == null || v.isEmpty()) return;
        for (String[] l : LIMITS) {
            if (!l[0].equals(k)) continue;
            long n;
            try {
                n = Long.parseLong(v.trim());
            } catch (NumberFormatException e) {
                throw new IOException(l[3] + " must be a whole number");
            }
            if (n < Long.parseLong(l[1]) || n > Long.parseLong(l[2])) throw new IOException(l[3] + " " + v + " is outside the safe range " + l[1] + "–" + l[2]);
            return;
        }
    }

    JSONObject setProps(JSONObject props) throws Exception {
        StringBuilder sb = new StringBuilder();
        List<String> keys = new ArrayList<>();
        Iterator<String> it = props.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (!PROP_KEY.matcher(k).matches()) throw new IOException("Invalid property name " + k);
            String v = props.optString(k, "");
            checkSafe(k, v);
            keys.add(k);
            sb.append("setprop ").append(k).append(' ').append(AdbManager.q(v)).append(";");
        }
        JSONObject result = new JSONObject();
        JSONArray failed = new JSONArray();
        if (keys.isEmpty()) {
            result.put("failed", failed);
            return result;
        }
        adb.sh(sb.toString(), 20000);
        JSONArray ka = new JSONArray();
        for (String k : keys) ka.put(k);
        JSONObject back = readProps(ka);
        for (String k : keys) {
            String want = props.optString(k, "");
            String got = back.optString(k, "");
            if (!want.equals(got)) {
                JSONObject f = new JSONObject();
                f.put("key", k);
                f.put("wanted", want);
                f.put("got", got);
                failed.put(f);
            }
        }
        result.put("failed", failed);
        result.put("applied", keys.size() - failed.length());
        return result;
    }

    JSONObject clearProps(JSONArray keys) throws Exception {
        JSONObject p = new JSONObject();
        for (int i = 0; i < keys.length(); i++) p.put(keys.getString(i), "");
        return setProps(p);
    }

    JSONObject clearAllTweaks() throws Exception {
        JSONObject current = tweakedProps();
        JSONObject p = new JSONObject();
        for (String[] l : LIMITS) if (current.has(l[0]) && !l[0].equals("debug.oculus.enableVideoCapture")) p.put(l[0], "");
        JSONObject r = setProps(p);
        r.put("cleared", p.length());
        return r;
    }

    JSONArray apps(boolean includeSystem) {
        PackageManager pm = app.getPackageManager();
        JSONArray out = new JSONArray();
        List<ApplicationInfo> list = pm.getInstalledApplications(PackageManager.GET_META_DATA);
        for (ApplicationInfo ai : list) {
            boolean system = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0 && (ai.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0;
            if (system && !includeSystem) continue;
            try {
                JSONObject o = new JSONObject();
                o.put("pkg", ai.packageName);
                o.put("label", String.valueOf(pm.getApplicationLabel(ai)));
                o.put("system", system);
                o.put("protected", isProtected(ai));
                o.put("enabled", ai.enabled);
                o.put("launchable", launchIntent(ai.packageName) != null);
                o.put("vr", isVrApp(ai));
                try {
                    PackageInfo pi = pm.getPackageInfo(ai.packageName, 0);
                    o.put("version", pi.versionName == null ? "" : pi.versionName);
                    o.put("installed", pi.firstInstallTime);
                } catch (Exception ignored) {
                }
                o.put("size", new File(ai.sourceDir).length());
                out.put(o);
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    boolean isProtected(ApplicationInfo ai) {
        return (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0 || ai.packageName.equals(app.getPackageName()) || isCritical(ai.packageName);
    }

    boolean isProtected(String pkg) {
        try {
            return isProtected(app.getPackageManager().getApplicationInfo(pkg, 0));
        } catch (Exception e) {
            return isCritical(pkg);
        }
    }

    boolean isCritical(String pkg) {
        String p = pkg.toLowerCase(Locale.US);
        return p.equals("android") || p.equals("com.android.systemui") || p.equals("com.oculus.systemux") || p.equals("com.oculus.shellenv")
                || p.equals("com.oculus.vrshell") || p.startsWith("com.oculus.os.") || p.contains("lockscreen") || p.contains("guardian")
                || p.contains("boundary") || p.contains("inputmethod") || p.contains("keyboard") || p.contains("permissioncontroller")
                || p.contains("packageinstaller") || pkg.equals(app.getPackageName()) || pkg.equals(homePackage());
    }

    private final Map<String, Boolean> launchableCache = Collections.synchronizedMap(new HashMap<>());
    private long launchableCacheAt;

    boolean userFacing(String pkg) {
        long now = System.currentTimeMillis();
        if (now - launchableCacheAt > 600000) {
            launchableCache.clear();
            launchableCacheAt = now;
        }
        Boolean b = launchableCache.get(pkg);
        if (b == null) {
            try {
                b = launchIntent(pkg) != null;
            } catch (Exception e) {
                b = false;
            }
            launchableCache.put(pkg, b);
        }
        return b;
    }

    private void refuseProtected(String pkg, String what) throws IOException {
        if (isProtected(pkg)) throw new IOException(label(pkg) + " is part of the headset's system. Aura won't " + what + " it, so your Quest keeps working.");
    }

    private static boolean isVrApp(ApplicationInfo ai) {
        if (ai.metaData == null) return false;
        String v = ai.metaData.getString("com.samsung.android.vr.application.mode");
        return v != null && v.contains("vr");
    }

    String label(String pkg) {
        try {
            PackageManager pm = app.getPackageManager();
            return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)));
        } catch (Exception e) {
            return pkg;
        }
    }

    boolean installed(String pkg) {
        try {
            app.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    String icon(String pkg) {
        String cached = iconCache.get(pkg);
        if (cached != null) return cached;
        try {
            Drawable d = app.getPackageManager().getApplicationIcon(pkg);
            int size = 96;
            Bitmap bmp;
            if (d instanceof BitmapDrawable && ((BitmapDrawable) d).getBitmap() != null) {
                bmp = Bitmap.createScaledBitmap(((BitmapDrawable) d).getBitmap(), size, size, true);
            } else {
                bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(bmp);
                d.setBounds(0, 0, size, size);
                d.draw(c);
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.PNG, 100, bos);
            String url = "data:image/png;base64," + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
            iconCache.put(pkg, url);
            return url;
        } catch (Exception e) {
            return "";
        }
    }

    Intent launchIntent(String pkg) {
        PackageManager pm = app.getPackageManager();
        Intent i = pm.getLaunchIntentForPackage(pkg);
        if (i != null) return i;
        Intent q = new Intent(Intent.ACTION_MAIN);
        q.addCategory("com.oculus.intent.category.VR");
        q.setPackage(pkg);
        List<ResolveInfo> r = pm.queryIntentActivities(q, 0);
        if (r != null && !r.isEmpty()) {
            Intent l = new Intent(Intent.ACTION_MAIN);
            l.addCategory("com.oculus.intent.category.VR");
            l.setComponent(new ComponentName(pkg, r.get(0).activityInfo.name));
            return l;
        }
        return null;
    }

    void launch(String pkg) throws Exception {
        Intent i = launchIntent(pkg);
        if (i == null) throw new IOException(label(pkg) + " has no launchable screen");
        ComponentName cn = i.getComponent();
        if (cn == null) {
            List<ResolveInfo> r = app.getPackageManager().queryIntentActivities(i, 0);
            if (r != null && !r.isEmpty()) cn = new ComponentName(pkg, r.get(0).activityInfo.name);
        }
        if (adb.isConnected() && cn != null) {
            AdbConnection.ShellResult r = adb.sh("am start -n " + AdbManager.q(cn.flattenToString()), 20000);
            if (r.exitCode == 0 && !r.output.contains("Error")) return;
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        app.startActivity(i);
    }

    void forceStop(String pkg) throws Exception {
        pkg(pkg);
        if (isCritical(pkg)) throw new IOException(label(pkg) + " is part of the headset's system. Aura won't close it.");
        adb.out("am force-stop " + AdbManager.q(pkg));
    }

    void goHome() {
        Intent h = new Intent(Intent.ACTION_MAIN);
        h.addCategory(Intent.CATEGORY_HOME);
        h.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            app.startActivity(h);
        } catch (Exception ignored) {
        }
    }

    private volatile String homeCache = "";
    private volatile long homeCacheAt;

    String homePackage() {
        long now = System.currentTimeMillis();
        if (now - homeCacheAt < 60000 && !homeCache.isEmpty()) return homeCache;
        try {
            Intent h = new Intent(Intent.ACTION_MAIN);
            h.addCategory(Intent.CATEGORY_HOME);
            ResolveInfo r = app.getPackageManager().resolveActivity(h, PackageManager.MATCH_DEFAULT_ONLY);
            homeCache = r == null || r.activityInfo == null ? "" : r.activityInfo.packageName;
            homeCacheAt = now;
        } catch (Exception ignored) {
        }
        return homeCache;
    }

    String uninstall(String pkg) throws Exception {
        pkg(pkg);
        refuseProtected(pkg, "uninstall");
        return adb.out("pm uninstall " + AdbManager.q(pkg)).trim();
    }

    String clearData(String pkg) throws Exception {
        pkg(pkg);
        refuseProtected(pkg, "clear");
        return adb.out("pm clear " + AdbManager.q(pkg)).trim();
    }

    String setEnabled(String pkg, boolean on) throws Exception {
        pkg(pkg);
        if (!on) refuseProtected(pkg, "disable");
        return adb.out((on ? "pm enable " : "pm disable-user --user 0 ") + AdbManager.q(pkg)).trim();
    }

    void openAppInfo(String pkg) {
        Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg));
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        app.startActivity(i);
    }

    String installApks(List<String> paths, boolean grantAll, Progress progress) throws Exception {
        if (paths.isEmpty()) throw new IOException("No APK selected");
        String stage = "/data/local/tmp/aura_install";
        adb.out("rm -rf " + stage + "; mkdir -p " + stage);
        try {
            List<String> staged = new ArrayList<>();
            int n = 0;
            for (String p : paths) {
                n++;
                if (progress != null) progress.update("Copying " + new File(p).getName(), 0.1 + 0.4 * n / paths.size());
                String dst = stage + "/" + n + ".apk";
                adb.out("cp " + AdbManager.q(p) + " " + dst);
                staged.add(dst);
            }
            if (progress != null) progress.update("Installing", 0.6);
            String flags = "-r" + (grantAll ? " -g" : "");
            String out;
            if (staged.size() == 1) {
                out = adb.sh("pm install " + flags + " " + staged.get(0), 600000).output.trim();
            } else {
                String created = adb.out("pm install-create " + flags).trim();
                Matcher m = Pattern.compile("\\[(\\d+)\\]").matcher(created);
                if (!m.find()) throw new IOException("Could not start install session: " + created);
                String sid = m.group(1);
                int i = 0;
                for (String s : staged) {
                    i++;
                    String size = adb.out("stat -c %s " + s).trim();
                    String w = adb.sh("pm install-write -S " + size + " " + sid + " split" + i + ".apk " + s, 600000).output;
                    if (!w.contains("Success")) {
                        adb.sh("pm install-abandon " + sid, 20000);
                        throw new IOException("Install failed: " + w.trim());
                    }
                }
                out = adb.sh("pm install-commit " + sid, 600000).output.trim();
            }
            if (!out.contains("Success")) throw new IOException(out.isEmpty() ? "Install failed" : out);
            if (progress != null) progress.update("Installed", 1);
            return out;
        } finally {
            try {
                adb.sh("rm -rf " + stage, 20000);
            } catch (Exception ignored) {
            }
        }
    }

    String download(String url, File dest, Progress progress) throws Exception {
        URL current = new URL(url);
        HttpURLConnection c = (HttpURLConnection) current.openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        int code = c.getResponseCode();
        int hops = 0;
        while ((code == 301 || code == 302 || code == 303 || code == 307 || code == 308) && hops++ < 6) {
            String loc = c.getHeaderField("Location");
            c.disconnect();
            if (loc == null || loc.isEmpty()) throw new IOException("Download failed: the link redirects nowhere");
            current = new URL(current, loc);
            c = (HttpURLConnection) current.openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            code = c.getResponseCode();
        }
        if (code != 200) throw new IOException("Download failed: HTTP " + code);
        long total = c.getContentLengthLong();
        File parent = dest.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) throw new IOException("Cannot create " + parent);
        try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[65536];
            long done = 0;
            int n;
            long lastReport = 0;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                done += n;
                long now = System.currentTimeMillis();
                if (progress != null && now - lastReport > 300) {
                    lastReport = now;
                    progress.update("Downloading", total > 0 ? 0.5 * done / total : 0.25);
                }
            }
        } finally {
            c.disconnect();
        }
        return dest.getAbsolutePath();
    }

    static String pkg(String p) throws IOException {
        if (p == null || !p.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")) throw new IOException("Invalid package name");
        return p;
    }

    JSONObject backup(String pkg, boolean full, Progress progress) throws Exception {
        pkg(pkg);
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        String dir = BACKUP_ROOT + "/" + pkg + "/" + stamp;
        String qd = AdbManager.q(dir);
        String qp = AdbManager.q(pkg);
        adb.out("mkdir -p " + qd);
        JSONArray parts = new JSONArray();
        JSONArray apks = new JSONArray();
        if (full) {
            if (progress != null) progress.update("Copying APK", 0.1);
            String paths = adb.out("pm path " + qp);
            int i = 0;
            for (String line : paths.split("\n")) {
                line = line.trim();
                if (!line.startsWith("package:")) continue;
                String src = line.substring(8);
                String name = new File(src).getName();
                if (i > 0 && name.equals("base.apk")) name = "base" + i + ".apk";
                i++;
                adb.out("cp " + AdbManager.q(src) + " " + AdbManager.q(dir + "/" + name));
                apks.put(name);
            }
            if (apks.length() == 0) throw new IOException(pkg + " is not installed");
            parts.put("apk");
            if (progress != null) progress.update("Copying OBB", 0.45);
            String obb = adb.sh("if [ -d /sdcard/Android/obb/" + pkg + " ]; then mkdir -p " + qd + "/obb && cp -r /sdcard/Android/obb/" + qp + " " + qd + "/obb/ && echo YES; fi", 3600000).output;
            if (obb.contains("YES")) parts.put("obb");
        }
        if (progress != null) progress.update("Copying data", 0.7);
        String data = adb.sh("if [ -d /sdcard/Android/data/" + pkg + " ]; then mkdir -p " + qd + "/data && cp -r /sdcard/Android/data/" + qp + " " + qd + "/data/ && echo YES; fi", 3600000).output;
        if (data.contains("YES")) parts.put("data");
        if (!full && parts.length() == 0) {
            adb.sh("rm -rf " + qd, 20000);
            throw new IOException(label(pkg) + " has no data folder to back up");
        }
        JSONObject manifest = new JSONObject();
        manifest.put("package", pkg);
        manifest.put("label", label(pkg));
        manifest.put("created", stamp);
        manifest.put("type", full ? "full" : "data");
        manifest.put("parts", parts);
        manifest.put("apks", apks);
        try {
            manifest.put("version", app.getPackageManager().getPackageInfo(pkg, 0).versionName);
        } catch (Exception ignored) {
        }
        writeViaShell(dir + "/manifest.json", manifest.toString(2));
        writeViaShell(dir + "/restore.bat", restoreBat(pkg, apks, parts));
        String size = adb.sh("du -sk " + qd + " | cut -f1", 600000).output.trim();
        manifest.put("path", dir);
        manifest.put("sizeKb", parseLong(size));
        if (progress != null) progress.update("Done", 1);
        return manifest;
    }

    private static String restoreBat(String pkg, JSONArray apks, JSONArray parts) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("@echo off\r\n");
        sb.append("cd /d \"%~dp0\"\r\n");
        sb.append("set ADB=adb\r\n");
        sb.append("if exist \"%~dp0adb.exe\" set ADB=\"%~dp0adb.exe\"\r\n");
        sb.append("echo Restoring ").append(pkg).append("\r\n");
        sb.append("%ADB% wait-for-device\r\n");
        if (apks.length() == 1) {
            sb.append("%ADB% install -r \"").append(apks.getString(0)).append("\"\r\n");
        } else if (apks.length() > 1) {
            sb.append("%ADB% install-multiple -r");
            for (int i = 0; i < apks.length(); i++) sb.append(" \"").append(apks.getString(i)).append("\"");
            sb.append("\r\n");
        }
        boolean obb = false, data = false;
        for (int i = 0; i < parts.length(); i++) {
            if ("obb".equals(parts.getString(i))) obb = true;
            if ("data".equals(parts.getString(i))) data = true;
        }
        if (obb) sb.append("%ADB% push \"obb\\").append(pkg).append("\" /sdcard/Android/obb/\r\n");
        if (data) sb.append("%ADB% push \"data\\").append(pkg).append("\" /sdcard/Android/data/\r\n");
        sb.append("echo Done.\r\npause\r\n");
        return sb.toString();
    }

    void writeViaShell(String path, String content) throws Exception {
        String b64 = Base64.encodeToString(content.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        StringBuilder cmd = new StringBuilder("rm -f " + AdbManager.q(path) + ";");
        for (int i = 0; i < b64.length(); i += 60000) {
            cmd.append("echo ").append(b64, i, Math.min(b64.length(), i + 60000)).append(" >> ").append(AdbManager.q(path + ".b64")).append(";");
        }
        cmd.append("base64 -d ").append(AdbManager.q(path + ".b64")).append(" > ").append(AdbManager.q(path)).append(" && rm -f ").append(AdbManager.q(path + ".b64"));
        adb.out(cmd.toString());
    }

    JSONArray listBackups() throws Exception {
        String script = "for d in " + BACKUP_ROOT + "/*/*/ " + LEGACY_BACKUP_ROOT + "/*/; do [ -d \"$d\" ] || continue; "
                + "echo \"@@D|$d|$(du -sk \"$d\" | cut -f1)|$(ls \"$d\" | tr '\\n' ',')\"; "
                + "[ -f \"$d/manifest.json\" ] && { echo \"@@M\"; cat \"$d/manifest.json\"; echo; echo \"@@E\"; }; done; true";
        String out = adb.out(script);
        JSONArray list = new JSONArray();
        JSONObject cur = null;
        StringBuilder man = null;
        for (String line : out.split("\n")) {
            if (line.startsWith("@@D|")) {
                if (cur != null) list.put(cur);
                String[] f = line.substring(4).split("\\|", -1);
                cur = new JSONObject();
                String path = f[0].endsWith("/") ? f[0].substring(0, f[0].length() - 1) : f[0];
                cur.put("path", path);
                cur.put("sizeKb", parseLong(f.length > 1 ? f[1] : "0"));
                JSONArray files = new JSONArray();
                if (f.length > 2) for (String s : f[2].split(",")) if (!s.isEmpty()) files.put(s);
                cur.put("files", files);
                cur.put("legacy", path.startsWith(LEGACY_BACKUP_ROOT));
                boolean hasApk = false, hasObb = false, hasData = false;
                JSONArray apks = new JSONArray();
                for (int i = 0; i < files.length(); i++) {
                    String s = files.getString(i);
                    if (s.toLowerCase(Locale.US).endsWith(".apk")) {
                        hasApk = true;
                        apks.put(s);
                    }
                    if (s.equals("obb")) hasObb = true;
                    if (s.equals("data")) hasData = true;
                }
                cur.put("apks", apks);
                JSONArray parts = new JSONArray();
                if (hasApk) parts.put("apk");
                if (hasObb) parts.put("obb");
                if (hasData) parts.put("data");
                cur.put("parts", parts);
                String[] seg = path.split("/");
                if (path.startsWith(BACKUP_ROOT) && seg.length >= 2) {
                    cur.put("package", seg[seg.length - 2]);
                    cur.put("created", seg[seg.length - 1]);
                } else {
                    cur.put("package", "");
                    cur.put("created", "");
                    cur.put("label", seg[seg.length - 1]);
                }
            } else if (line.equals("@@M")) {
                man = new StringBuilder();
            } else if (line.equals("@@E")) {
                if (cur != null && man != null) {
                    try {
                        JSONObject m = new JSONObject(man.toString());
                        if (m.has("label")) cur.put("label", m.getString("label"));
                        if (m.has("package")) cur.put("package", m.getString("package"));
                        if (m.has("type")) cur.put("type", m.getString("type"));
                        if (m.has("version")) cur.put("version", m.getString("version"));
                    } catch (Exception ignored) {
                    }
                }
                man = null;
            } else if (man != null) {
                man.append(line).append('\n');
            }
        }
        if (cur != null) list.put(cur);
        return list;
    }

    private static void checkBackupPath(String path) throws IOException {
        if (path == null || path.contains("..") || !(path.startsWith(BACKUP_ROOT + "/") || path.startsWith(LEGACY_BACKUP_ROOT + "/"))) {
            throw new IOException("Not a backup folder");
        }
    }

    String restore(String path, String mode, boolean grantAll, Progress progress) throws Exception {
        checkBackupPath(path);
        String qd = AdbManager.q(path);
        StringBuilder report = new StringBuilder();
        boolean wantApk = mode.equals("full") || mode.equals("app");
        boolean wantObb = mode.equals("full") || mode.equals("app");
        boolean wantData = mode.equals("full") || mode.equals("data");
        if (wantApk) {
            String ls = adb.out("ls " + qd).trim();
            List<String> apks = new ArrayList<>();
            for (String f : ls.split("\n")) {
                f = f.trim();
                if (f.toLowerCase(Locale.US).endsWith(".apk")) apks.add(path + "/" + f);
            }
            Collections.sort(apks, (a, b) -> {
                boolean ab = a.endsWith("/base.apk"), bb = b.endsWith("/base.apk");
                if (ab != bb) return ab ? -1 : 1;
                return a.compareTo(b);
            });
            if (apks.isEmpty()) {
                report.append("No APK in backup. ");
            } else {
                installApks(apks, grantAll, (s, f) -> {
                    if (progress != null) progress.update(s, 0.6 * f);
                });
                report.append("App installed. ");
            }
        }
        if (wantObb) {
            if (progress != null) progress.update("Restoring OBB", 0.7);
            String r = adb.sh("if [ -d " + qd + "/obb ]; then mkdir -p /sdcard/Android/obb && cp -r " + qd + "/obb/* /sdcard/Android/obb/ && echo YES; fi", 3600000).output;
            if (r.contains("YES")) report.append("OBB restored. ");
        }
        if (wantData) {
            if (progress != null) progress.update("Restoring data", 0.85);
            String r = adb.sh("if [ -d " + qd + "/data ]; then mkdir -p /sdcard/Android/data && cp -r " + qd + "/data/* /sdcard/Android/data/ && echo YES; fi", 3600000).output;
            if (r.contains("YES")) report.append("Data restored. ");
            else if (mode.equals("data")) throw new IOException("This backup has no data folder");
        }
        if (progress != null) progress.update("Done", 1);
        return report.toString().trim();
    }

    void deleteBackup(String path) throws Exception {
        checkBackupPath(path);
        adb.out("rm -rf " + AdbManager.q(path));
    }

    JSONObject listDir(String path, boolean showHidden) throws Exception {
        JSONObject o = new JSONObject();
        File dir = new File(path);
        o.put("path", dir.getAbsolutePath());
        o.put("parent", dir.getParent() == null ? "" : dir.getParent());
        JSONArray items = new JSONArray();
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (!showHidden && f.getName().startsWith(".")) continue;
                JSONObject e = new JSONObject();
                e.put("name", f.getName());
                e.put("dir", f.isDirectory());
                e.put("size", f.isDirectory() ? 0 : f.length());
                e.put("modified", f.lastModified());
                items.put(e);
            }
        } else if (adb.isConnected()) {
            String out = adb.sh("ls -1pa " + AdbManager.q(path) + " 2>/dev/null", 20000).output;
            for (String line : out.split("\n")) {
                line = line.trim();
                if (line.isEmpty() || line.equals("./") || line.equals("../")) continue;
                if (!showHidden && line.startsWith(".")) continue;
                JSONObject e = new JSONObject();
                boolean d = line.endsWith("/");
                e.put("name", d ? line.substring(0, line.length() - 1) : line);
                e.put("dir", d);
                e.put("size", 0);
                e.put("modified", 0);
                items.put(e);
            }
        }
        o.put("items", items);
        return o;
    }

    JSONObject permissions() {
        JSONObject o = new JSONObject();
        try {
            AppOpsManager ops = (AppOpsManager) app.getSystemService(Context.APP_OPS_SERVICE);
            int mode = ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), app.getPackageName());
            o.put("usage", mode == AppOpsManager.MODE_ALLOWED);
            o.put("overlay", Settings.canDrawOverlays(app));
            boolean files = Build.VERSION.SDK_INT >= 30 ? Environment.isExternalStorageManager() : app.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
            o.put("files", files);
            o.put("secureSettings", adb.canWriteSecureSettings());
            PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
            o.put("battery", pm != null && pm.isIgnoringBatteryOptimizations(app.getPackageName()));
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            o.put("notifications", nm != null && nm.areNotificationsEnabled());
            o.put("accessibility", accessibilityEnabled());
            o.put("install", app.getPackageManager().canRequestPackageInstalls());
            o.put("location", app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED);
        } catch (Exception ignored) {
        }
        return o;
    }

    String accessibilityComponent() {
        return new ComponentName(app, KioskKeyService.class).flattenToString();
    }

    boolean accessibilityEnabled() {
        String s = Settings.Secure.getString(app.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (s == null) return false;
        String me = accessibilityComponent();
        String shortMe = app.getPackageName() + "/." + KioskKeyService.class.getSimpleName();
        for (String part : s.split(":")) {
            if (part.equalsIgnoreCase(me) || part.equalsIgnoreCase(shortMe)) return true;
        }
        return false;
    }

    boolean setAccessibility(boolean on) {
        if (!adb.canWriteSecureSettings()) return false;
        try {
            String s = Settings.Secure.getString(app.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            List<String> parts = new ArrayList<>();
            String me = accessibilityComponent();
            String shortMe = app.getPackageName() + "/." + KioskKeyService.class.getSimpleName();
            if (s != null) {
                for (String p : s.split(":")) {
                    if (p.isEmpty() || p.equalsIgnoreCase(me) || p.equalsIgnoreCase(shortMe)) continue;
                    parts.add(p);
                }
            }
            if (on) parts.add(me);
            Settings.Secure.putString(app.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, String.join(":", parts));
            if (on) Settings.Secure.putInt(app.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    JSONObject autoGrant() throws Exception {
        String p = app.getPackageName();
        StringBuilder sb = new StringBuilder();
        sb.append("pm grant ").append(p).append(" android.permission.WRITE_SECURE_SETTINGS;");
        sb.append("appops set ").append(p).append(" GET_USAGE_STATS allow;");
        sb.append("appops set ").append(p).append(" SYSTEM_ALERT_WINDOW allow;");
        sb.append("appops set ").append(p).append(" MANAGE_EXTERNAL_STORAGE allow;");
        sb.append("appops set ").append(p).append(" REQUEST_INSTALL_PACKAGES allow;");
        sb.append("dumpsys deviceidle whitelist +").append(p).append(";");
        sb.append("pm grant ").append(p).append(" android.permission.ACCESS_FINE_LOCATION;");
        sb.append("pm grant ").append(p).append(" android.permission.READ_EXTERNAL_STORAGE;");
        sb.append("pm grant ").append(p).append(" android.permission.WRITE_EXTERNAL_STORAGE;");
        if (Build.VERSION.SDK_INT >= 33) sb.append("pm grant ").append(p).append(" android.permission.POST_NOTIFICATIONS;");
        sb.append("true");
        adb.sh(sb.toString(), 60000);
        return permissions();
    }

    void reboot() throws Exception {
        adb.sh("svc power reboot || reboot", 15000);
    }

    void shutdown() throws Exception {
        adb.sh("svc power shutdown || reboot -p", 15000);
    }

    void restartHome() throws Exception {
        adb.out("am force-stop com.oculus.vrshell");
    }

    float[] battery() {
        try {
            Intent b = app.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (b == null) return null;
            int level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int status = b.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            if (level < 0) return null;
            float pct = scale > 0 ? level * 100f / scale : level;
            float temp = b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f;
            boolean chg = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL;
            return new float[]{pct, temp, chg ? 1 : 0};
        } catch (Exception e) {
            return null;
        }
    }

    static final String SHOT_DIR = SD + "/Oculus/Screenshots";
    static final String SHOT_SERVICE = "com.oculus.metacam/.capture.CaptureService";

    JSONObject screenshot(String customCmd) throws Exception {
        long before = newestIn(new File(SHOT_DIR));
        List<String> cmds = new ArrayList<>();
        if (customCmd != null && !customCmd.trim().isEmpty()) {
            cmds.add(customCmd.trim());
        } else {
            cmds.add("am startservice -n " + SHOT_SERVICE + " -a TAKE_SCREENSHOT");
            cmds.add("am start-foreground-service -n " + SHOT_SERVICE + " -a TAKE_SCREENSHOT");
        }
        JSONObject o = new JSONObject();
        for (String cmd : cmds) {
            AdbConnection.ShellResult r = adb.sh(cmd, 15000);
            String out = r.output == null ? "" : r.output;
            if (r.exitCode != 0 || out.contains("Error") || out.contains("Exception")) continue;
            String path = waitForNewer(new File(SHOT_DIR), before, 5000);
            o.put("method", "quest");
            o.put("path", path);
            return o;
        }
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        String path = SHOT_DIR + "/Aura_" + stamp + ".png";
        adb.sh("mkdir -p " + AdbManager.q(SHOT_DIR) + "; screencap -p " + AdbManager.q(path), 20000);
        String size = adb.out("stat -c %s " + AdbManager.q(path) + " 2>/dev/null").trim();
        if (parseLong(size) <= 0) throw new IOException("The headset did not take a screenshot. Try the Quest menu instead, or set your own command on the Recording page.");
        o.put("method", "screencap");
        o.put("path", path);
        return o;
    }

    private static long newestIn(File dir) {
        long best = 0;
        File[] fs = dir.listFiles();
        if (fs != null) for (File f : fs) if (f.isFile()) best = Math.max(best, f.lastModified());
        return best;
    }

    private static String waitForNewer(File dir, long after, long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            File[] fs = dir.listFiles();
            File best = null;
            if (fs != null) for (File f : fs) if (f.isFile() && f.lastModified() > after && (best == null || f.lastModified() > best.lastModified())) best = f;
            if (best != null) return best.getAbsolutePath();
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                break;
            }
        }
        return "";
    }

    boolean screenCycle() throws Exception {
        if (!adb.out("dumpsys power | grep -m1 mWakefulness= || true").contains("Awake")) return false;
        adb.out("sh -c 'trap \"\" HUP; input keyevent 223; sleep 1; dumpsys power | grep -q mWakefulness=Awake && input keyevent 26; sleep 1; input keyevent 224; sleep 1; dumpsys power | grep -q mWakefulness=Awake || input keyevent 26' </dev/null >/dev/null 2>&1 &");
        return true;
    }

    void proximity(boolean keepAwake) throws Exception {
        adb.out("am broadcast -a com.oculus.vrpowermanager." + (keepAwake ? "prox_close" : "automation_disable"));
    }

    long trimCaches() throws Exception {
        File root = new File(SD);
        long before = root.getUsableSpace();
        adb.sh("pm trim-caches 4096G", 120000);
        long after = root.getUsableSpace();
        return Math.max(0, after - before);
    }

    boolean deleteViaShell(String path) throws Exception {
        if (!Storage.allowed(new File(SD), new File(path))) return false;
        String q = AdbManager.q(path);
        return adb.out("rm -f " + q + " && [ ! -e " + q + " ] && echo GONE").contains("GONE");
    }

    boolean ovrInstalled() {
        return installed(OVR_PKG);
    }

    void ovrOverlay(boolean on) throws Exception {
        if (!ovrInstalled()) throw new IOException("OVR Metrics Tool is not installed. Get it free from the Meta Horizon Store.");
        adb.out("am broadcast -n " + OVR_PKG + "/.SettingsBroadcastReceiver -a " + OVR_PKG + (on ? ".ENABLE_OVERLAY" : ".DISABLE_OVERLAY"));
    }

    void openUrl(String url) {
        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        app.startActivity(i);
    }

    void openSettings(String which) throws IOException {
        if ("developer".equals(which)) {
            Bundle args = new Bundle();
            args.putString(":settings:fragment_args_key", "toggle_adb_wireless");
            Intent dev = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                    .setPackage("com.android.settings")
                    .putExtra(":settings:show_fragment_args", args);
            Intent tile = new Intent("android.service.quicksettings.action.QS_TILE_PREFERENCES")
                    .setPackage("com.android.settings")
                    .putExtra(Intent.EXTRA_COMPONENT_NAME, new ComponentName("com.android.settings", "com.android.settings.development.qstile.DevelopmentTiles$WirelessDebugging"));
            if (startAndroidSettings(dev) || startAndroidSettings(tile)) return;
            throw new IOException("Couldn't open Developer options. Turn on Developer Mode in the Meta Horizon phone app, restart the headset, then try again.");
        }
        String action;
        switch (which) {
            case "developer":
                action = Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS;
                break;
            case "accessibility":
                action = Settings.ACTION_ACCESSIBILITY_SETTINGS;
                break;
            case "battery":
                action = Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS;
                break;
            case "notifications":
                action = Settings.ACTION_APP_NOTIFICATION_SETTINGS;
                break;
            case "files":
                action = Build.VERSION.SDK_INT >= 30 ? Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION : Settings.ACTION_APPLICATION_DETAILS_SETTINGS;
                break;
            case "overlay":
                action = Settings.ACTION_MANAGE_OVERLAY_PERMISSION;
                break;
            case "usage":
                action = Settings.ACTION_USAGE_ACCESS_SETTINGS;
                break;
            default:
                action = Settings.ACTION_SETTINGS;
        }
        Intent i = new Intent(action);
        if (action.equals(Settings.ACTION_APP_NOTIFICATION_SETTINGS)) i.putExtra(Settings.EXTRA_APP_PACKAGE, app.getPackageName());
        if (action.equals(Settings.ACTION_MANAGE_OVERLAY_PERMISSION) || action.equals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS) || "files".equals(which)) {
            i.setData(Uri.parse("package:" + app.getPackageName()));
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            app.startActivity(i);
        } catch (Exception e) {
            Intent fallback = new Intent(Settings.ACTION_SETTINGS);
            fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            app.startActivity(fallback);
        }
    }

    private boolean startAndroidSettings(Intent i) {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        ResolveInfo ri = app.getPackageManager().resolveActivity(i, 0);
        ActivityInfo ai = ri == null ? null : ri.activityInfo;
        if (ai == null || !"com.android.settings".equals(ai.packageName) || !ai.exported || ai.name.endsWith("DevelopmentSettingsDisabledActivity")) return false;
        try {
            app.startActivity(i);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    JSONObject checkUpdate(String repo, String currentVersion) throws Exception {
        JSONObject o = new JSONObject();
        if (repo == null || !repo.matches("[A-Za-z0-9_.\\-]+/[A-Za-z0-9_.\\-]+")) throw new IOException("Set your GitHub repo as owner/name first");
        HttpURLConnection c = (HttpURLConnection) new URL("https://api.github.com/repos/" + repo + "/releases/latest").openConnection();
        c.setRequestProperty("Accept", "application/vnd.github+json");
        c.setConnectTimeout(10000);
        c.setReadTimeout(15000);
        int code = c.getResponseCode();
        if (code == 404) throw new IOException("No releases found for " + repo);
        if (code != 200) throw new IOException("GitHub answered HTTP " + code);
        String body;
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            body = new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            c.disconnect();
        }
        JSONObject rel = new JSONObject(body);
        String tag = rel.optString("tag_name", "").replaceFirst("^[vV]", "");
        o.put("latest", tag);
        o.put("current", currentVersion);
        o.put("newer", compareVersions(tag, currentVersion) > 0);
        o.put("notes", rel.optString("body", ""));
        o.put("page", rel.optString("html_url", ""));
        JSONArray assets = rel.optJSONArray("assets");
        if (assets != null) {
            for (int i = 0; i < assets.length(); i++) {
                JSONObject a = assets.getJSONObject(i);
                if (a.optString("name").toLowerCase(Locale.US).endsWith(".apk")) {
                    o.put("apk", a.optString("browser_download_url"));
                    break;
                }
            }
        }
        return o;
    }

    static int compareVersions(String a, String b) {
        String[] pa = a.split("[^0-9]+"), pb = b.split("[^0-9]+");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            long x = i < pa.length && !pa[i].isEmpty() ? parseLong(pa[i]) : 0;
            long y = i < pb.length && !pb[i].isEmpty() ? parseLong(pb[i]) : 0;
            if (x != y) return x > y ? 1 : -1;
        }
        return 0;
    }

    static long parseLong(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }
}
