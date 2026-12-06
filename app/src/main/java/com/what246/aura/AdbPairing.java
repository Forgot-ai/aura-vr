package com.what246.aura;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLSocket;

final class AdbPairing {
    static final String EXPORT_LABEL = "adb-label\0";
    private static final int PEER_INFO_SIZE = 8192;
    private static final int TYPE_SPAKE2 = 0;
    private static final int TYPE_PEER_INFO = 1;

    interface KeyExporter {
        byte[] export(SSLSocket socket, String label, int length) throws Exception;
    }

    static String pair(String host, int port, String code, AdbKey key, KeyExporter exporter) throws Exception {
        Socket raw = new Socket();
        raw.setTcpNoDelay(true);
        raw.connect(new InetSocketAddress(host, port), 8000);
        raw.setSoTimeout(15000);
        SSLSocket ssl = null;
        try {
            ssl = (SSLSocket) key.sslContext().getSocketFactory().createSocket(raw, host, port, true);
            ssl.setEnabledProtocols(new String[]{"TLSv1.3"});
            ssl.setUseClientMode(true);
            ssl.startHandshake();
            byte[] ekm = exporter.export(ssl, EXPORT_LABEL, 64);
            if (ekm == null || ekm.length != 64) throw new IOException("TLS key export failed");
            byte[] codeBytes = code.trim().getBytes(StandardCharsets.UTF_8);
            byte[] password = new byte[codeBytes.length + ekm.length];
            System.arraycopy(codeBytes, 0, password, 0, codeBytes.length);
            System.arraycopy(ekm, 0, password, codeBytes.length, ekm.length);
            Spake2 spake = new Spake2(true, "adb pair client\0".getBytes(StandardCharsets.UTF_8), "adb pair server\0".getBytes(StandardCharsets.UTF_8));
            byte[] myMsg = spake.generateMessage(password);
            DataInputStream in = new DataInputStream(ssl.getInputStream());
            OutputStream out = ssl.getOutputStream();
            writePacket(out, TYPE_SPAKE2, myMsg);
            byte[] theirMsg = readPacket(in, TYPE_SPAKE2);
            byte[] keyMaterial;
            try {
                keyMaterial = spake.processMessage(theirMsg);
            } catch (Exception e) {
                throw new IOException("Pairing failed: the headset sent an invalid key");
            }
            byte[] aesKey = hkdf(keyMaterial, "adb pairing_auth aes-128-gcm key".getBytes(StandardCharsets.US_ASCII), 16);
            byte[] info = new byte[PEER_INFO_SIZE];
            info[0] = 0;
            byte[] pub = key.adbPublicKeyString().getBytes(StandardCharsets.UTF_8);
            System.arraycopy(pub, 0, info, 1, Math.min(pub.length, PEER_INFO_SIZE - 2));
            writePacket(out, TYPE_PEER_INFO, gcm(Cipher.ENCRYPT_MODE, aesKey, 0, info));
            byte[] reply;
            try {
                reply = readPacket(in, TYPE_PEER_INFO);
            } catch (IOException e) {
                throw new IOException("Wrong pairing code, or the code expired. Get a new code and try again.");
            }
            byte[] theirInfo;
            try {
                theirInfo = gcm(Cipher.DECRYPT_MODE, aesKey, 0, reply);
            } catch (Exception e) {
                throw new IOException("Wrong pairing code. Check the 6-digit code and try again.");
            }
            if (theirInfo.length != PEER_INFO_SIZE) throw new IOException("Unexpected pairing reply");
            int end = 1;
            while (end < theirInfo.length && theirInfo[end] != 0) end++;
            return new String(theirInfo, 1, end - 1, StandardCharsets.UTF_8);
        } finally {
            try {
                if (ssl != null) ssl.close();
            } catch (IOException ignored) {
            }
            try {
                raw.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void writePacket(OutputStream out, int type, byte[] payload) throws IOException {
        ByteBuffer bb = ByteBuffer.allocate(6 + payload.length).order(ByteOrder.BIG_ENDIAN);
        bb.put((byte) 1).put((byte) type).putInt(payload.length).put(payload);
        out.write(bb.array());
        out.flush();
    }

    private static byte[] readPacket(DataInputStream in, int expectedType) throws IOException {
        int version = in.readUnsignedByte();
        int type = in.readUnsignedByte();
        int len = in.readInt();
        if (version != 1) throw new IOException("Unsupported pairing version " + version);
        if (type != expectedType) throw new IOException("Unexpected pairing packet " + type);
        if (len <= 0 || len > PEER_INFO_SIZE * 2) throw new IOException("Bad pairing packet size " + len);
        byte[] data = new byte[len];
        in.readFully(data);
        return data;
    }

    static byte[] hkdf(byte[] ikm, byte[] info, int length) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(new byte[32], "HmacSHA256"));
        byte[] prk = mac.doFinal(ikm);
        mac.init(new SecretKeySpec(prk, "HmacSHA256"));
        byte[] out = new byte[length];
        byte[] t = new byte[0];
        int pos = 0;
        int counter = 1;
        while (pos < length) {
            mac.update(t);
            mac.update(info);
            mac.update((byte) counter++);
            t = mac.doFinal();
            int n = Math.min(t.length, length - pos);
            System.arraycopy(t, 0, out, pos, n);
            pos += n;
        }
        return out;
    }

    static byte[] gcm(int mode, byte[] key, long sequence, byte[] data) throws Exception {
        byte[] nonce = new byte[12];
        for (int i = 0; i < 8; i++) nonce[i] = (byte) (sequence >>> (8 * i));
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        return c.doFinal(data);
    }
}
