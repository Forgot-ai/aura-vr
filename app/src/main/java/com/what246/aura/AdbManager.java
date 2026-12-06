package com.what246.aura;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.ssl.SSLSockets;
import android.provider.Settings;

import org.json.JSONObject;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

final class AdbManager {
    interface Listener {
        void onAdbState();
    }

    static final String CONNECT_TYPE = "_adb-tls-connect._tcp";
    static final String PAIR_TYPE = "_adb-tls-pairing._tcp";

    private static AdbManager instance;
    private final Context app;
    private final SharedPreferences prefs;
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private final Object connectLock = new Object();
    private volatile AdbConnection conn;
    private volatile String state = "off";
    private volatile String message = "Not connected";
    private AdbKey key;

    static synchronized AdbManager get(Context c) {
        if (instance == null) instance = new AdbManager(c.getApplicationContext());
        return instance;
    }

    private AdbManager(Context app) {
        this.app = app;
        this.prefs = app.getSharedPreferences("adb", Context.MODE_PRIVATE);
    }

    void addListener(Listener l) {
        if (!listeners.contains(l)) listeners.add(l);
    }

    void removeListener(Listener l) {
        listeners.remove(l);
    }

    private void setState(String s, String msg) {
        state = s;
        message = msg;
        for (Listener l : listeners) {
            try {
                l.onAdbState();
            } catch (Exception ignored) {
            }
        }
    }

    synchronized AdbKey key() throws Exception {
        if (key == null) key = AdbKey.loadOrCreate(new java.io.File(app.getFilesDir(), "adb"), "aura@quest");
        return key;
    }

    boolean isConnected() {
        AdbConnection c = conn;
        return c != null && !c.isClosed();
    }

    boolean isPaired() {
        return prefs.getBoolean("paired", false);
    }

    boolean shouldAutoConnect() {
        return isPaired() || prefs.getInt("lastPort", 0) > 0 || wirelessDebuggingOn();
    }

    JSONObject status() {
        JSONObject o = new JSONObject();
        try {
            AdbConnection c = conn;
            boolean up = c != null && !c.isClosed();
            o.put("state", up ? "connected" : state);
            o.put("message", up ? "Connected" : message);
            o.put("paired", isPaired());
            o.put("endpoint", up ? c.endpoint() : "");
            o.put("tls", up && c.usedTls);
            o.put("wirelessDebugging", wirelessDebuggingOn());
            o.put("canToggleWireless", canWriteSecureSettings());
        } catch (Exception ignored) {
        }
        return o;
    }

    boolean canWriteSecureSettings() {
        return app.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED;
    }

    boolean wirelessDebuggingOn() {
        try {
            return Settings.Global.getInt(app.getContentResolver(), "adb_wifi_enabled", 0) == 1;
        } catch (Exception e) {
            return false;
        }
    }

    boolean enableWirelessDebugging() {
        if (!canWriteSecureSettings()) return false;
        try {
            Settings.Global.putInt(app.getContentResolver(), "development_settings_enabled", 1);
            Settings.Global.putInt(app.getContentResolver(), "adb_wifi_enabled", 1);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    void connectAsync() {
        if (isConnected() || "connecting".equals(state)) return;
        Thread t = new Thread(() -> {
            try {
                connectBlocking();
            } catch (Exception ignored) {
            }
        }, "adb-connect");
        t.setDaemon(true);
        t.start();
    }

    AdbConnection connectBlocking() throws Exception {
        synchronized (connectLock) {
            AdbConnection existing = conn;
            if (existing != null && !existing.isClosed()) return existing;
            setState("connecting", "Connecting to ADB");
            AdbKey k = key();
            boolean paired = isPaired();
            if (paired && !wirelessDebuggingOn() && enableWirelessDebugging()) Thread.sleep(2500);
            int last = prefs.getInt("lastPort", 0);
            Exception lastError = null;
            boolean refusedKey = false;
            Set<Integer> tried = new LinkedHashSet<>();
            List<Integer> first = new ArrayList<>();
            if (last > 0) first.add(last);
            for (int round = 0; round < 2; round++) {
                List<Integer> ports = first;
                if (round == 1) {
                    ports = new ArrayList<>();
                    if (paired || wirelessDebuggingOn()) ports.addAll(discover(CONNECT_TYPE, 5000));
                    ports.add(5555);
                }
                for (int port : ports) {
                    if (!tried.add(port)) continue;
                    try {
                        AdbConnection c = AdbConnection.connect("127.0.0.1", port, k, 4000, 90000, () -> setState("approval", "Allow the debugging prompt inside the headset"));
                        adopt(c);
                        return c;
                    } catch (AdbConnection.AdbPairingRequiredException e) {
                        lastError = e;
                        refusedKey = true;
                    } catch (Exception e) {
                        lastError = e;
                    }
                }
            }
            if (refusedKey) {
                prefs.edit().putBoolean("paired", false).putInt("lastPort", 0).apply();
                setState("unpaired", lastError.getMessage());
                throw lastError;
            }
            String msg;
            if (!paired && !wirelessDebuggingOn()) msg = "Not paired yet. Run setup to pair Aura with wireless debugging.";
            else if (!wirelessDebuggingOn()) msg = "Wireless debugging is off. Turn it on in Developer options.";
            else msg = lastError == null ? "Could not reach ADB" : lastError.getMessage();
            setState(paired ? "error" : "unpaired", msg);
            throw lastError != null ? lastError : new IOException(msg);
        }
    }

    private void adopt(AdbConnection c) {
        conn = c;
        prefs.edit().putInt("lastPort", c.port()).apply();
        if (c.usedTls) prefs.edit().putBoolean("paired", true).apply();
        c.setCloseListener((closed, reason) -> {
            if (conn == closed) {
                conn = null;
                setState("off", reason == null ? "Disconnected" : "Connection lost");
            }
        });
        setState("connected", "Connected");
    }

    void disconnect() {
        AdbConnection c = conn;
        conn = null;
        if (c != null) c.close();
        setState("off", "Disconnected");
    }

    String pair(String code, int port) throws Exception {
        if (code == null || !code.trim().matches("\\d{6}")) throw new IOException("Enter the 6-digit pairing code");
        int p = port;
        if (p <= 0) {
            List<Integer> found = discover(PAIR_TYPE, 6000);
            if (found.isEmpty()) throw new IOException("No pairing service found. Keep the 'Pair device with pairing code' window open, or type the port.");
            p = found.get(0);
        }
        setState("connecting", "Pairing");
        String guid;
        try {
            guid = AdbPairing.pair("127.0.0.1", p, code.trim(), key(), (sock, label, len) -> SSLSockets.exportKeyingMaterial(sock, label, null, len));
        } catch (Exception e) {
            setState("unpaired", e.getMessage());
            throw e;
        }
        prefs.edit().putBoolean("paired", true).putInt("lastPort", 0).apply();
        disconnect();
        connectBlocking();
        return guid;
    }

    List<Integer> discover(String type, long timeoutMs) {
        final List<Integer> ports = Collections.synchronizedList(new ArrayList<>());
        final NsdManager nsd = (NsdManager) app.getSystemService(Context.NSD_SERVICE);
        if (nsd == null) return ports;
        final Set<String> local = localAddresses();
        final List<NsdServiceInfo> found = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch firstFound = new CountDownLatch(1);
        NsdManager.DiscoveryListener dl = new NsdManager.DiscoveryListener() {
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                firstFound.countDown();
            }

            public void onStopDiscoveryFailed(String serviceType, int errorCode) {
            }

            public void onDiscoveryStarted(String serviceType) {
            }

            public void onDiscoveryStopped(String serviceType) {
            }

            public void onServiceFound(NsdServiceInfo info) {
                found.add(info);
                firstFound.countDown();
            }

            public void onServiceLost(NsdServiceInfo info) {
            }
        };
        try {
            nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, dl);
        } catch (Exception e) {
            return ports;
        }
        try {
            firstFound.await(timeoutMs, TimeUnit.MILLISECONDS);
            Thread.sleep(600);
        } catch (InterruptedException ignored) {
        }
        try {
            nsd.stopServiceDiscovery(dl);
        } catch (Exception ignored) {
        }
        List<NsdServiceInfo> list;
        synchronized (found) {
            list = new ArrayList<>(found);
        }
        List<Integer> others = new ArrayList<>();
        for (NsdServiceInfo info : list) {
            final CountDownLatch done = new CountDownLatch(1);
            final NsdServiceInfo[] resolved = new NsdServiceInfo[1];
            try {
                nsd.resolveService(info, new NsdManager.ResolveListener() {
                    public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                        done.countDown();
                    }

                    public void onServiceResolved(NsdServiceInfo serviceInfo) {
                        resolved[0] = serviceInfo;
                        done.countDown();
                    }
                });
                done.await(3000, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
            }
            NsdServiceInfo r = resolved[0];
            if (r == null || r.getPort() <= 0) continue;
            InetAddress h = r.getHost();
            boolean mine = h == null || h.isLoopbackAddress() || local.contains(h.getHostAddress());
            if (mine) {
                if (!ports.contains(r.getPort())) ports.add(r.getPort());
            } else if (!others.contains(r.getPort())) {
                others.add(r.getPort());
            }
        }
        if (ports.isEmpty()) ports.addAll(others);
        return ports;
    }

    static Set<String> localAddresses() {
        Set<String> out = new LinkedHashSet<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InetAddress a : Collections.list(ni.getInetAddresses())) out.add(a.getHostAddress());
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    AdbConnection require() throws Exception {
        AdbConnection c = conn;
        if (c != null && !c.isClosed()) return c;
        return connectBlocking();
    }

    AdbConnection.ShellResult sh(String cmd, long timeoutMs) throws Exception {
        return require().shell(cmd, timeoutMs);
    }

    AdbConnection.ShellResult sh(String cmd) throws Exception {
        return sh(cmd, 60000);
    }

    String out(String cmd) throws Exception {
        AdbConnection.ShellResult r = sh(cmd, 60000);
        if (r.exitCode != 0) {
            String o = r.output.trim();
            throw new IOException(o.isEmpty() ? "Command failed (exit " + r.exitCode + ")" : o);
        }
        return r.output;
    }

    Closeable stream(String cmd, AdbConnection.ChunkListener l) throws Exception {
        return require().shellStream(cmd, l);
    }

    String deviceBanner() {
        AdbConnection c = conn;
        return c == null ? "" : c.deviceBanner;
    }

    static String q(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }
}
