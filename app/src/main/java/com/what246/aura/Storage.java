package com.what246.aura;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

final class Storage {
    static final long BIG_BYTES = 100L * 1024 * 1024;
    static final int MAX_LIST = 300;
    static final int MAX_VISIT = 200000;

    private static final String[] VIDEO = {".mp4", ".mov", ".m4v", ".webm", ".mkv"};
    private static final String[] IMAGE = {".png", ".jpg", ".jpeg", ".webp"};
    private static final String[] APK = {".apk", ".apks", ".xapk"};

    static final class Entry {
        final String path;
        final String name;
        final long size;
        final long modified;

        Entry(File f) {
            path = f.getAbsolutePath();
            name = f.getName();
            size = f.length();
            modified = f.lastModified();
        }
    }

    private Storage() {
    }

    static JSONObject scan(File root) throws Exception {
        if (!root.isDirectory()) throw new IOException("Storage is not available right now");
        if (root.listFiles() == null) throw new IOException("Aura needs the \"Access all files\" permission to look through storage. Fix it in Settings → Permissions.");
        Set<String> seen = new HashSet<>();
        JSONArray cats = new JSONArray();
        cats.put(category("rec", "Screen recordings", "Videos the Quest recorder saved.", walk(new File(root, "Oculus/VideoShots"), 3, VIDEO, 0, null), seen));
        cats.put(category("shot", "Screenshots", "Pictures the Quest saved.", walk(new File(root, "Oculus/Screenshots"), 3, IMAGE, 0, null), seen));
        cats.put(category("aura", "Videos made in Video lab", "Edited copies. Your originals are kept separately.", walk(new File(root, "Aura/Videos"), 2, null, 0, null), seen));
        cats.put(category("apk", "Downloaded app files", "APK files left over after installing apps.", walk(new File(root, "Download"), 4, APK, 0, null), seen));
        File android = new File(root, "Android");
        List<Entry> big = walk(root, 8, null, BIG_BYTES, android);
        List<Entry> bigLeft = new ArrayList<>();
        for (Entry e : big) if (!seen.contains(e.path)) bigLeft.add(e);
        cats.put(category("big", "Other big files", "Files over 100 MB anywhere else. Game data is never listed.", bigLeft, seen));
        JSONObject o = new JSONObject();
        o.put("categories", cats);
        o.put("free", root.getUsableSpace());
        o.put("total", root.getTotalSpace());
        o.put("backups", dirSize(new File(root, "Aura/Backups"), 6));
        o.put("scanned", System.currentTimeMillis());
        return o;
    }

    private static JSONObject category(String id, String label, String desc, List<Entry> files, Set<String> seen) throws Exception {
        Collections.sort(files, (a, b) -> Long.compare(b.size, a.size));
        long total = 0;
        JSONArray list = new JSONArray();
        for (Entry e : files) {
            total += e.size;
            seen.add(e.path);
            if (list.length() < MAX_LIST) {
                JSONObject f = new JSONObject();
                f.put("path", e.path);
                f.put("name", e.name);
                f.put("size", e.size);
                f.put("modified", e.modified);
                list.put(f);
            }
        }
        JSONObject c = new JSONObject();
        c.put("id", id);
        c.put("label", label);
        c.put("desc", desc);
        c.put("bytes", total);
        c.put("count", files.size());
        c.put("files", list);
        return c;
    }

    static List<Entry> walk(File dir, int depth, String[] exts, long minSize, File skip) {
        List<Entry> out = new ArrayList<>();
        int[] budget = {MAX_VISIT};
        walk(dir, depth, exts, minSize, skip, out, budget);
        return out;
    }

    private static void walk(File dir, int depth, String[] exts, long minSize, File skip, List<Entry> out, int[] budget) {
        if (depth < 0 || budget[0] <= 0) return;
        if (skip != null && dir.getAbsolutePath().equals(skip.getAbsolutePath())) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            if (--budget[0] <= 0) return;
            if (Files.isSymbolicLink(f.toPath())) continue;
            if (f.isDirectory()) {
                walk(f, depth - 1, exts, minSize, skip, out, budget);
            } else if (f.isFile()) {
                if (exts != null && !matches(f.getName(), exts)) continue;
                if (f.length() < minSize) continue;
                out.add(new Entry(f));
            }
        }
    }

    private static boolean matches(String name, String[] exts) {
        String n = name.toLowerCase(Locale.US);
        for (String e : exts) if (n.endsWith(e)) return true;
        return false;
    }

    static long dirSize(File dir, int depth) {
        long total = 0;
        for (Entry e : walk(dir, depth, null, 0, null)) total += e.size;
        return total;
    }

    static boolean allowed(File root, File f) {
        try {
            String r = root.getCanonicalPath();
            String p = f.getCanonicalPath();
            if (!p.startsWith(r + File.separator)) return false;
            String rel = p.substring(r.length() + 1);
            String low = rel.toLowerCase(Locale.US);
            if (low.equals("android") || low.startsWith("android" + File.separator)) return false;
            return f.isFile();
        } catch (IOException e) {
            return false;
        }
    }

    static JSONObject delete(File root, List<String> paths, List<String> failedOut) throws Exception {
        long freed = 0;
        int deleted = 0;
        JSONArray failed = new JSONArray();
        for (String p : paths) {
            File f = new File(p);
            if (!allowed(root, f)) {
                failed.put(p);
                continue;
            }
            long size = f.length();
            if (f.delete()) {
                freed += size;
                deleted++;
            } else {
                failed.put(p);
                if (failedOut != null) failedOut.add(p);
            }
        }
        JSONObject o = new JSONObject();
        o.put("deleted", deleted);
        o.put("freed", freed);
        o.put("failed", failed);
        return o;
    }
}
