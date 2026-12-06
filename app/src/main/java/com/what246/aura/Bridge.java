package com.what246.aura;

import android.content.Context;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class Bridge implements AuraService.EventSink, AdbManager.Listener {
    private final Context app;
    private final WebView web;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final Map<String, Closeable> streams = new ConcurrentHashMap<>();
    private final Set<String> cancelled = ConcurrentHashMap.newKeySet();
    private final Store store;
    private final AdbManager adb;
    private final Quest quest;
    private volatile boolean disposed;
    private static int pinFails;
    private static long pinLockedUntil;

    Bridge(Context ctx, WebView web) {
        this.app = ctx.getApplicationContext();
        this.web = web;
        this.store = Store.get(app);
        this.adb = AdbManager.get(app);
        this.quest = Quest.get(app);
        AuraService.addSink(this);
        adb.addListener(this);
    }

    void dispose() {
        disposed = true;
        AuraService.removeSink(this);
        adb.removeListener(this);
        for (Closeable c : streams.values()) {
            try {
                c.close();
            } catch (Exception ignored) {
            }
        }
        streams.clear();
        pool.shutdownNow();
    }

    @JavascriptInterface
    public void call(final String id, final String method, final String args) {
        if (disposed) return;
        pool.execute(() -> {
            try {
                JSONObject a = args == null || args.isEmpty() ? new JSONObject() : new JSONObject(args);
                resolve(id, true, dispatch(id, method, a));
            } catch (Throwable e) {
                String msg = e.getMessage();
                if (msg == null || msg.isEmpty()) msg = e.getClass().getSimpleName();
                resolve(id, false, msg);
            }
        });
    }

    @Override
    public void onEvent(String name, JSONObject data) {
        event(name, data);
    }

    @Override
    public void onAdbState() {
        event("adb", adb.status());
    }

    void event(String name, JSONObject data) {
        if (disposed) return;
        final String js = "window.__auraEvent && window.__auraEvent(" + JSONObject.quote(name) + "," + (data == null ? "{}" : data.toString()) + ")";
        web.post(() -> {
            if (!disposed) web.evaluateJavascript(js, null);
        });
    }

    private void resolve(String id, boolean ok, Object result) {
        if (disposed) return;
        String json;
        if (result == null) json = "null";
        else if (result instanceof JSONObject || result instanceof JSONArray) json = result.toString();
        else if (result instanceof Boolean || result instanceof Number) json = result.toString();
        else json = JSONObject.quote(String.valueOf(result));
        final String js = "window.__auraResolve && window.__auraResolve(" + JSONObject.quote(id) + "," + ok + "," + json + ")";
        web.post(() -> {
            if (!disposed) web.evaluateJavascript(js, null);
        });
    }

    private void progress(String id, String stage, double fraction) {
        try {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("stage", stage);
            o.put("fraction", Math.max(0, Math.min(1, fraction)));
            event("task", o);
        } catch (Exception ignored) {
        }
    }

    private static List<String> strings(JSONArray a) throws Exception {
        List<String> out = new ArrayList<>();
        if (a != null) for (int i = 0; i < a.length(); i++) out.add(a.getString(i));
        return out;
    }

    private String version() {
        try {
            return app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "1.0.0";
        }
    }

    private Object dispatch(final String id, String method, JSONObject a) throws Exception {
        switch (method) {
            case "app.state":
                return store.publicSnapshot();
            case "app.patch":
                store.patch(a.getJSONObject("patch"));
                return store.publicSnapshot();
            case "app.export": {
                String path = a.optString("path", Quest.SD + "/Aura/aura-settings.json");
                writeText(path, store.publicSnapshot().toString(2));
                return path;
            }
            case "app.import": {
                JSONObject imported = new JSONObject(readText(a.getString("path")));
                store.replaceAll(imported);
                return store.publicSnapshot();
            }
            case "status": {
                JSONObject o = new JSONObject();
                o.put("version", version());
                o.put("adb", adb.status());
                o.put("perms", quest.permissions());
                o.put("device", quest.deviceInfo());
                AuraService s = AuraService.instance;
                o.put("service", s != null);
                o.put("engine", s != null ? s.engineStatus() : new JSONObject());
                o.put("server", s != null ? s.serverStatus() : new JSONObject());
                o.put("ovr", quest.ovrInstalled());
                o.put("kioskArmed", store.secureBool("kioskArmed"));
                o.put("hasPin", store.hasPin());
                o.put("packageName", app.getPackageName());
                o.put("proxForced", AuraService.proxForced);
                return o;
            }
            case "device.ssid":
                return quest.wifiSsidViaShell();
            case "adb.connect":
                adb.connectBlocking();
                return adb.status();
            case "adb.disconnect":
                adb.disconnect();
                return adb.status();
            case "adb.pair": {
                String guid = adb.pair(a.getString("code"), a.optInt("port", 0));
                JSONObject o = new JSONObject();
                o.put("device", guid);
                try {
                    o.put("perms", quest.autoGrant());
                } catch (Exception e) {
                    o.put("perms", quest.permissions());
                }
                o.put("adb", adb.status());
                return o;
            }
            case "adb.grant":
                return quest.autoGrant();
            case "sh": {
                AdbConnection.ShellResult r = adb.sh(a.getString("cmd"), a.optLong("timeout", 120000));
                JSONObject o = new JSONObject();
                o.put("code", r.exitCode);
                o.put("out", r.output);
                return o;
            }
            case "sh.stream": {
                final String sid = id;
                Closeable c = adb.stream(a.getString("cmd"), new AdbConnection.ChunkListener() {
                    @Override
                    public void onChunk(String text) {
                        try {
                            JSONObject o = new JSONObject();
                            o.put("id", sid);
                            o.put("text", text);
                            event("stream", o);
                        } catch (Exception ignored) {
                        }
                    }

                    @Override
                    public void onEnd(int exitCode) {
                        streams.remove(sid);
                        try {
                            JSONObject o = new JSONObject();
                            o.put("id", sid);
                            o.put("code", exitCode);
                            event("streamEnd", o);
                        } catch (Exception ignored) {
                        }
                    }
                });
                streams.put(sid, c);
                return sid;
            }
            case "sh.stop": {
                Closeable c = streams.remove(a.getString("id"));
                if (c != null) c.close();
                return true;
            }
            case "props.read":
                return quest.readProps(a.getJSONArray("keys"));
            case "props.tweaked":
                return quest.tweakedProps();
            case "props.set":
                return quest.setProps(a.getJSONObject("props"));
            case "props.clearAll":
                return quest.clearAllTweaks();
            case "apps.list":
                return quest.apps(a.optBoolean("system"));
            case "apps.icons": {
                JSONObject o = new JSONObject();
                for (String p : strings(a.getJSONArray("pkgs"))) o.put(p, quest.icon(p));
                return o;
            }
            case "apps.launch":
                quest.launch(a.getString("pkg"));
                return true;
            case "apps.run": {
                String pkg = a.getString("pkg");
                JSONObject props = a.optJSONObject("props");
                JSONObject res = new JSONObject();
                Set<String> keys = new HashSet<>();
                if (props != null && props.length() > 0) {
                    res = quest.setProps(props);
                    Iterator<String> it = props.keys();
                    while (it.hasNext()) keys.add(it.next());
                }
                AuraService.markRunOverride(pkg, keys);
                quest.launch(pkg);
                return res;
            }
            case "apps.restart": {
                String pkg = Quest.pkg(a.getString("pkg"));
                if (!quest.installed(pkg)) throw new IOException("That app isn't installed anymore");
                quest.forceStop(pkg);
                Thread.sleep(700);
                AuraService.markRunOverride(pkg, new HashSet<>());
                quest.launch(pkg);
                return true;
            }
            case "apps.stop":
                quest.forceStop(a.getString("pkg"));
                return true;
            case "apps.uninstall":
                return quest.uninstall(a.getString("pkg"));
            case "apps.clear":
                return quest.clearData(a.getString("pkg"));
            case "apps.enable":
                return quest.setEnabled(a.getString("pkg"), a.getBoolean("on"));
            case "apps.info":
                quest.openAppInfo(a.getString("pkg"));
                return true;
            case "install.apks":
                return quest.installApks(strings(a.getJSONArray("paths")), a.optBoolean("grant"), (s, f) -> progress(id, s, f));
            case "install.url": {
                String url = a.getString("url");
                if (!url.toLowerCase(Locale.US).startsWith("http")) throw new IOException("Enter a full http(s) link");
                String name = url.replaceAll("[?#].*$", "");
                name = name.substring(name.lastIndexOf('/') + 1).replaceAll("[^A-Za-z0-9._-]", "_");
                if (!name.toLowerCase(Locale.US).endsWith(".apk")) name = name + ".apk";
                File dest = new File(Quest.SD + "/Download/Aura", name);
                String path = quest.download(url, dest, (s, f) -> progress(id, s, f));
                List<String> one = new ArrayList<>();
                one.add(path);
                return quest.installApks(one, a.optBoolean("grant"), (s, f) -> progress(id, s, 0.5 + f / 2));
            }
            case "backup.create":
                return quest.backup(a.getString("pkg"), a.optBoolean("full", true), (s, f) -> progress(id, s, f));
            case "backup.list":
                return quest.listBackups();
            case "backup.restore":
                return quest.restore(a.getString("path"), a.optString("mode", "full"), a.optBoolean("grant"), (s, f) -> progress(id, s, f));
            case "backup.delete":
                quest.deleteBackup(a.getString("path"));
                return true;
            case "files.list":
                return quest.listDir(a.optString("path", Quest.SD), a.optBoolean("hidden"));
            case "files.read":
                return readText(a.getString("path"));
            case "files.write":
                writeText(a.getString("path"), a.getString("text"));
                return true;
            case "video.probe":
                return VideoTools.probe(a.getString("path"));
            case "video.process": {
                VideoTools.Options o = new VideoTools.Options();
                o.src = a.getString("src");
                o.dst = a.getString("dst");
                o.trimStartUs = Math.round(a.optDouble("trimStart", 0) * 1000000);
                o.trimEndUs = Math.round(a.optDouble("trimEnd", 0) * 1000000);
                o.audioOffsetUs = Math.round(a.optDouble("offsetMs", 0) * 1000);
                o.tempo = a.optDouble("tempo", 1.0);
                o.stereo = a.optBoolean("stereo");
                cancelled.remove(id);
                return VideoTools.process(o, new VideoTools.Progress() {
                    @Override
                    public void update(String stage, double fraction) {
                        progress(id, stage, fraction);
                    }

                    @Override
                    public boolean cancelled() {
                        return cancelled.contains(id) || disposed;
                    }
                });
            }
            case "video.tag3d": {
                File src = new File(a.getString("src"));
                File dst = new File(a.getString("dst"));
                if (dst.getCanonicalPath().equals(src.getCanonicalPath())) throw new IOException("Choose a different output name");
                File parent = dst.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs()) throw new IOException("Cannot create " + parent);
                progress(id, "Adding 3D tag", 0.3);
                VideoTools.Mp4Stereo.inject(src, dst, a.optInt("mode", 2));
                progress(id, "Done", 1);
                return dst.getAbsolutePath();
            }
            case "task.cancel":
                cancelled.add(a.getString("id"));
                return true;
            case "kiosk.setPin": {
                String pin = a.getString("pin");
                if (!pin.matches("\\d{4,8}")) throw new IOException("PIN must be 4 to 8 digits");
                if (store.hasPin() && !pinOk(store, a.optString("old"))) throw new IOException("Current PIN is wrong");
                store.setPin(pin);
                return true;
            }
            case "kiosk.preflight":
                return kioskPreflight();
            case "kiosk.arm": {
                JSONObject pf = kioskPreflight();
                if (!pf.optBoolean("ready")) throw new IOException(pf.optString("problem"));
                store.setSecure("kioskArmed", true);
                String pkg = store.obj("kiosk").optString("pkg");
                quest.launch(pkg);
                return true;
            }
            case "kiosk.disarm":
                if (!pinOk(store, a.optString("pin"))) throw new IOException("Wrong PIN");
                store.setSecure("kioskArmed", false);
                return true;
            case "kiosk.check":
                return pinOk(store, a.optString("pin"));
            case "kiosk.resume": {
                AuraService.unlockAllowedUntil = 0;
                String pkg = store.obj("kiosk").optString("pkg");
                if (!pkg.isEmpty()) quest.launch(pkg);
                return true;
            }
            case "access.enable":
                if (!quest.setAccessibility(a.getBoolean("on"))) throw new IOException("Connect ADB first so Aura can switch this on for you");
                return quest.permissions();
            case "system.reboot":
                quest.reboot();
                return true;
            case "system.shutdown":
                quest.shutdown();
                return true;
            case "system.restartHome":
                quest.restartHome();
                return true;
            case "system.settings":
                quest.openSettings(a.optString("which", ""));
                return true;
            case "system.openUrl":
                quest.openUrl(a.getString("url"));
                return true;
            case "ovr.overlay":
                quest.ovrOverlay(a.getBoolean("on"));
                return true;
            case "ovr.open":
                adb.out("am start -a android.intent.action.VIEW -d omms://app");
                return true;
            case "record.start":
                adb.out("touch " + REC_MARK + " || true");
                return runRecordCmd("startCmd");
            case "record.stop": {
                JSONObject r = runRecordCmd("stopCmd");
                r.put("files", findRecordings(a.optLong("since", 0)));
                return r;
            }
            case "capture.shot": {
                int delay = Math.max(0, Math.min(30, a.optInt("delay", 0)));
                if (delay > 0) Thread.sleep(delay * 1000L);
                return quest.screenshot(store.str("record", "shotCmd", ""));
            }
            case "system.prox": {
                boolean keep = a.getBoolean("keepAwake");
                quest.proximity(keep);
                AuraService.proxForced = keep;
                AuraService.proxSince = keep ? System.currentTimeMillis() : 0;
                return keep;
            }
            case "stats.get": {
                JSONObject o = Stats.get(app.getFilesDir()).snapshot(a.optDouble("hours", 0.5), System.currentTimeMillis(), a.optInt("points", 360));
                JSONObject labels = new JSONObject();
                JSONObject play = o.optJSONObject("play");
                if (play != null) {
                    Iterator<String> days = play.keys();
                    while (days.hasNext()) {
                        JSONObject d = play.optJSONObject(days.next());
                        if (d == null) continue;
                        Iterator<String> pk = d.keys();
                        while (pk.hasNext()) {
                            String p = pk.next();
                            if (!labels.has(p)) labels.put(p, quest.label(p));
                        }
                    }
                }
                o.put("labels", labels);
                return o;
            }
            case "stats.reset":
                Stats.get(app.getFilesDir()).reset();
                return true;
            case "storage.scan":
                return Storage.scan(new File(Quest.SD));
            case "storage.delete": {
                List<String> retry = new ArrayList<>();
                JSONObject r = Storage.delete(new File(Quest.SD), strings(a.getJSONArray("paths")), retry);
                if (!retry.isEmpty() && adb.isConnected()) {
                    int fixed = 0;
                    JSONArray still = new JSONArray();
                    for (String p : retry) {
                        long size = new File(p).length();
                        if (quest.deleteViaShell(p)) {
                            fixed++;
                            r.put("freed", r.optLong("freed") + size);
                        } else still.put(p);
                    }
                    r.put("deleted", r.optInt("deleted") + fixed);
                    JSONArray failed = new JSONArray();
                    JSONArray old = r.optJSONArray("failed");
                    for (int i = 0; old != null && i < old.length(); i++) if (!retry.contains(old.getString(i))) failed.put(old.getString(i));
                    for (int i = 0; i < still.length(); i++) failed.put(still.getString(i));
                    r.put("failed", failed);
                }
                return r;
            }
            case "storage.trimCaches":
                return quest.trimCaches();
            case "update.check":
                return quest.checkUpdate(store.obj("settings").optString("updateRepo"), version());
            default:
                throw new IOException("Unknown action " + method);
        }
    }

    private static synchronized boolean pinOk(Store store, String pin) throws IOException {
        long now = System.currentTimeMillis();
        if (now < pinLockedUntil) throw new IOException("Too many wrong PINs. Wait " + ((pinLockedUntil - now + 999) / 1000) + " seconds and try again.");
        if (store.checkPin(pin)) {
            pinFails = 0;
            return true;
        }
        pinFails++;
        if (pinFails >= 5) pinLockedUntil = now + Math.min(300000L, 30000L << Math.min(4, pinFails - 5));
        return false;
    }

    private JSONObject kioskPreflight() throws Exception {
        JSONObject o = new JSONObject();
        String pkg = store.obj("kiosk").optString("pkg");
        JSONObject perms = quest.permissions();
        boolean app = !pkg.isEmpty() && quest.installed(pkg);
        boolean pin = store.hasPin();
        boolean access = perms.optBoolean("accessibility");
        boolean usage = perms.optBoolean("usage") || !"usage".equals(store.obj("settings").optString("detect", "usage"));
        boolean overlay = perms.optBoolean("overlay");
        o.put("app", app);
        o.put("pin", pin);
        o.put("accessibility", access);
        o.put("detection", usage);
        o.put("overlay", overlay);
        o.put("adb", adb.isConnected());
        String problem = "";
        if (!app) problem = "Pick the app to lock the headset to.";
        else if (!pin) problem = "Set an unlock PIN first.";
        else if (!access) problem = "Turn on the volume-button unlock (accessibility) first, or you could lock yourself out.";
        else if (!usage) problem = "Aura needs usage access to see which app is open.";
        else if (!overlay) problem = "Aura needs permission to open apps from the background.";
        o.put("ready", problem.isEmpty());
        o.put("problem", problem);
        return o;
    }

    private static final String REC_MARK = "/data/local/tmp/aura_rec_mark";

    private JSONArray findRecordings(long since) throws Exception {
        long mins = since > 0 ? Math.max(1, (System.currentTimeMillis() - since) / 60000 + 1) : 60;
        String filter = "\\( -iname '*.mp4' -o -iname '*.m4v' -o -iname '*.mov' -o -iname '*.webm' -o -iname '*.mkv' \\)";
        String when = "$( [ -f " + REC_MARK + " ] && echo '-newer " + REC_MARK + "' || echo '-mmin -" + mins + "' )";
        String cmd = "find /sdcard/Oculus /sdcard/Movies /sdcard/DCIM /sdcard/Pictures -maxdepth 3 -type f " + filter + " " + when + " 2>/dev/null | while read -r f; do stat -c '%s|%n' \"$f\"; done";
        Map<String, Long> last = new java.util.LinkedHashMap<>();
        for (int i = 0; i < 12; i++) {
            Map<String, Long> now = new java.util.LinkedHashMap<>();
            for (String line : adb.out(cmd + " || true").split("\n")) {
                int bar = line.indexOf('|');
                if (bar <= 0) continue;
                try {
                    now.put(line.substring(bar + 1).trim(), Long.parseLong(line.substring(0, bar).trim()));
                } catch (NumberFormatException ignored) {
                }
            }
            boolean settled = !now.isEmpty() && now.equals(last);
            for (long size : now.values()) if (size <= 0) settled = false;
            last = now;
            if (settled) break;
            Thread.sleep(1000);
        }
        JSONArray out = new JSONArray();
        List<String> paths = new ArrayList<>();
        for (Map.Entry<String, Long> e : last.entrySet()) {
            String path = e.getKey().startsWith("/sdcard/") ? Quest.SD + e.getKey().substring(7) : e.getKey();
            paths.add(path);
            JSONObject f = new JSONObject();
            f.put("path", path);
            f.put("size", e.getValue());
            out.put(f);
        }
        if (!paths.isEmpty()) {
            android.media.MediaScannerConnection.scanFile(app, paths.toArray(new String[0]), null, null);
            for (String path : paths) adb.out("am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d " + AdbManager.q("file://" + path) + " >/dev/null 2>&1 || true");
        }
        return out;
    }

    private JSONObject runRecordCmd(String key) throws Exception {
        String cmd = store.obj("record").optString(key, "");
        if (cmd.trim().isEmpty()) throw new IOException("No command set for this action");
        AdbConnection.ShellResult r = adb.sh(cmd, 30000);
        JSONObject o = new JSONObject();
        o.put("code", r.exitCode);
        o.put("out", r.output);
        return o;
    }

    private String readText(String path) throws Exception {
        File f = new File(path);
        if (f.canRead()) return new String(AdbKey.readAll(f), StandardCharsets.UTF_8);
        return adb.out("cat " + AdbManager.q(path));
    }

    private void writeText(String path, String text) throws Exception {
        File f = new File(path);
        File parent = f.getParentFile();
        try {
            if (parent != null && !parent.exists() && !parent.mkdirs()) throw new IOException("mkdir");
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            if (parent != null) adb.out("mkdir -p " + AdbManager.q(parent.getAbsolutePath()));
            quest.writeViaShell(path, text);
        }
    }
}
