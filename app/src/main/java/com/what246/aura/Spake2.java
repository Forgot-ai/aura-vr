package com.what246.aura;

import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.SecureRandom;

final class Spake2 {
    static final BigInteger P = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19));
    static final BigInteger L = BigInteger.ONE.shiftLeft(252).add(new BigInteger("27742317777372353535851937790883648493"));
    static final BigInteger D = BigInteger.valueOf(-121665).multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P);
    static final BigInteger SQRT_M1 = BigInteger.valueOf(2).modPow(P.subtract(BigInteger.ONE).shiftRight(2), P);
    static final Pt IDENTITY = new Pt(BigInteger.ZERO, BigInteger.ONE);
    static final Pt BASE;
    static final Pt M;
    static final Pt N;

    static {
        BigInteger by = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P);
        byte[] enc = toLe(by);
        BASE = decode(enc);
        M = decode(hex("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e"));
        N = decode(hex("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778"));
    }

    static final class Pt {
        final BigInteger x;
        final BigInteger y;

        Pt(BigInteger x, BigInteger y) {
            this.x = x;
            this.y = y;
        }
    }

    private final boolean alice;
    private final byte[] myName;
    private final byte[] theirName;
    private BigInteger privateKey;
    private BigInteger passwordScalar;
    private byte[] passwordHash;
    private byte[] myMsg;

    Spake2(boolean alice, byte[] myName, byte[] theirName) {
        this.alice = alice;
        this.myName = myName.clone();
        this.theirName = theirName.clone();
    }

    byte[] generateMessage(byte[] password) throws Exception {
        byte[] random = new byte[64];
        new SecureRandom().nextBytes(random);
        return generateMessage(password, random);
    }

    byte[] generateMessage(byte[] password, byte[] random64) throws Exception {
        BigInteger priv = fromLe(random64).mod(L).shiftLeft(3);
        privateKey = priv;
        Pt pub = mul(priv, BASE);
        passwordHash = MessageDigest.getInstance("SHA-512").digest(password);
        BigInteger pw = fromLe(passwordHash).mod(L);
        if (pw.testBit(0)) pw = pw.add(L);
        if (pw.testBit(1)) pw = pw.add(L.shiftLeft(1));
        if (pw.testBit(2)) pw = pw.add(L.shiftLeft(2));
        passwordScalar = pw;
        Pt mask = mul(pw, alice ? M : N);
        myMsg = encode(add(pub, mask));
        return myMsg.clone();
    }

    byte[] processMessage(byte[] theirMsg) throws Exception {
        if (myMsg == null) throw new IllegalStateException("message not generated");
        if (theirMsg == null || theirMsg.length != 32) throw new IllegalArgumentException("bad message length");
        Pt q = decode(theirMsg);
        if (q == null) throw new IllegalArgumentException("peer point not on curve");
        Pt peersMask = mul(passwordScalar, alice ? N : M);
        Pt qExt = add(q, neg(peersMask));
        byte[] dh = encode(mul(privateKey, qExt));
        MessageDigest sha = MessageDigest.getInstance("SHA-512");
        if (alice) {
            prefixed(sha, myName);
            prefixed(sha, theirName);
            prefixed(sha, myMsg);
            prefixed(sha, theirMsg);
        } else {
            prefixed(sha, theirName);
            prefixed(sha, myName);
            prefixed(sha, theirMsg);
            prefixed(sha, myMsg);
        }
        prefixed(sha, dh);
        prefixed(sha, passwordHash);
        return sha.digest();
    }

    private static void prefixed(MessageDigest sha, byte[] data) {
        long len = data.length;
        byte[] le = new byte[8];
        for (int i = 0; i < 8; i++) {
            le[i] = (byte) (len & 0xff);
            len >>>= 8;
        }
        sha.update(le);
        sha.update(data);
    }

    static Pt add(Pt a, Pt b) {
        BigInteger x1y2 = a.x.multiply(b.y);
        BigInteger y1x2 = a.y.multiply(b.x);
        BigInteger x1x2 = a.x.multiply(b.x);
        BigInteger y1y2 = a.y.multiply(b.y);
        BigInteger t = D.multiply(x1x2).mod(P).multiply(y1y2).mod(P);
        BigInteger x3 = x1y2.add(y1x2).multiply(BigInteger.ONE.add(t).modInverse(P)).mod(P);
        BigInteger y3 = y1y2.add(x1x2).multiply(BigInteger.ONE.subtract(t).mod(P).modInverse(P)).mod(P);
        return new Pt(x3, y3);
    }

    static Pt neg(Pt a) {
        return new Pt(a.x.negate().mod(P), a.y);
    }

    static Pt mul(BigInteger k, Pt p) {
        Pt r = IDENTITY;
        for (int i = k.bitLength() - 1; i >= 0; i--) {
            r = add(r, r);
            if (k.testBit(i)) r = add(r, p);
        }
        return r;
    }

    static byte[] encode(Pt p) {
        byte[] out = toLe(p.y.mod(P));
        if (p.x.mod(P).testBit(0)) out[31] |= (byte) 0x80;
        return out;
    }

    static Pt decode(byte[] s) {
        if (s == null || s.length != 32) return null;
        byte[] c = s.clone();
        int sign = (c[31] >> 7) & 1;
        c[31] &= 0x7f;
        BigInteger y = fromLe(c).mod(P);
        BigInteger yy = y.multiply(y).mod(P);
        BigInteger u = yy.subtract(BigInteger.ONE).mod(P);
        BigInteger v = D.multiply(yy).add(BigInteger.ONE).mod(P);
        BigInteger w = u.multiply(v).mod(P);
        BigInteger x = w.modPow(P.subtract(BigInteger.valueOf(5)).shiftRight(3), P).multiply(u).mod(P);
        BigInteger vxx = x.multiply(x).mod(P).multiply(v).mod(P);
        if (!vxx.subtract(u).mod(P).equals(BigInteger.ZERO)) {
            if (!vxx.add(u).mod(P).equals(BigInteger.ZERO)) return null;
            x = x.multiply(SQRT_M1).mod(P);
        }
        if ((x.testBit(0) ? 1 : 0) != sign) x = x.negate().mod(P);
        return new Pt(x, y);
    }

    static BigInteger fromLe(byte[] b) {
        byte[] be = new byte[b.length + 1];
        for (int i = 0; i < b.length; i++) be[be.length - 1 - i] = b[i];
        return new BigInteger(be);
    }

    static byte[] toLe(BigInteger v) {
        byte[] be = v.toByteArray();
        byte[] out = new byte[32];
        for (int i = 0; i < 32 && i < be.length; i++) out[i] = be[be.length - 1 - i];
        return out;
    }

    static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return out;
    }
}
