package com.what246.aura;

import android.content.Context;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class WebServer {
    private final File root;
    private final boolean uploads;
    private final File uploadDir;
    private final int port;
    private final String password;
    private ServerSocket socket;
    private ExecutorService pool;
    private volatile boolean running;

    WebServer(Context c, JSONObject cfg) {
        this.root = new File(cfg.optString("root", Quest.SD));
        this.uploads = cfg.optBoolean("upload");
        this.uploadDir = new File(cfg.optString("uploadDir", Quest.SD + "/Uploaded"));
        this.port = cfg.optInt("port", 1987);
        this.password = cfg.optString("password", "");
    }

    void start() throws IOException {
        socket = new ServerSocket();
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress(port));
        pool = Executors.newFixedThreadPool(8);
        running = true;
        Thread t = new Thread(() -> {
            while (running) {
                try {
                    final Socket s = socket.accept();
                    try {
                        pool.execute(() -> handle(s));
                    } catch (RuntimeException rejected) {
                        try {
                            s.close();
                        } catch (IOException ignored) {
                        }
                    }
                } catch (IOException e) {
                    if (!running) break;
                }
            }
        }, "aura-http");
        t.setDaemon(true);
        t.start();
    }

    void stop() {
        running = false;
        try {
            if (socket != null) socket.close();
        } catch (IOException ignored) {
        }
        if (pool != null) pool.shutdownNow();
    }

    boolean isRunning() {
        return running && socket != null && !socket.isClosed();
    }

    int port() {
        return port;
    }

    private void handle(Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(60000);
            BufferedInputStream in = new BufferedInputStream(sock.getInputStream(), 65536);
            OutputStream out = sock.getOutputStream();
            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;
            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int c = line.indexOf(':');
                if (c > 0) headers.put(line.substring(0, c).trim().toLowerCase(Locale.US), line.substring(c + 1).trim());
            }
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0];
            String target = parts[1];
            String path = target;
            Map<String, String> query = new HashMap<>();
            int qi = target.indexOf('?');
            if (qi >= 0) {
                path = target.substring(0, qi);
                for (String kv : target.substring(qi + 1).split("&")) {
                    int e = kv.indexOf('=');
                    if (e > 0) query.put(dec(kv.substring(0, e)), dec(kv.substring(e + 1)));
                }
            }
            if (!password.isEmpty() && !authorized(headers.get("authorization"))) {
                send(out, 401, "text/plain; charset=utf-8", "Password required".getBytes(StandardCharsets.UTF_8), "WWW-Authenticate: Basic realm=\"Aura\"\r\n");
                return;
            }
            if (path.equals("/upload")) {
                if (!uploads) {
                    sendHtml(out, 403, page("Uploads are off", "<p class=muted>Turn on uploads in Aura to send files to this headset.</p>"));
                } else if (method.equals("POST")) {
                    receiveUpload(in, out, headers, query.get("dir"));
                } else {
                    sendHtml(out, 200, uploadPage());
                }
                return;
            }
            if (!method.equals("GET") && !method.equals("HEAD")) {
                send(out, 405, "text/plain", "Method not allowed".getBytes(StandardCharsets.UTF_8), "");
                return;
            }
            String rel = query.containsKey("p") ? query.get("p") : "/";
            File f = resolve(rel);
            if (f == null) {
                sendHtml(out, 403, page("Not allowed", "<p class=muted>That path is outside the shared folder.</p>"));
            } else if (!f.exists()) {
                sendHtml(out, 404, page("Not found", "<p class=muted>" + esc(rel) + " does not exist.</p>"));
            } else if (f.isDirectory()) {
                File[] list = f.listFiles();
                if (list == null) sendHtml(out, 500, page("No access", "<p class=muted>Aura cannot read this folder. Open Aura → Settings → Permissions and allow All files access.</p>"));
                else sendHtml(out, 200, listing(rel, f, list));
            } else {
                sendFile(out, f, headers.get("range"), method.equals("HEAD"));
            }
        } catch (Throwable ignored) {
        }
    }

    private boolean authorized(String header) {
        if (header == null || !header.startsWith("Basic ")) return false;
        try {
            String decoded = new String(Base64.getDecoder().decode(header.substring(6).trim()), StandardCharsets.UTF_8);
            int c = decoded.indexOf(':');
            String pw = c >= 0 ? decoded.substring(c + 1) : decoded;
            return java.security.MessageDigest.isEqual(pw.getBytes(StandardCharsets.UTF_8), password.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            return false;
        }
    }

    private File resolve(String rel) {
        try {
            String clean = rel.replace('\\', '/');
            File f = new File(root, clean);
            String rootPath = root.getCanonicalPath();
            String p = f.getCanonicalPath();
            if (!p.equals(rootPath) && !p.startsWith(rootPath + File.separator)) return null;
            return f;
        } catch (IOException e) {
            return null;
        }
    }

    private String relOf(File f) throws IOException {
        String rootPath = root.getCanonicalPath();
        String p = f.getCanonicalPath();
        if (p.equals(rootPath)) return "/";
        return p.substring(rootPath.length()).replace(File.separatorChar, '/');
    }

    private void sendFile(OutputStream out, File f, String range, boolean headOnly) throws IOException {
        long len = f.length();
        long start = 0, end = len - 1;
        boolean partial = false;
        if (range != null && range.startsWith("bytes=")) {
            String r = range.substring(6).split(",")[0].trim();
            int dash = r.indexOf('-');
            try {
                if (dash == 0) {
                    long suffix = Long.parseLong(r.substring(1));
                    start = Math.max(0, len - suffix);
                } else if (dash > 0) {
                    start = Long.parseLong(r.substring(0, dash));
                    if (dash < r.length() - 1) end = Math.min(len - 1, Long.parseLong(r.substring(dash + 1)));
                }
                partial = true;
            } catch (NumberFormatException ignored) {
            }
            if (start > end || start >= len) {
                send(out, 416, "text/plain", new byte[0], "Content-Range: bytes */" + len + "\r\n");
                return;
            }
        }
        long count = len == 0 ? 0 : end - start + 1;
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(partial ? "206 Partial Content" : "200 OK").append("\r\n");
        h.append("Content-Type: ").append(mime(f.getName())).append("\r\n");
        h.append("Content-Length: ").append(count).append("\r\n");
        h.append("Accept-Ranges: bytes\r\n");
        if (partial) h.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(len).append("\r\n");
        h.append("Content-Disposition: inline; filename*=UTF-8''").append(enc(f.getName())).append("\r\n");
        h.append("Connection: close\r\n\r\n");
        out.write(h.toString().getBytes(StandardCharsets.UTF_8));
        if (headOnly || count == 0) {
            out.flush();
            return;
        }
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(start);
            byte[] buf = new byte[262144];
            long left = count;
            while (left > 0) {
                int n = raf.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) break;
                out.write(buf, 0, n);
                left -= n;
            }
        }
        out.flush();
    }

    private void receiveUpload(BufferedInputStream in, OutputStream out, Map<String, String> headers, String dirParam) throws IOException {
        String ct = headers.get("content-type");
        String lenStr = headers.get("content-length");
        if (ct == null || !ct.toLowerCase(Locale.US).startsWith("multipart/form-data") || lenStr == null) {
            sendJson(out, 400, "{\"ok\":false,\"error\":\"Expected a multipart upload\"}");
            return;
        }
        String boundary = null;
        for (String p : ct.split(";")) {
            p = p.trim();
            if (p.toLowerCase(Locale.US).startsWith("boundary=")) boundary = p.substring(9).replace("\"", "");
        }
        if (boundary == null) {
            sendJson(out, 400, "{\"ok\":false,\"error\":\"Missing boundary\"}");
            return;
        }
        File dest = uploadDir;
        if (dirParam != null && !dirParam.trim().isEmpty()) {
            String d = dirParam.trim();
            dest = d.startsWith("/") ? new File(d) : new File(uploadDir, d);
        }
        String destPath = dest.getCanonicalPath();
        if (!destPath.startsWith(Quest.SD) && !destPath.startsWith("/sdcard")) {
            sendJson(out, 403, "{\"ok\":false,\"error\":\"Uploads must stay inside shared storage\"}");
            return;
        }
        if (!dest.exists() && !dest.mkdirs()) {
            sendJson(out, 500, "{\"ok\":false,\"error\":\"Cannot create folder. Allow All files access in Aura.\"}");
            return;
        }
        Multipart mp = new Multipart(new Limited(in, Long.parseLong(lenStr.trim())), boundary);
        StringBuilder saved = new StringBuilder();
        int count = 0;
        try {
            if (!mp.skipPreamble()) throw new IOException("Malformed upload");
            while (true) {
                Map<String, String> ph = mp.readHeaders();
                String disp = ph.get("content-disposition");
                String name = filename(disp);
                if (name == null) {
                    mp.copyBody(new ByteArrayOutputStream());
                } else {
                    String safe = new File(name.replace('\\', '/')).getName();
                    if (safe.isEmpty() || safe.equals(".") || safe.equals("..")) safe = "upload.bin";
                    File target = unique(new File(dest, safe));
                    try (FileOutputStream fos = new FileOutputStream(target)) {
                        mp.copyBody(fos);
                    }
                    count++;
                    if (saved.length() > 0) saved.append(", ");
                    saved.append(target.getName());
                }
                if (mp.atEnd()) break;
            }
        } catch (IOException e) {
            sendJson(out, 500, "{\"ok\":false,\"error\":" + JSONObject.quote(e.getMessage() == null ? "Upload failed" : e.getMessage()) + "}");
            return;
        }
        sendJson(out, 200, "{\"ok\":true,\"count\":" + count + ",\"saved\":" + JSONObject.quote(saved.toString()) + ",\"dir\":" + JSONObject.quote(destPath) + "}");
    }

    private static File unique(File f) {
        if (!f.exists()) return f;
        String n = f.getName();
        int dot = n.lastIndexOf('.');
        String base = dot > 0 ? n.substring(0, dot) : n;
        String ext = dot > 0 ? n.substring(dot) : "";
        for (int i = 1; i < 10000; i++) {
            File c = new File(f.getParentFile(), base + " (" + i + ")" + ext);
            if (!c.exists()) return c;
        }
        return f;
    }

    private static String filename(String disp) {
        if (disp == null) return null;
        int i = disp.indexOf("filename*=");
        if (i >= 0) {
            String v = disp.substring(i + 10).split(";")[0].trim();
            int q = v.indexOf("''");
            if (q >= 0) return dec(v.substring(q + 2));
        }
        i = disp.indexOf("filename=\"");
        if (i >= 0) {
            int end = disp.indexOf('"', i + 10);
            if (end > i) return disp.substring(i + 10, end);
        }
        return null;
    }

    static final class Limited extends InputStream {
        private final InputStream in;
        private long left;

        Limited(InputStream in, long left) {
            this.in = in;
            this.left = left;
        }

        @Override
        public int read() throws IOException {
            if (left <= 0) return -1;
            int b = in.read();
            if (b >= 0) left--;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (left <= 0) return -1;
            int n = in.read(b, off, (int) Math.min(len, left));
            if (n > 0) left -= n;
            return n;
        }
    }

    static final class Multipart {
        private final InputStream in;
        private final byte[] delim;
        private final byte[] first;
        private final byte[] buf = new byte[262144];
        private int start;
        private int end;
        private boolean eof;
        private boolean last;

        Multipart(InputStream in, String boundary) {
            this.in = in;
            this.delim = ("\r\n--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
            this.first = ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        }

        private boolean fill() throws IOException {
            if (eof) return false;
            if (start > 0) {
                System.arraycopy(buf, start, buf, 0, end - start);
                end -= start;
                start = 0;
            }
            if (end == buf.length) return true;
            int n = in.read(buf, end, buf.length - end);
            if (n < 0) {
                eof = true;
                return false;
            }
            end += n;
            return true;
        }

        private boolean ensure(int n) throws IOException {
            while (end - start < n) if (!fill()) return false;
            return true;
        }

        boolean skipPreamble() throws IOException {
            if (!ensure(first.length + 2)) return false;
            int idx = indexOf(first);
            while (idx < 0) {
                start = Math.max(start, end - first.length);
                if (!fill()) return false;
                idx = indexOf(first);
            }
            start = idx + first.length;
            return afterDelimiter();
        }

        private boolean afterDelimiter() throws IOException {
            if (!ensure(2)) {
                last = true;
                return true;
            }
            if (buf[start] == '-' && buf[start + 1] == '-') {
                last = true;
                start += 2;
                return true;
            }
            if (buf[start] == '\r' && buf[start + 1] == '\n') {
                start += 2;
                return true;
            }
            throw new IOException("Malformed upload");
        }

        Map<String, String> readHeaders() throws IOException {
            Map<String, String> h = new HashMap<>();
            while (true) {
                int idx;
                while ((idx = find((byte) '\r', (byte) '\n')) < 0) {
                    if (end - start >= buf.length - 1 || !fill()) throw new IOException("Malformed upload headers");
                }
                String line = new String(buf, start, idx - start, StandardCharsets.UTF_8);
                start = idx + 2;
                if (line.isEmpty()) return h;
                int c = line.indexOf(':');
                if (c > 0) h.put(line.substring(0, c).trim().toLowerCase(Locale.US), line.substring(c + 1).trim());
            }
        }

        void copyBody(OutputStream out) throws IOException {
            while (true) {
                int idx = indexOf(delim);
                if (idx >= 0) {
                    out.write(buf, start, idx - start);
                    start = idx + delim.length;
                    afterDelimiter();
                    return;
                }
                int safe = end - (delim.length - 1);
                if (safe > start) {
                    out.write(buf, start, safe - start);
                    start = safe;
                }
                if (!fill()) throw new IOException("Upload was cut off");
            }
        }

        boolean atEnd() {
            return last;
        }

        private int find(byte a, byte b) {
            for (int i = start; i < end - 1; i++) if (buf[i] == a && buf[i + 1] == b) return i;
            return -1;
        }

        private int indexOf(byte[] pat) {
            outer:
            for (int i = start; i <= end - pat.length; i++) {
                for (int j = 0; j < pat.length; j++) if (buf[i + j] != pat[j]) continue outer;
                return i;
            }
            return -1;
        }
    }

    private String listing(String rel, File dir, File[] list) throws IOException {
        Arrays.sort(list, (a, b) -> {
            if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
            return a.getName().compareToIgnoreCase(b.getName());
        });
        String here = relOf(dir);
        StringBuilder sb = new StringBuilder();
        sb.append("<div class=crumbs><a href=\"/?p=/\">Home</a>");
        String acc = "";
        for (String seg : here.split("/")) {
            if (seg.isEmpty()) continue;
            acc += "/" + seg;
            sb.append(" <span>/</span> <a href=\"/?p=").append(enc(acc)).append("\">").append(esc(seg)).append("</a>");
        }
        sb.append("</div>");
        if (uploads) sb.append("<a class=btn href=\"/upload?dir=").append(enc(new File(root, here).getAbsolutePath())).append("\">Upload here</a>");
        sb.append("<table><thead><tr><th>Name</th><th class=r>Size</th><th class=r>Modified</th></tr></thead><tbody>");
        if (!here.equals("/")) {
            String parent = here.substring(0, here.lastIndexOf('/'));
            sb.append("<tr><td><a class=dir href=\"/?p=").append(enc(parent.isEmpty() ? "/" : parent)).append("\">..</a></td><td></td><td></td></tr>");
        }
        SimpleDateFormat df = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
        for (File f : list) {
            if (f.getName().startsWith(".")) continue;
            String r = (here.equals("/") ? "" : here) + "/" + f.getName();
            sb.append("<tr><td><a class=").append(f.isDirectory() ? "dir" : "file").append(" href=\"/?p=").append(enc(r)).append("\"").append(f.isDirectory() ? "" : " download").append(">")
                    .append(esc(f.getName())).append(f.isDirectory() ? "/" : "").append("</a></td><td class=r>")
                    .append(f.isDirectory() ? "" : size(f.length())).append("</td><td class=r>").append(df.format(new Date(f.lastModified()))).append("</td></tr>");
        }
        sb.append("</tbody></table>");
        return page(here.equals("/") ? "Quest files" : here, sb.toString());
    }

    private String uploadPage() {
        String body = "<p class=muted>Files go to the folder below. It is created if it does not exist.</p>"
                + "<label>Folder<input id=dir value=\"" + esc(uploadDir.getAbsolutePath()) + "\"></label>"
                + "<div id=drop class=drop>Drop files here or <label class=pick>browse<input id=files type=file multiple hidden></label></div>"
                + "<div id=list></div>"
                + "<script>"
                + "var q=new URLSearchParams(location.search);if(q.get('dir'))document.getElementById('dir').value=q.get('dir');"
                + "function up(files){[].forEach.call(files,function(f){var row=document.createElement('div');row.className='row';row.innerHTML='<span></span><progress max=100 value=0></progress><b>0%</b>';row.firstChild.textContent=f.name;document.getElementById('list').appendChild(row);"
                + "var fd=new FormData();fd.append('file',f,f.name);var x=new XMLHttpRequest();x.open('POST','/upload?dir='+encodeURIComponent(document.getElementById('dir').value));"
                + "x.upload.onprogress=function(e){if(e.lengthComputable){var p=Math.round(e.loaded*100/e.total);row.children[1].value=p;row.children[2].textContent=p+'%';}};"
                + "x.onload=function(){var r={};try{r=JSON.parse(x.responseText)}catch(e){}row.children[2].textContent=r.ok?'Saved':'Failed: '+(r.error||x.status);row.className='row '+(r.ok?'ok':'bad');};"
                + "x.onerror=function(){row.children[2].textContent='Failed';row.className='row bad';};x.send(fd);});}"
                + "document.getElementById('files').onchange=function(e){up(e.target.files);e.target.value='';};"
                + "var d=document.getElementById('drop');d.ondragover=function(e){e.preventDefault();d.classList.add('over')};d.ondragleave=function(){d.classList.remove('over')};"
                + "d.ondrop=function(e){e.preventDefault();d.classList.remove('over');up(e.dataTransfer.files)};"
                + "</script>";
        return page("Upload to Quest", body);
    }

    private static String page(String title, String body) {
        return "<!doctype html><html><head><meta charset=utf-8><meta name=viewport content=\"width=device-width,initial-scale=1\"><title>" + esc(title) + " · Aura</title><style>"
                + ":root{color-scheme:dark;--bg:#0b0b12;--card:#151522;--line:#262638;--text:#ececf4;--muted:#9a9ab0;--acc:#8b5cf6}"
                + "*{box-sizing:border-box}body{margin:0;font:15px/1.5 system-ui,-apple-system,Segoe UI,Roboto,sans-serif;background:var(--bg);color:var(--text)}"
                + "header{display:flex;align-items:center;gap:10px;padding:16px 22px;border-bottom:1px solid var(--line)}header b{font-size:18px}header i{width:12px;height:12px;border-radius:50%;background:var(--acc);box-shadow:0 0 14px var(--acc)}"
                + "main{max-width:980px;margin:0 auto;padding:22px}h1{font-size:22px;margin:0 0 14px}a{color:#c4b5fd;text-decoration:none}a:hover{text-decoration:underline}"
                + ".crumbs{color:var(--muted);margin-bottom:14px}.crumbs span{opacity:.5}.muted{color:var(--muted)}"
                + "table{width:100%;border-collapse:collapse;background:var(--card);border:1px solid var(--line);border-radius:12px;overflow:hidden}th,td{padding:10px 14px;border-bottom:1px solid var(--line);text-align:left}th{color:var(--muted);font-weight:600;font-size:13px}.r{text-align:right;white-space:nowrap;color:var(--muted)}"
                + "a.dir{font-weight:600}a.dir:before{content:'\\1F4C1  '}a.file:before{content:'\\1F4C4  '}"
                + ".btn{display:inline-block;margin:0 0 14px;padding:8px 14px;border-radius:10px;background:var(--acc);color:#fff;font-weight:600}"
                + "label{display:block;margin:10px 0;color:var(--muted)}input:not([type=file]){display:block;width:100%;margin-top:6px;padding:10px 12px;border-radius:10px;border:1px solid var(--line);background:var(--card);color:var(--text);font:inherit}"
                + ".drop{margin:16px 0;padding:48px 20px;border:2px dashed var(--line);border-radius:16px;text-align:center;color:var(--muted)}.drop.over{border-color:var(--acc);color:var(--text)}.pick{display:inline;color:#c4b5fd;cursor:pointer;margin:0}"
                + ".row{display:grid;grid-template-columns:1fr 160px 110px;gap:12px;align-items:center;padding:8px 12px;background:var(--card);border:1px solid var(--line);border-radius:10px;margin:6px 0}.row span{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}.row.ok b{color:#4ade80}.row.bad b{color:#f87171}progress{width:100%}"
                + "</style></head><body><header><i></i><b>Aura</b><span class=muted>file sharing</span></header><main><h1>" + esc(title) + "</h1>" + body + "</main></body></html>";
    }

    private static void sendHtml(OutputStream out, int code, String html) throws IOException {
        send(out, code, "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8), "");
    }

    private static void sendJson(OutputStream out, int code, String json) throws IOException {
        send(out, code, "application/json", json.getBytes(StandardCharsets.UTF_8), "");
    }

    private static void send(OutputStream out, int code, String type, byte[] body, String extra) throws IOException {
        String status;
        switch (code) {
            case 200: status = "OK"; break;
            case 400: status = "Bad Request"; break;
            case 401: status = "Unauthorized"; break;
            case 403: status = "Forbidden"; break;
            case 404: status = "Not Found"; break;
            case 405: status = "Method Not Allowed"; break;
            case 416: status = "Range Not Satisfiable"; break;
            default: status = "Error";
        }
        String h = "HTTP/1.1 " + code + " " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length + "\r\nCache-Control: no-store\r\n" + extra + "Connection: close\r\n\r\n";
        out.write(h.getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 16384) throw new IOException("header too long");
        }
        if (c < 0 && b.size() == 0) return null;
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String mime(String name) {
        String n = name.toLowerCase(Locale.US);
        if (n.endsWith(".mp4") || n.endsWith(".m4v")) return "video/mp4";
        if (n.endsWith(".webm")) return "video/webm";
        if (n.endsWith(".mkv")) return "video/x-matroska";
        if (n.endsWith(".mov")) return "video/quicktime";
        if (n.endsWith(".mp3")) return "audio/mpeg";
        if (n.endsWith(".m4a") || n.endsWith(".aac")) return "audio/mp4";
        if (n.endsWith(".wav")) return "audio/wav";
        if (n.endsWith(".ogg")) return "audio/ogg";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".txt") || n.endsWith(".log") || n.endsWith(".html") || n.endsWith(".htm") || n.endsWith(".js") || n.endsWith(".css") || n.endsWith(".bat") || n.endsWith(".ini") || n.endsWith(".cfg")) return "text/plain; charset=utf-8";
        if (n.endsWith(".json")) return "application/json";
        if (n.endsWith(".pdf")) return "application/pdf";
        if (n.endsWith(".apk")) return "application/vnd.android.package-archive";
        if (n.endsWith(".zip")) return "application/zip";
        return "application/octet-stream";
    }

    private static String size(long b) {
        if (b < 1024) return b + " B";
        double v = b;
        String[] u = {"KB", "MB", "GB", "TB"};
        int i = -1;
        do {
            v /= 1024;
            i++;
        } while (v >= 1024 && i < u.length - 1);
        return String.format(Locale.US, v >= 100 ? "%.0f %s" : "%.1f %s", v, u[i]);
    }

    static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return s;
        }
    }

    static String dec(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }
}
