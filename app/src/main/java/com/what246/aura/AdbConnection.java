package com.what246.aura;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLSocket;

final class AdbConnection implements Closeable {
    static final int A_CNXN = 0x4e584e43;
    static final int A_AUTH = 0x48545541;
    static final int A_OPEN = 0x4e45504f;
    static final int A_OKAY = 0x59414b4f;
    static final int A_CLSE = 0x45534c43;
    static final int A_WRTE = 0x45545257;
    static final int A_STLS = 0x534c5453;
    static final int VERSION = 0x01000001;
    static final int STLS_VERSION = 0x01000000;
    static final int MAX_PAYLOAD = 1024 * 1024;

    interface AuthListener {
        void onWaitingForApproval();
    }

    interface CloseListener {
        void onClosed(AdbConnection connection, Exception reason);
    }

    static final class ShellResult {
        final int exitCode;
        final String output;

        ShellResult(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output;
        }
    }

    interface ChunkListener {
        void onChunk(String text);

        void onEnd(int exitCode);
    }

    private final String host;
    private final int port;
    private final AdbKey key;
    private Socket rawSocket;
    private Socket socket;
    private DataInputStream in;
    private OutputStream out;
    private final Object writeLock = new Object();
    private final Map<Integer, Stream> streams = new ConcurrentHashMap<>();
    private final AtomicInteger nextLocalId = new AtomicInteger(1);
    private volatile boolean closed;
    private volatile int maxData = 4096;
    private volatile CloseListener closeListener;
    private Thread reader;
    String deviceBanner = "";
    final Set<String> features = new HashSet<>();
    boolean usedTls;

    private AdbConnection(String host, int port, AdbKey key) {
        this.host = host;
        this.port = port;
        this.key = key;
    }

    static AdbConnection connect(String host, int port, AdbKey key, int connectTimeoutMs, int approvalTimeoutMs, AuthListener authListener) throws Exception {
        AdbConnection c = new AdbConnection(host, port, key);
        try {
            c.handshake(connectTimeoutMs, approvalTimeoutMs, authListener);
        } catch (Exception e) {
            c.closeQuietly();
            throw e;
        }
        return c;
    }

    String endpoint() {
        return host + ":" + port;
    }

    int port() {
        return port;
    }

    void setCloseListener(CloseListener l) {
        closeListener = l;
    }

    boolean isClosed() {
        return closed;
    }

    private void handshake(int connectTimeoutMs, int approvalTimeoutMs, AuthListener authListener) throws Exception {
        rawSocket = new Socket();
        rawSocket.setTcpNoDelay(true);
        rawSocket.connect(new InetSocketAddress(host, port), connectTimeoutMs);
        rawSocket.setSoTimeout(connectTimeoutMs);
        socket = rawSocket;
        in = new DataInputStream(rawSocket.getInputStream());
        out = rawSocket.getOutputStream();
        String banner = "host::features=shell_v2,cmd,stat_v2\0";
        writePacket(A_CNXN, VERSION, MAX_PAYLOAD, banner.getBytes(StandardCharsets.UTF_8));
        boolean sentSignature = false;
        boolean sentPublicKey = false;
        while (true) {
            Packet p;
            try {
                p = readPacket();
            } catch (SocketTimeoutException e) {
                if (sentPublicKey) throw new IOException("Approval timed out. Put the headset on and allow debugging.");
                throw new IOException("ADB did not answer on " + endpoint());
            } catch (IOException e) {
                if (usedTls) throw new AdbPairingRequiredException("The headset refused this key. Pair Aura again with a new code.");
                throw new IOException("ADB closed the connection on " + endpoint() + (e.getMessage() == null ? "" : " (" + e.getMessage() + ")"));
            }
            if (p.command == A_STLS) {
                writePacket(A_STLS, STLS_VERSION, 0, new byte[0]);
                SSLSocket ssl = (SSLSocket) key.sslContext().getSocketFactory().createSocket(rawSocket, host, port, true);
                ssl.setEnabledProtocols(new String[]{"TLSv1.3"});
                ssl.setUseClientMode(true);
                ssl.setSoTimeout(connectTimeoutMs);
                try {
                    ssl.startHandshake();
                } catch (IOException e) {
                    throw new AdbPairingRequiredException("This headset has not paired with Aura yet (" + e.getMessage() + ")");
                }
                socket = ssl;
                in = new DataInputStream(ssl.getInputStream());
                out = ssl.getOutputStream();
                usedTls = true;
            } else if (p.command == A_AUTH) {
                if (p.arg0 != 1) throw new IOException("Unexpected AUTH type " + p.arg0);
                if (!sentSignature) {
                    writePacket(A_AUTH, 2, 0, key.signToken(p.data));
                    sentSignature = true;
                } else if (!sentPublicKey) {
                    byte[] pk = key.adbPublicKeyString().getBytes(StandardCharsets.UTF_8);
                    byte[] withNul = new byte[pk.length + 1];
                    System.arraycopy(pk, 0, withNul, 0, pk.length);
                    writePacket(A_AUTH, 3, 0, withNul);
                    sentPublicKey = true;
                    socket.setSoTimeout(approvalTimeoutMs);
                    if (authListener != null) authListener.onWaitingForApproval();
                } else {
                    throw new IOException("ADB authorization was rejected");
                }
            } else if (p.command == A_CNXN) {
                maxData = Math.max(256, Math.min(p.arg1, MAX_PAYLOAD));
                deviceBanner = new String(p.data, StandardCharsets.UTF_8);
                int fi = deviceBanner.indexOf("features=");
                if (fi >= 0) {
                    String f = deviceBanner.substring(fi + 9);
                    int end = f.indexOf(';');
                    if (end >= 0) f = f.substring(0, end);
                    for (String s : f.split(",")) features.add(s.trim().replace("\0", ""));
                }
                break;
            } else {
                throw new IOException("Unexpected packet during handshake: " + Integer.toHexString(p.command));
            }
        }
        socket.setSoTimeout(0);
        reader = new Thread(this::readLoop, "adb-reader-" + port);
        reader.setDaemon(true);
        reader.start();
    }

    static final class AdbPairingRequiredException extends IOException {
        AdbPairingRequiredException(String msg) {
            super(msg);
        }
    }

    private static final class Packet {
        int command;
        int arg0;
        int arg1;
        byte[] data;
    }

    private Packet readPacket() throws IOException {
        byte[] header = new byte[24];
        in.readFully(header);
        ByteBuffer bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        Packet p = new Packet();
        p.command = bb.getInt();
        p.arg0 = bb.getInt();
        p.arg1 = bb.getInt();
        int len = bb.getInt();
        bb.getInt();
        int magic = bb.getInt();
        if (magic != (p.command ^ 0xffffffff)) throw new IOException("Bad ADB packet magic");
        if (len < 0 || len > MAX_PAYLOAD * 2) throw new IOException("Bad ADB payload length " + len);
        p.data = new byte[len];
        if (len > 0) in.readFully(p.data);
        return p;
    }

    private void writePacket(int command, int arg0, int arg1, byte[] data) throws IOException {
        int len = data == null ? 0 : data.length;
        int sum = 0;
        for (int i = 0; i < len; i++) sum += data[i] & 0xff;
        ByteBuffer bb = ByteBuffer.allocate(24 + len).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(command).putInt(arg0).putInt(arg1).putInt(len).putInt(sum).putInt(command ^ 0xffffffff);
        if (len > 0) bb.put(data);
        synchronized (writeLock) {
            out.write(bb.array());
            out.flush();
        }
    }

    private void readLoop() {
        Exception reason = null;
        try {
            while (!closed) {
                Packet p = readPacket();
                Stream s;
                switch (p.command) {
                    case A_OKAY:
                        s = streams.get(p.arg1);
                        if (s != null) s.onOkay(p.arg0);
                        break;
                    case A_WRTE:
                        s = streams.get(p.arg1);
                        if (s != null) {
                            s.onData(p.data);
                            writePacket(A_OKAY, s.localId, s.remoteId, null);
                        } else {
                            writePacket(A_CLSE, 0, p.arg0, null);
                        }
                        break;
                    case A_CLSE:
                        s = streams.get(p.arg1);
                        if (s != null) s.onRemoteClose();
                        break;
                    default:
                        break;
                }
            }
        } catch (EOFException e) {
            reason = new IOException("ADB connection closed");
        } catch (Exception e) {
            reason = e;
        }
        shutdown(reason);
    }

    private void shutdown(Exception reason) {
        boolean wasClosed = closed;
        closed = true;
        for (Stream s : streams.values()) s.onRemoteClose();
        streams.clear();
        closeQuietly();
        CloseListener l = closeListener;
        if (!wasClosed && l != null) l.onClosed(this, reason);
    }

    private void closeQuietly() {
        try {
            if (socket != null) socket.close();
        } catch (IOException ignored) {
        }
        try {
            if (rawSocket != null) rawSocket.close();
        } catch (IOException ignored) {
        }
    }

    @Override
    public void close() {
        if (closed) return;
        shutdown(null);
    }

    final class Stream implements Closeable {
        final int localId;
        volatile int remoteId;
        private final Semaphore ready = new Semaphore(0);
        private final Semaphore writable = new Semaphore(0);
        private final LinkedBlockingQueue<byte[]> incoming = new LinkedBlockingQueue<>();
        private volatile boolean remoteClosed;
        private volatile boolean opened;
        private byte[] current;
        private int currentPos;
        private static final int MAX_QUEUED = 512;

        Stream(int localId) {
            this.localId = localId;
        }

        void onOkay(int remote) {
            if (!opened) {
                remoteId = remote;
                opened = true;
                ready.release();
            } else {
                writable.release();
            }
        }

        void onData(byte[] data) {
            if (data.length > 0) incoming.offer(data);
        }

        void onRemoteClose() {
            remoteClosed = true;
            ready.release();
            writable.release(1000);
            incoming.offer(new byte[0]);
            streams.remove(localId);
        }

        boolean awaitOpen(long timeoutMs) throws InterruptedException {
            if (!ready.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS)) return false;
            return opened && !remoteClosed;
        }

        void write(byte[] data) throws IOException {
            int off = 0;
            while (off < data.length) {
                if (remoteClosed || closed) throw new IOException("stream closed");
                int n = Math.min(maxData, data.length - off);
                byte[] chunk = new byte[n];
                System.arraycopy(data, off, chunk, 0, n);
                writePacket(A_WRTE, localId, remoteId, chunk);
                try {
                    if (!writable.tryAcquire(30, TimeUnit.SECONDS)) throw new IOException("write timed out");
                } catch (InterruptedException e) {
                    throw new IOException("interrupted");
                }
                off += n;
            }
        }

        int read(byte[] buf, int off, int len, long timeoutMs) throws IOException {
            try {
                if (current == null || currentPos >= current.length) {
                    byte[] next = timeoutMs < 0 ? incoming.take() : incoming.poll(timeoutMs, TimeUnit.MILLISECONDS);
                    if (next == null) return 0;
                    if (next.length == 0) {
                        incoming.offer(next);
                        return -1;
                    }
                    current = next;
                    currentPos = 0;
                }
                int n = Math.min(len, current.length - currentPos);
                System.arraycopy(current, currentPos, buf, off, n);
                currentPos += n;
                return n;
            } catch (InterruptedException e) {
                throw new IOException("interrupted");
            }
        }

        byte[] readAll(long deadline) throws IOException {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            while (true) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) throw new IOException("command timed out");
                int n = read(buf, 0, buf.length, Math.min(left, 1000));
                if (n < 0) break;
                if (n > 0) bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        }

        boolean isOpen() {
            return opened && !remoteClosed && !closed;
        }

        @Override
        public void close() {
            if (!remoteClosed && opened && !closed) {
                try {
                    writePacket(A_CLSE, localId, remoteId, null);
                } catch (IOException ignored) {
                }
            }
            remoteClosed = true;
            streams.remove(localId);
            incoming.offer(new byte[0]);
        }
    }

    Stream open(String service, long timeoutMs) throws IOException {
        if (closed) throw new IOException("ADB is not connected");
        int id = nextLocalId.getAndIncrement();
        Stream s = new Stream(id);
        streams.put(id, s);
        byte[] name = (service + "\0").getBytes(StandardCharsets.UTF_8);
        if (name.length > maxData) {
            streams.remove(id);
            throw new IOException("command is too long");
        }
        writePacket(A_OPEN, id, 0, name);
        try {
            if (!s.awaitOpen(timeoutMs)) {
                streams.remove(id);
                throw new IOException("ADB refused service " + service.split(":")[0]);
            }
        } catch (InterruptedException e) {
            throw new IOException("interrupted");
        }
        return s;
    }

    boolean supportsShellV2() {
        return features.contains("shell_v2");
    }

    ShellResult shell(String command, long timeoutMs) throws IOException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        if (supportsShellV2()) {
            Stream s = open("shell,v2,raw:" + command, 15000);
            try {
                ByteArrayOutputStream text = new ByteArrayOutputStream();
                int exit = parseV2(s, deadline, text, null);
                return new ShellResult(exit, new String(text.toByteArray(), StandardCharsets.UTF_8));
            } finally {
                s.close();
            }
        }
        String marker = "__AURA_EXIT_" + Long.toHexString(System.nanoTime()) + "__";
        Stream s = open("shell:" + command + " ; echo \"" + marker + "$?\"", 15000);
        try {
            String all = new String(s.readAll(deadline), StandardCharsets.UTF_8);
            int idx = all.lastIndexOf(marker);
            if (idx < 0) return new ShellResult(-1, all);
            int code;
            try {
                code = Integer.parseInt(all.substring(idx + marker.length()).trim());
            } catch (NumberFormatException e) {
                code = -1;
            }
            String body = all.substring(0, idx);
            if (body.endsWith("\n")) body = body.substring(0, body.length() - 1);
            return new ShellResult(code, body);
        } finally {
            s.close();
        }
    }

    private int parseV2(Stream s, long deadline, ByteArrayOutputStream text, ChunkListener listener) throws IOException {
        ByteArrayOutputStream pending = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int exit = -1;
        boolean done = false;
        while (!done) {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) throw new IOException("command timed out");
            int n = s.read(buf, 0, buf.length, Math.min(left, 1000));
            if (n < 0) break;
            if (n == 0) continue;
            pending.write(buf, 0, n);
            byte[] all = pending.toByteArray();
            int pos = 0;
            while (all.length - pos >= 5) {
                int id = all[pos] & 0xff;
                int len = (all[pos + 1] & 0xff) | ((all[pos + 2] & 0xff) << 8) | ((all[pos + 3] & 0xff) << 16) | ((all[pos + 4] & 0xff) << 24);
                if (len < 0 || all.length - pos - 5 < len) break;
                if (id == 1 || id == 2) {
                    if (text != null) text.write(all, pos + 5, len);
                    if (listener != null) listener.onChunk(new String(all, pos + 5, len, StandardCharsets.UTF_8));
                } else if (id == 3) {
                    exit = len > 0 ? all[pos + 5] & 0xff : 0;
                    done = true;
                }
                pos += 5 + len;
            }
            pending.reset();
            pending.write(all, pos, all.length - pos);
        }
        return exit;
    }

    Closeable shellStream(final String command, final ChunkListener listener) throws IOException {
        final boolean v2 = supportsShellV2();
        final Stream s = open((v2 ? "shell,v2,raw:" : "shell:") + command, 15000);
        Thread t = new Thread(() -> {
            int exit = -1;
            try {
                if (v2) {
                    exit = parseV2(s, Long.MAX_VALUE, null, listener);
                } else {
                    byte[] buf = new byte[8192];
                    while (true) {
                        int n = s.read(buf, 0, buf.length, -1);
                        if (n < 0) break;
                        if (n > 0) listener.onChunk(new String(buf, 0, n, StandardCharsets.UTF_8));
                    }
                    exit = 0;
                }
            } catch (IOException ignored) {
            } finally {
                s.close();
                listener.onEnd(exit);
            }
        }, "adb-stream");
        t.setDaemon(true);
        t.start();
        return s;
    }

    String service(String name, long timeoutMs) throws IOException {
        Stream s = open(name, 15000);
        try {
            return new String(s.readAll(System.currentTimeMillis() + timeoutMs), StandardCharsets.UTF_8);
        } finally {
            s.close();
        }
    }
}
