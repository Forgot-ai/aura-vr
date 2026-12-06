package com.what246.aura;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

final class Store {
    interface Listener {
        void onChanged(List<String> sections);
    }

    private static Store instance;
    private final File file;
    private JSONObject root;
    private final List<Listener> listeners = new ArrayList<>();

    static synchronized Store get(Context c) {
        if (instance == null) instance = new Store(new File(c.getApplicationContext().getFilesDir(), "state.json"));
        return instance;
    }

    private Store(File file) {
        this.file = file;
        JSONObject loaded = null;
        try {
            if (file.isFile()) loaded = new JSONObject(new String(AdbKey.readAll(file), StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
        if (loaded == null) {
            try {
                File tmp = new File(file.getPath() + ".tmp");
                if (tmp.isFile()) loaded = new JSONObject(new String(AdbKey.readAll(tmp), StandardCharsets.UTF_8));
            } catch (Exception ignored) {
            }
        }
        root = loaded == null ? new JSONObject() : loaded;
        applyDefaults();
    }

    private void applyDefaults() {
        try {
            JSONObject s = ensure("settings");
            def(s, "engine", true);
            def(s, "detect", "usage");
            def(s, "revert", true);
            def(s, "pollMs", 500);
            def(s, "uiScale", 1.0);
            def(s, "accent", "#ff6b00");
            def(s, "updateRepo", "");
            def(s, "applyGlobalOnBoot", false);
            JSONObject g = ensure("global");
            if (!g.has("props")) g.put("props", new JSONObject());
            if (!root.has("presets")) root.put("presets", new JSONArray());
            if (!root.has("profiles")) root.put("profiles", new JSONArray());
            ensure("defaults");
            JSONObject k = ensure("kiosk");
            def(k, "pkg", "");
            def(k, "presses", 5);
            def(k, "failOpen", true);
            JSONObject l = ensure("lists");
            def(l, "mode", "off");
            if (!l.has("white")) l.put("white", new JSONArray());
            if (!l.has("black")) l.put("black", new JSONArray());
            def(l, "method", "stop");
            if (!root.has("redirects")) root.put("redirects", new JSONArray());
            JSONObject st = ensure("startup");
            def(st, "pkg", "");
            def(st, "on", false);
            def(st, "delay", 8);
            JSONObject sv = ensure("server");
            def(sv, "on", false);
            def(sv, "root", "/storage/emulated/0");
            def(sv, "upload", false);
            def(sv, "uploadDir", "/storage/emulated/0/Uploaded");
            def(sv, "port", 1987);
            def(sv, "password", "");
            def(sv, "keepAwake", true);
            if (!root.has("scripts")) root.put("scripts", new JSONArray());
            JSONObject r = ensure("record");
            def(r, "method", "prop");
            def(r, "startCmd", "setprop debug.oculus.enableVideoCapture 1");
            def(r, "stopCmd", "setprop debug.oculus.enableVideoCapture 0");
            def(r, "shotCmd", "");
            JSONObject sec = ensure("secure");
            def(sec, "kioskArmed", false);
            def(sec, "pinHash", "");
            def(sec, "pinSalt", "");
        } catch (JSONException ignored) {
        }
    }

    private JSONObject ensure(String name) throws JSONException {
        JSONObject o = root.optJSONObject(name);
        if (o == null) {
            o = new JSONObject();
            root.put(name, o);
        }
        return o;
    }

    private static void def(JSONObject o, String k, Object v) throws JSONException {
        if (!o.has(k)) o.put(k, v);
    }

    synchronized void addListener(Listener l) {
        if (!listeners.contains(l)) listeners.add(l);
    }

    synchronized void removeListener(Listener l) {
        listeners.remove(l);
    }

    synchronized JSONObject publicSnapshot() {
        try {
            JSONObject copy = new JSONObject(root.toString());
            copy.remove("secure");
            JSONObject k = copy.optJSONObject("kiosk");
            JSONObject sec = root.optJSONObject("secure");
            if (k != null && sec != null) {
                k.put("armed", sec.optBoolean("kioskArmed"));
                k.put("hasPin", sec.optString("pinHash").length() > 0);
            }
            return copy;
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    synchronized JSONObject obj(String name) {
        JSONObject o = root.optJSONObject(name);
        try {
            return o == null ? new JSONObject() : new JSONObject(o.toString());
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    synchronized String str(String section, String key, String def) {
        JSONObject o = root.optJSONObject(section);
        return o == null ? def : o.optString(key, def);
    }

    synchronized int num(String section, String key, int def) {
        JSONObject o = root.optJSONObject(section);
        return o == null ? def : o.optInt(key, def);
    }

    synchronized JSONArray arr(String name) {
        JSONArray a = root.optJSONArray(name);
        try {
            return a == null ? new JSONArray() : new JSONArray(a.toString());
        } catch (JSONException e) {
            return new JSONArray();
        }
    }

    void patch(JSONObject patch) throws Exception {
        List<String> changed = new ArrayList<>();
        List<Listener> ls;
        synchronized (this) {
            Iterator<String> it = patch.keys();
            while (it.hasNext()) {
                String k = it.next();
                if (k.equals("secure")) continue;
                Object v = patch.get(k);
                if (k.equals("kiosk") && v instanceof JSONObject) {
                    JSONObject kv = new JSONObject(v.toString());
                    kv.remove("armed");
                    kv.remove("hasPin");
                    v = kv;
                }
                root.put(k, v);
                changed.add(k);
            }
            applyDefaults();
            save();
            ls = new ArrayList<>(listeners);
        }
        for (Listener l : ls) l.onChanged(changed);
    }

    void replaceAll(JSONObject imported) throws Exception {
        JSONObject sec;
        synchronized (this) {
            sec = root.optJSONObject("secure");
        }
        JSONObject p = new JSONObject(imported.toString());
        p.remove("secure");
        synchronized (this) {
            root = new JSONObject();
            if (sec != null) root.put("secure", sec);
        }
        patch(p);
    }

    synchronized boolean secureBool(String k) {
        JSONObject s = root.optJSONObject("secure");
        return s != null && s.optBoolean(k);
    }

    void setSecure(String k, Object v) throws Exception {
        List<Listener> ls;
        synchronized (this) {
            ensure("secure").put(k, v);
            save();
            ls = new ArrayList<>(listeners);
        }
        List<String> changed = new ArrayList<>();
        changed.add("secure");
        for (Listener l : ls) l.onChanged(changed);
    }

    synchronized boolean hasPin() {
        JSONObject s = root.optJSONObject("secure");
        return s != null && s.optString("pinHash").length() > 0;
    }

    void setPin(String pin) throws Exception {
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        String saltHex = hex(salt);
        String hash = hash(saltHex, pin);
        synchronized (this) {
            JSONObject s = ensure("secure");
            s.put("pinSalt", saltHex);
            s.put("pinHash", hash);
            save();
        }
    }

    synchronized boolean checkPin(String pin) {
        JSONObject s = root.optJSONObject("secure");
        if (s == null || pin == null) return false;
        String h = s.optString("pinHash");
        if (h.isEmpty()) return false;
        try {
            return MessageDigest.isEqual(h.getBytes(StandardCharsets.US_ASCII), hash(s.optString("pinSalt"), pin).getBytes(StandardCharsets.US_ASCII));
        } catch (Exception e) {
            return false;
        }
    }

    private static String hash(String salt, String pin) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] d = (salt + ":" + pin).getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < 20000; i++) d = md.digest(d);
        return hex(d);
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    synchronized long secureLong(String k) {
        JSONObject s = root.optJSONObject("secure");
        return s == null ? 0 : s.optLong(k);
    }

    private void save() {
        try {
            byte[] data = root.toString(1).getBytes(StandardCharsets.UTF_8);
            File tmp = new File(file.getPath() + ".tmp");
            AdbKey.writeAll(tmp, data);
            if (!tmp.renameTo(file)) AdbKey.writeAll(file, data);
        } catch (Exception ignored) {
        }
    }
}
