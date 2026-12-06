package com.what246.aura;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

final class Stats {
    static final long SAMPLE_MS = 30000;
    static final int MAX_SAMPLES = 2880;
    static final int KEEP_DAYS = 35;
    static final long SAVE_EVERY_MS = 60000;

    private static Stats instance;
    private final File file;
    private final long[] times = new long[MAX_SAMPLES];
    private final float[] battery = new float[MAX_SAMPLES];
    private final float[] temp = new float[MAX_SAMPLES];
    private final boolean[] charging = new boolean[MAX_SAMPLES];
    private int head;
    private int count;
    private final TreeMap<String, Map<String, Long>> play = new TreeMap<>();
    private boolean dirty;
    private long lastSave;

    static synchronized Stats get(File dir) {
        if (instance == null) instance = new Stats(new File(dir, "stats.json"));
        return instance;
    }

    Stats(File file) {
        this.file = file;
        load();
    }

    synchronized void sample(long now, float batteryPct, float tempC, boolean isCharging) {
        if (count > 0 && now - times[last()] < SAMPLE_MS - 2000 && now >= times[last()]) return;
        times[head] = now;
        battery[head] = batteryPct;
        temp[head] = tempC;
        charging[head] = isCharging;
        head = (head + 1) % MAX_SAMPLES;
        if (count < MAX_SAMPLES) count++;
        dirty = true;
    }

    synchronized void addPlay(String pkg, long ms, long now) {
        if (pkg == null || pkg.isEmpty() || ms <= 0) return;
        String d = day(now);
        Map<String, Long> m = play.get(d);
        if (m == null) {
            m = new HashMap<>();
            play.put(d, m);
        }
        Long cur = m.get(pkg);
        m.put(pkg, (cur == null ? 0 : cur) + ms);
        while (play.size() > KEEP_DAYS) play.remove(play.firstKey());
        dirty = true;
    }

    synchronized int sampleCount() {
        return count;
    }

    synchronized long playMs(String dayKey, String pkg) {
        Map<String, Long> m = play.get(dayKey);
        Long v = m == null ? null : m.get(pkg);
        return v == null ? 0 : v;
    }

    synchronized List<String> playedPackages() {
        List<String> out = new ArrayList<>();
        for (Map<String, Long> m : play.values()) for (String p : m.keySet()) if (!out.contains(p)) out.add(p);
        return out;
    }

    synchronized JSONObject snapshot(double hours, long now, int maxPoints) throws Exception {
        JSONObject o = new JSONObject();
        long from = now - (long) (Math.max(0.05, hours) * 3600000L);
        List<Integer> idx = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int k = (head - count + i + MAX_SAMPLES) % MAX_SAMPLES;
            if (times[k] >= from && times[k] <= now + 60000) idx.add(k);
        }
        int stride = Math.max(1, (int) Math.ceil(idx.size() / (double) Math.max(2, maxPoints)));
        JSONArray s = new JSONArray();
        for (int i = 0; i < idx.size(); i += stride) s.put(row(idx.get(i)));
        if (!idx.isEmpty() && (idx.size() - 1) % stride != 0) s.put(row(idx.get(idx.size() - 1)));
        o.put("samples", s);
        JSONObject p = new JSONObject();
        for (Map.Entry<String, Map<String, Long>> e : play.entrySet()) {
            JSONObject d = new JSONObject();
            for (Map.Entry<String, Long> g : e.getValue().entrySet()) d.put(g.getKey(), Math.round(g.getValue() / 1000.0));
            p.put(e.getKey(), d);
        }
        o.put("play", p);
        o.put("now", now);
        o.put("today", day(now));
        o.put("sampleMs", SAMPLE_MS);
        return o;
    }

    private JSONArray row(int k) throws Exception {
        JSONArray r = new JSONArray();
        r.put(times[k]);
        r.put(Math.round(battery[k]));
        r.put(Math.round(temp[k] * 10) / 10.0);
        r.put(charging[k] ? 1 : 0);
        return r;
    }

    synchronized void reset() {
        head = 0;
        count = 0;
        play.clear();
        dirty = true;
        saveNow();
    }

    void maybeSave(long now) {
        boolean go;
        synchronized (this) {
            go = dirty && now - lastSave >= SAVE_EVERY_MS;
        }
        if (go) saveNow();
    }

    synchronized void saveNow() {
        try {
            JSONObject o = new JSONObject();
            o.put("v", 1);
            JSONArray s = new JSONArray();
            for (int i = 0; i < count; i++) s.put(row((head - count + i + MAX_SAMPLES) % MAX_SAMPLES));
            o.put("s", s);
            JSONObject p = new JSONObject();
            for (Map.Entry<String, Map<String, Long>> e : play.entrySet()) {
                JSONObject d = new JSONObject();
                for (Map.Entry<String, Long> g : e.getValue().entrySet()) d.put(g.getKey(), g.getValue());
                p.put(e.getKey(), d);
            }
            o.put("p", p);
            File tmp = new File(file.getPath() + ".tmp");
            AdbKey.writeAll(tmp, o.toString().getBytes(StandardCharsets.UTF_8));
            if (!tmp.renameTo(file)) AdbKey.writeAll(file, o.toString().getBytes(StandardCharsets.UTF_8));
            dirty = false;
            lastSave = System.currentTimeMillis();
        } catch (Exception ignored) {
        }
    }

    private void load() {
        try {
            if (!file.isFile()) return;
            JSONObject o = new JSONObject(new String(AdbKey.readAll(file), StandardCharsets.UTF_8));
            JSONArray s = o.optJSONArray("s");
            if (s != null) {
                int start = Math.max(0, s.length() - MAX_SAMPLES);
                for (int i = start; i < s.length(); i++) {
                    JSONArray r = s.optJSONArray(i);
                    if (r == null || r.length() < 4) continue;
                    times[head] = r.optLong(0);
                    battery[head] = (float) r.optDouble(1, 0);
                    temp[head] = (float) r.optDouble(2, 0);
                    charging[head] = r.optInt(3, 0) == 1;
                    head = (head + 1) % MAX_SAMPLES;
                    if (count < MAX_SAMPLES) count++;
                }
            }
            JSONObject p = o.optJSONObject("p");
            if (p != null) {
                Iterator<String> days = p.keys();
                while (days.hasNext()) {
                    String d = days.next();
                    JSONObject g = p.optJSONObject(d);
                    if (g == null) continue;
                    Map<String, Long> m = new HashMap<>();
                    Iterator<String> pk = g.keys();
                    while (pk.hasNext()) {
                        String k = pk.next();
                        m.put(k, g.optLong(k));
                    }
                    play.put(d, m);
                }
                while (play.size() > KEEP_DAYS) play.remove(play.firstKey());
            }
        } catch (Exception ignored) {
        }
    }

    private int last() {
        return (head - 1 + MAX_SAMPLES) % MAX_SAMPLES;
    }

    static String day(long ms) {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(ms));
    }
}
