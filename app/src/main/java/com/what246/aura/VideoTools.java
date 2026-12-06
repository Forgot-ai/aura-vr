package com.what246.aura;

import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class VideoTools {
    interface Progress {
        void update(String stage, double fraction);

        boolean cancelled();
    }

    static final class Options {
        String src;
        String dst;
        long trimStartUs;
        long trimEndUs;
        long audioOffsetUs;
        double tempo = 1.0;
        boolean stereo;
    }

    static JSONObject probe(String path) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        JSONObject o = new JSONObject();
        try {
            ex.setDataSource(path);
            long dur = 0;
            boolean audio = false;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (f.containsKey(MediaFormat.KEY_DURATION)) dur = Math.max(dur, f.getLong(MediaFormat.KEY_DURATION));
                if (mime == null) continue;
                if (mime.startsWith("video/")) {
                    o.put("videoCodec", mime);
                    if (f.containsKey(MediaFormat.KEY_WIDTH)) o.put("width", f.getInteger(MediaFormat.KEY_WIDTH));
                    if (f.containsKey(MediaFormat.KEY_HEIGHT)) o.put("height", f.getInteger(MediaFormat.KEY_HEIGHT));
                    if (f.containsKey(MediaFormat.KEY_FRAME_RATE)) o.put("fps", f.getInteger(MediaFormat.KEY_FRAME_RATE));
                } else if (mime.startsWith("audio/")) {
                    audio = true;
                    o.put("audioCodec", mime);
                    if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) o.put("sampleRate", f.getInteger(MediaFormat.KEY_SAMPLE_RATE));
                    if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) o.put("channels", f.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
                }
            }
            o.put("durationUs", dur);
            o.put("hasAudio", audio);
            o.put("size", new File(path).length());
            int mode = Mp4Stereo.readMode(new File(path));
            o.put("stereoMode", mode);
        } finally {
            ex.release();
        }
        return o;
    }

    static String process(Options o, Progress p) throws Exception {
        File src = new File(o.src);
        File dst = new File(o.dst);
        if (!src.isFile()) throw new IOException("Video not found");
        if (dst.getCanonicalPath().equals(src.getCanonicalPath())) throw new IOException("Choose a different output name");
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) throw new IOException("Cannot create " + parent);
        MediaExtractor probeEx = new MediaExtractor();
        int vIdx = -1, aIdx = -1;
        MediaFormat vFmt = null, aFmt = null;
        long durationUs = 0;
        try {
            probeEx.setDataSource(src.getAbsolutePath());
            for (int i = 0; i < probeEx.getTrackCount(); i++) {
                MediaFormat f = probeEx.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (f.containsKey(MediaFormat.KEY_DURATION)) durationUs = Math.max(durationUs, f.getLong(MediaFormat.KEY_DURATION));
                if (mime == null) continue;
                if (mime.startsWith("video/") && vIdx < 0) {
                    vIdx = i;
                    vFmt = f;
                } else if (mime.startsWith("audio/") && aIdx < 0) {
                    aIdx = i;
                    aFmt = f;
                }
            }
        } finally {
            probeEx.release();
        }
        if (vIdx < 0) throw new IOException("This file has no video track");
        long trimStart = Math.max(0, Math.min(o.trimStartUs, durationUs));
        long trimEnd = o.trimEndUs <= 0 || o.trimEndUs > durationUs ? durationUs : o.trimEndUs;
        if (trimEnd <= trimStart) throw new IOException("The end time must be after the start time");
        if (o.tempo < 0.5 || o.tempo > 2.0) throw new IOException("Audio speed must be between 0.5 and 2.0");
        long t0;
        MediaExtractor seekEx = new MediaExtractor();
        try {
            seekEx.setDataSource(src.getAbsolutePath());
            seekEx.selectTrack(vIdx);
            seekEx.seekTo(trimStart, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            t0 = seekEx.getSampleTime();
            if (t0 < 0) t0 = trimStart;
        } finally {
            seekEx.release();
        }
        long outDur = trimEnd - t0;
        boolean reencode = aIdx >= 0 && (o.audioOffsetUs != 0 || Math.abs(o.tempo - 1.0) > 1e-4);
        String base = dst.getName();
        File tmpAudio = new File(dst.getParentFile(), "." + base + ".audio.m4a");
        File muxTarget = o.stereo ? new File(dst.getParentFile(), "." + base + ".mux.mp4") : dst;
        boolean haveAudio = aIdx >= 0;
        try {
            if (reencode) {
                p.update("Re-timing audio", 0.02);
                haveAudio = renderAudio(src.getAbsolutePath(), aIdx, aFmt, t0, o.audioOffsetUs, o.tempo, outDur, tmpAudio, p);
            }
            if (p.cancelled()) throw new IOException("Cancelled");
            p.update("Writing video", reencode ? 0.5 : 0.05);
            MediaMuxer mux = new MediaMuxer(muxTarget.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            MediaExtractor vx = new MediaExtractor();
            MediaExtractor ax = null;
            boolean muxStarted = false;
            try {
                vx.setDataSource(src.getAbsolutePath());
                vx.selectTrack(vIdx);
                vx.seekTo(trimStart, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                int muxV = mux.addTrack(vFmt);
                if (vFmt.containsKey("rotation-degrees")) mux.setOrientationHint(vFmt.getInteger("rotation-degrees"));
                int muxA = -1;
                long audioBase = 0;
                int maxSize = 4 * 1024 * 1024;
                if (vFmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) maxSize = Math.max(maxSize, vFmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE));
                if (haveAudio) {
                    ax = new MediaExtractor();
                    if (reencode) {
                        ax.setDataSource(tmpAudio.getAbsolutePath());
                        ax.selectTrack(0);
                        muxA = mux.addTrack(ax.getTrackFormat(0));
                    } else {
                        ax.setDataSource(src.getAbsolutePath());
                        ax.selectTrack(aIdx);
                        ax.seekTo(t0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                        muxA = mux.addTrack(aFmt);
                        audioBase = t0;
                    }
                }
                mux.start();
                muxStarted = true;
                ByteBuffer buf = ByteBuffer.allocateDirect(maxSize);
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                boolean vDone = false, aDone = ax == null;
                long lastReport = 0;
                while (!vDone || !aDone) {
                    if (p.cancelled()) throw new IOException("Cancelled");
                    long vt = vDone ? -1 : vx.getSampleTime();
                    if (!vDone && (vt < 0 || vt > trimEnd)) {
                        vDone = true;
                        vt = -1;
                    }
                    long at = aDone ? -1 : ax.getSampleTime();
                    if (!aDone && (at < 0 || (!reencode && at > trimEnd))) {
                        aDone = true;
                        at = -1;
                    }
                    if (vDone && aDone) break;
                    long vOut = vt < 0 ? Long.MAX_VALUE : vt - t0;
                    long aOut = at < 0 ? Long.MAX_VALUE : at - audioBase;
                    boolean takeVideo = vOut <= aOut;
                    MediaExtractor ex = takeVideo ? vx : ax;
                    int track = takeVideo ? muxV : muxA;
                    long outPts = takeVideo ? vOut : aOut;
                    int size = ex.readSampleData(buf, 0);
                    if (size < 0) {
                        if (takeVideo) vDone = true;
                        else aDone = true;
                        continue;
                    }
                    int flags = (ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                    if (outPts >= 0) {
                        info.set(0, size, outPts, flags);
                        buf.position(0);
                        buf.limit(size);
                        mux.writeSampleData(track, buf, info);
                    }
                    buf.clear();
                    ex.advance();
                    long now = System.currentTimeMillis();
                    if (takeVideo && now - lastReport > 250) {
                        lastReport = now;
                        double f = outDur > 0 ? Math.min(1.0, (double) vOut / outDur) : 0;
                        p.update("Writing video", (reencode ? 0.5 : 0.05) + f * (o.stereo ? 0.4 : 0.45));
                    }
                }
            } finally {
                vx.release();
                if (ax != null) ax.release();
                try {
                    if (muxStarted) mux.stop();
                } finally {
                    mux.release();
                }
            }
            if (o.stereo) {
                p.update("Adding 3D tag", 0.95);
                Mp4Stereo.inject(muxTarget, dst, 2);
            }
            p.update("Done", 1.0);
            return dst.getAbsolutePath();
        } catch (Exception e) {
            if (dst.exists() && !dst.equals(src)) dst.delete();
            throw e;
        } finally {
            if (tmpAudio.exists()) tmpAudio.delete();
            if (o.stereo && muxTarget.exists()) muxTarget.delete();
        }
    }

    private static boolean renderAudio(String src, int aIdx, MediaFormat inF, long t0, long offsetUs, double tempo, long outDurUs, File out, Progress p) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec dec = null;
        final AacWriter[] writer = new AacWriter[1];
        Retimer rt = null;
        try {
            ex.setDataSource(src);
            ex.selectTrack(aIdx);
            long inStart = t0 - Math.round(offsetUs * tempo);
            ex.seekTo(Math.max(0, inStart - 200000), MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            dec = MediaCodec.createDecoderByType(inF.getString(MediaFormat.KEY_MIME));
            dec.configure(inF, null, null, 0);
            dec.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inDone = false, outDone = false;
            int rate = inF.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? inF.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 48000;
            int ch = inF.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? inF.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
            boolean pcmFloat = false;
            long lastReport = 0;
            int idle = 0;
            while (!outDone) {
                if (p.cancelled()) throw new IOException("Cancelled");
                if (!inDone) {
                    int ii = dec.dequeueInputBuffer(5000);
                    if (ii >= 0) {
                        ByteBuffer ib = dec.getInputBuffer(ii);
                        int n = ib == null ? -1 : ex.readSampleData(ib, 0);
                        if (n < 0) {
                            dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inDone = true;
                        } else {
                            dec.queueInputBuffer(ii, 0, n, ex.getSampleTime(), 0);
                            ex.advance();
                        }
                    }
                }
                int oi = dec.dequeueOutputBuffer(info, 5000);
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = dec.getOutputFormat();
                    if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    pcmFloat = of.containsKey(MediaFormat.KEY_PCM_ENCODING) && of.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT;
                    idle = 0;
                } else if (oi >= 0) {
                    idle = 0;
                    if (rt == null) {
                        final int r = rate, c = ch;
                        writer[0] = new AacWriter(out, r, c);
                        rt = new Retimer(r, c, t0, offsetUs, tempo, outDurUs, (d, off, frames) -> writer[0].write(d, off, frames));
                    }
                    ByteBuffer ob = dec.getOutputBuffer(oi);
                    if (ob != null && info.size > 0) {
                        ob.position(info.offset);
                        ob.limit(info.offset + info.size);
                        ByteBuffer nb = ob.slice().order(ByteOrder.nativeOrder());
                        float[] samples;
                        if (pcmFloat) {
                            FloatBuffer fb = nb.asFloatBuffer();
                            samples = new float[fb.remaining()];
                            fb.get(samples);
                        } else {
                            ShortBuffer sb = nb.asShortBuffer();
                            samples = new float[sb.remaining()];
                            for (int i = 0; i < samples.length; i++) samples[i] = sb.get(i) / 32768f;
                        }
                        rt.push(samples, samples.length / ch, info.presentationTimeUs);
                    }
                    dec.releaseOutputBuffer(oi, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 || rt.done()) outDone = true;
                    long now = System.currentTimeMillis();
                    if (now - lastReport > 250) {
                        lastReport = now;
                        p.update("Re-timing audio", 0.02 + 0.46 * rt.fraction());
                    }
                } else if (inDone && ++idle > 400) {
                    outDone = true;
                }
            }
            if (rt == null) return false;
            rt.finish();
            return writer[0].finish();
        } finally {
            if (dec != null) {
                try {
                    dec.stop();
                } catch (Exception ignored) {
                }
                dec.release();
            }
            ex.release();
            if (writer[0] != null) writer[0].releaseQuietly();
        }
    }

    static final class AacWriter {
        private final MediaCodec enc;
        private final MediaMuxer mux;
        private final int rate;
        private final int ch;
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        private int track = -1;
        private boolean started;
        private boolean released;
        private long framesIn;

        AacWriter(File out, int rate, int ch) throws IOException {
            this.rate = rate;
            this.ch = ch;
            MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, ch);
            f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            f.setInteger(MediaFormat.KEY_BIT_RATE, ch > 1 ? 192000 : 128000);
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65536);
            enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            enc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            enc.start();
            mux = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        }

        void write(float[] d, int offFrames, int frames) throws IOException {
            byte[] pcm = new byte[frames * ch * 2];
            int bi = 0;
            int start = offFrames * ch;
            int end = start + frames * ch;
            for (int i = start; i < end; i++) {
                float v = d[i];
                if (v > 1f) v = 1f;
                else if (v < -1f) v = -1f;
                int s = Math.round(v * 32767f);
                pcm[bi++] = (byte) (s & 0xff);
                pcm[bi++] = (byte) ((s >> 8) & 0xff);
            }
            int pos = 0;
            int frameBytes = ch * 2;
            long deadline = System.currentTimeMillis() + 20000;
            while (pos < pcm.length) {
                int ii = enc.dequeueInputBuffer(10000);
                if (ii >= 0) {
                    ByteBuffer b = enc.getInputBuffer(ii);
                    b.clear();
                    int n = Math.min(pcm.length - pos, b.remaining());
                    n -= n % frameBytes;
                    b.put(pcm, pos, n);
                    long pts = framesIn * 1000000L / rate;
                    enc.queueInputBuffer(ii, 0, n, pts, 0);
                    framesIn += n / frameBytes;
                    pos += n;
                    deadline = System.currentTimeMillis() + 20000;
                } else if (System.currentTimeMillis() > deadline) {
                    throw new IOException("Audio encoder stalled");
                }
                drain(false);
            }
        }

        private void drain(boolean eos) throws IOException {
            long deadline = System.currentTimeMillis() + 20000;
            while (true) {
                int oi = enc.dequeueOutputBuffer(info, eos ? 10000 : 0);
                if (oi == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!eos) return;
                    if (System.currentTimeMillis() > deadline) throw new IOException("Audio encoder did not finish");
                } else if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!started) {
                        track = mux.addTrack(enc.getOutputFormat());
                        mux.start();
                        started = true;
                    }
                } else if (oi >= 0) {
                    ByteBuffer ob = enc.getOutputBuffer(oi);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0;
                    if (info.size > 0 && started && ob != null) {
                        ob.position(info.offset);
                        ob.limit(info.offset + info.size);
                        mux.writeSampleData(track, ob, info);
                    }
                    enc.releaseOutputBuffer(oi, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
                }
            }
        }

        boolean finish() throws IOException {
            long deadline = System.currentTimeMillis() + 20000;
            while (true) {
                int ii = enc.dequeueInputBuffer(10000);
                if (ii >= 0) {
                    enc.queueInputBuffer(ii, 0, 0, framesIn * 1000000L / rate, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    break;
                }
                drain(false);
                if (System.currentTimeMillis() > deadline) throw new IOException("Audio encoder stalled");
            }
            drain(true);
            boolean ok = started && framesIn > 0;
            releaseQuietly();
            return ok;
        }

        void releaseQuietly() {
            if (released) return;
            released = true;
            try {
                enc.stop();
            } catch (Exception ignored) {
            }
            try {
                enc.release();
            } catch (Exception ignored) {
            }
            try {
                if (started) mux.stop();
            } catch (Exception ignored) {
            }
            try {
                mux.release();
            } catch (Exception ignored) {
            }
        }
    }

    interface Sink {
        void write(float[] data, int offFrames, int frames) throws Exception;
    }

    static final class Retimer {
        private final int rate;
        private final int ch;
        private final long inStartUs;
        private final long totalOut;
        private final Wsola ws;
        private final Sink sink;
        private long nextIdx;
        private long written;
        private boolean aligned;

        Retimer(int rate, int ch, long t0Us, long offsetUs, double tempo, long outDurUs, Sink sink) {
            this.rate = rate;
            this.ch = ch;
            this.inStartUs = t0Us - Math.round(offsetUs * tempo);
            this.totalOut = outDurUs * rate / 1000000L;
            this.ws = Math.abs(tempo - 1.0) > 1e-4 ? new Wsola(ch, rate, tempo) : null;
            this.sink = sink;
        }

        boolean done() {
            return written >= totalOut;
        }

        double fraction() {
            return totalOut <= 0 ? 1 : Math.min(1.0, (double) written / totalOut);
        }

        long written() {
            return written;
        }

        void push(float[] data, int frames, long ptsUs) throws Exception {
            if (done() || frames <= 0) return;
            long idx = Math.round((ptsUs - inStartUs) * (double) rate / 1000000.0);
            long skip = 0;
            if (!aligned) {
                if (idx + frames <= 0) return;
                aligned = true;
                if (idx > 0) silence(idx);
                else if (idx < 0) skip = -idx;
            } else {
                long diff = idx - nextIdx;
                long tolerance = rate / 20;
                if (diff > tolerance) silence(diff);
                else if (diff < -tolerance) skip = -diff;
            }
            if (skip >= frames) return;
            feed(data, (int) skip, frames - (int) skip);
        }

        private void silence(long frames) throws Exception {
            float[] z = new float[4096 * ch];
            while (frames > 0 && !done()) {
                int n = (int) Math.min(4096, frames);
                feed(z, 0, n);
                frames -= n;
            }
        }

        private void feed(float[] data, int off, int frames) throws Exception {
            nextIdx += frames;
            if (ws == null) out(data, off, frames);
            else {
                ws.push(data, off, frames);
                ws.process(this::out);
            }
        }

        private void out(float[] d, int off, int frames) throws Exception {
            long room = totalOut - written;
            if (room <= 0) return;
            int n = (int) Math.min(room, frames);
            sink.write(d, off, n);
            written += n;
        }

        void finish() throws Exception {
            if (ws != null && !done()) ws.finish(this::out);
        }
    }

    static final class Wsola {
        private final int ch;
        private final int n;
        private final int hs;
        private final int delta;
        private final double tempo;
        private final float[] win;
        private final float[] acc;
        private float[] in = new float[0];
        private int inFrames;
        private long inBase;
        private long totalIn;
        private double nominal;
        private long prev = -1;
        private boolean flushing;

        Wsola(int ch, int rate, double tempo) {
            this.ch = ch;
            this.tempo = tempo;
            int nn = (int) Math.round(rate * 0.03);
            if (nn % 2 == 1) nn++;
            this.n = Math.max(64, nn);
            this.hs = n / 2;
            this.delta = Math.max(8, (int) Math.round(rate * 0.01));
            this.win = new float[n];
            for (int i = 0; i < n; i++) win[i] = (float) (0.5 - 0.5 * Math.cos(2 * Math.PI * i / n));
            this.acc = new float[n * ch];
        }

        void push(float[] d, int offFrames, int frames) {
            append(d, offFrames, frames);
            totalIn += frames;
        }

        private void append(float[] d, int offFrames, int frames) {
            int need = (inFrames + frames) * ch;
            if (need > in.length) in = Arrays.copyOf(in, Math.max(need, in.length * 2 + 4096 * ch));
            if (d == null) Arrays.fill(in, inFrames * ch, need, 0f);
            else System.arraycopy(d, offFrames * ch, in, inFrames * ch, frames * ch);
            inFrames += frames;
        }

        void process(Sink out) throws Exception {
            while (true) {
                long p = Math.round(nominal);
                if (flushing && p >= totalIn) break;
                long lo = Math.max(inBase, p - delta);
                long hi = Math.max(lo, p + delta);
                long natural = prev < 0 ? -1 : prev + hs;
                long need = Math.max(hi + n, natural >= 0 ? natural + n : 0);
                long have = inBase + inFrames;
                if (need > have) {
                    if (!flushing) break;
                    append(null, 0, (int) (need - have));
                }
                long a = prev < 0 ? Math.max(inBase, p) : bestMatch(lo, hi, natural);
                int off = (int) (a - inBase) * ch;
                for (int i = 0; i < n; i++) {
                    float w = win[i];
                    int bi = off + i * ch;
                    int ai = i * ch;
                    for (int c = 0; c < ch; c++) acc[ai + c] += in[bi + c] * w;
                }
                out.write(acc, 0, hs);
                System.arraycopy(acc, hs * ch, acc, 0, (n - hs) * ch);
                Arrays.fill(acc, (n - hs) * ch, n * ch, 0f);
                prev = a;
                nominal += hs * tempo;
                long keep = Math.min(Math.max(inBase, Math.round(nominal) - delta), prev + hs);
                long drop = keep - inBase;
                if (drop > 8192) {
                    int d = (int) drop;
                    System.arraycopy(in, d * ch, in, 0, (inFrames - d) * ch);
                    inFrames -= d;
                    inBase += d;
                }
            }
        }

        private long bestMatch(long lo, long hi, long natural) {
            int nat = (int) (natural - inBase) * ch;
            long best = lo;
            double bestScore = -Double.MAX_VALUE;
            for (long a = lo; a <= hi; a += 2) {
                double s = corr(a, nat, 4);
                if (s > bestScore) {
                    bestScore = s;
                    best = a;
                }
            }
            long rlo = Math.max(lo, best - 2), rhi = Math.min(hi, best + 2);
            bestScore = -Double.MAX_VALUE;
            long refined = best;
            for (long a = rlo; a <= rhi; a++) {
                double s = corr(a, nat, 1);
                if (s > bestScore) {
                    bestScore = s;
                    refined = a;
                }
            }
            return refined;
        }

        private double corr(long a, int nat, int step) {
            int off = (int) (a - inBase) * ch;
            double s = 0;
            for (int i = 0; i < n; i += step) {
                int x = off + i * ch;
                int y = nat + i * ch;
                float xs = 0, ys = 0;
                for (int c = 0; c < ch; c++) {
                    xs += in[x + c];
                    ys += in[y + c];
                }
                s += xs * ys;
            }
            return s;
        }

        void finish(Sink out) throws Exception {
            flushing = true;
            process(out);
            out.write(acc, 0, n - hs);
            Arrays.fill(acc, 0f);
        }
    }

    static final class Mp4Stereo {
        private static final Set<String> CONTAINERS = new HashSet<>(Arrays.asList("moov", "trak", "mdia", "minf", "stbl", "edts", "dinf", "mvex"));
        private static final Set<String> VISUAL = new HashSet<>(Arrays.asList("avc1", "avc3", "hvc1", "hev1", "mp4v", "encv", "vp09", "av01", "dvh1", "dvhe"));

        static final class Box {
            String type;
            byte[] raw;
            byte[] prefix;
            List<Box> kids;
        }

        private static final class Top {
            String type;
            long offset;
            long size;
        }

        private static long u32(byte[] d, int o) {
            return ((d[o] & 0xffL) << 24) | ((d[o + 1] & 0xffL) << 16) | ((d[o + 2] & 0xffL) << 8) | (d[o + 3] & 0xffL);
        }

        private static long u64(byte[] d, int o) {
            return (u32(d, o) << 32) | u32(d, o + 4);
        }

        static List<Box> parse(byte[] d, int off, int end, boolean sampleEntries) throws IOException {
            List<Box> out = new ArrayList<>();
            while (off < end) {
                if (end - off < 8) throw new IOException("Unsupported MP4 layout");
                long size = u32(d, off);
                String type = new String(d, off + 4, 4, StandardCharsets.ISO_8859_1);
                int hdr = 8;
                if (size == 1) {
                    size = u64(d, off + 8);
                    hdr = 16;
                } else if (size == 0) {
                    size = end - off;
                }
                if (size < hdr || off + size > end) throw new IOException("Unsupported MP4 layout");
                int s = (int) size;
                Box b = new Box();
                b.type = type;
                if (CONTAINERS.contains(type)) {
                    b.kids = parse(d, off + hdr, off + s, false);
                } else if (type.equals("stsd") && s >= hdr + 8) {
                    b.prefix = Arrays.copyOfRange(d, off + hdr, off + hdr + 8);
                    b.kids = parse(d, off + hdr + 8, off + s, true);
                } else if (sampleEntries && VISUAL.contains(type) && s >= hdr + 78) {
                    b.prefix = Arrays.copyOfRange(d, off + hdr, off + hdr + 78);
                    b.kids = parse(d, off + hdr + 78, off + s, false);
                } else {
                    b.raw = Arrays.copyOfRange(d, off, off + s);
                }
                out.add(b);
                off += s;
            }
            return out;
        }

        static byte[] serialize(Box b) {
            if (b.raw != null) return b.raw;
            java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();
            if (b.prefix != null) body.write(b.prefix, 0, b.prefix.length);
            for (Box k : b.kids) {
                byte[] kb = serialize(k);
                body.write(kb, 0, kb.length);
            }
            byte[] content = body.toByteArray();
            ByteBuffer bb = ByteBuffer.allocate(8 + content.length).order(ByteOrder.BIG_ENDIAN);
            bb.putInt(8 + content.length);
            bb.put(b.type.getBytes(StandardCharsets.ISO_8859_1));
            bb.put(content);
            return bb.array();
        }

        private static Box child(Box b, String type) {
            if (b == null || b.kids == null) return null;
            for (Box k : b.kids) if (k.type.equals(type)) return k;
            return null;
        }

        private static boolean isVideoTrak(Box trak) {
            Box hdlr = child(child(trak, "mdia"), "hdlr");
            if (hdlr == null || hdlr.raw == null) return false;
            int hdr = u32(hdlr.raw, 0) == 1 ? 16 : 8;
            if (hdlr.raw.length < hdr + 12) return false;
            return new String(hdlr.raw, hdr + 8, 4, StandardCharsets.ISO_8859_1).equals("vide");
        }

        private static Box videoEntry(Box moov) {
            for (Box trak : moov.kids) {
                if (!trak.type.equals("trak") || !isVideoTrak(trak)) continue;
                Box stsd = child(child(child(child(trak, "mdia"), "minf"), "stbl"), "stsd");
                if (stsd == null || stsd.kids == null) continue;
                for (Box e : stsd.kids) if (e.kids != null && e.prefix != null) return e;
            }
            return null;
        }

        private static List<Top> scan(RandomAccessFile f) throws IOException {
            List<Top> tops = new ArrayList<>();
            long len = f.length();
            long pos = 0;
            byte[] h = new byte[16];
            while (pos + 8 <= len) {
                f.seek(pos);
                f.readFully(h, 0, 8);
                long size = u32(h, 0);
                String type = new String(h, 4, 4, StandardCharsets.ISO_8859_1);
                if (size == 1) {
                    f.readFully(h, 8, 8);
                    size = u64(h, 8);
                } else if (size == 0) {
                    size = len - pos;
                }
                if (size < 8 || pos + size > len) throw new IOException("Unsupported MP4 layout");
                Top t = new Top();
                t.type = type;
                t.offset = pos;
                t.size = size;
                tops.add(t);
                pos += size;
            }
            return tops;
        }

        static int readMode(File file) {
            try (RandomAccessFile f = new RandomAccessFile(file, "r")) {
                for (Top t : scan(f)) {
                    if (!t.type.equals("moov") || t.size > 256L * 1024 * 1024) continue;
                    byte[] d = new byte[(int) t.size];
                    f.seek(t.offset);
                    f.readFully(d);
                    Box moov = parse(d, 0, d.length, false).get(0);
                    Box e = videoEntry(moov);
                    Box st = child(e, "st3d");
                    if (st == null || st.raw == null) return 0;
                    int hdr = u32(st.raw, 0) == 1 ? 16 : 8;
                    return st.raw.length > hdr + 4 ? st.raw[hdr + 4] & 0xff : 0;
                }
            } catch (Exception ignored) {
            }
            return 0;
        }

        static void inject(File in, File out, int mode) throws IOException {
            try (RandomAccessFile f = new RandomAccessFile(in, "r")) {
                List<Top> tops = scan(f);
                Top moovTop = null;
                long firstMdat = -1;
                boolean fragmented = false;
                for (Top t : tops) {
                    if (t.type.equals("moov") && moovTop == null) moovTop = t;
                    if (t.type.equals("mdat") && firstMdat < 0) firstMdat = t.offset;
                    if (t.type.equals("moof")) fragmented = true;
                }
                if (moovTop == null) throw new IOException("Not an MP4 video (no moov box)");
                if (moovTop.size > 256L * 1024 * 1024) throw new IOException("MP4 index is too large");
                byte[] d = new byte[(int) moovTop.size];
                f.seek(moovTop.offset);
                f.readFully(d);
                Box moov = parse(d, 0, d.length, false).get(0);
                Box entry = videoEntry(moov);
                if (entry == null) throw new IOException("No video track to tag");
                for (int i = entry.kids.size() - 1; i >= 0; i--) if (entry.kids.get(i).type.equals("st3d")) entry.kids.remove(i);
                if (mode > 0) {
                    Box st3d = new Box();
                    st3d.type = "st3d";
                    st3d.raw = new byte[]{0, 0, 0, 13, 's', 't', '3', 'd', 0, 0, 0, 0, (byte) mode};
                    entry.kids.add(st3d);
                }
                byte[] newMoov = serialize(moov);
                long delta = newMoov.length - moovTop.size;
                boolean moovFirst = firstMdat < 0 || moovTop.offset < firstMdat;
                if (delta != 0 && moovFirst) {
                    if (fragmented) throw new IOException("Fragmented MP4 files are not supported");
                    moov = parse(newMoov, 0, newMoov.length, false).get(0);
                    shiftChunkOffsets(moov, delta);
                    newMoov = serialize(moov);
                }
                File tmp = new File(out.getPath() + ".part");
                try (FileOutputStream os = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[1 << 20];
                    for (Top t : tops) {
                        if (t == moovTop) {
                            os.write(newMoov);
                            continue;
                        }
                        f.seek(t.offset);
                        long left = t.size;
                        while (left > 0) {
                            int n = f.read(buf, 0, (int) Math.min(buf.length, left));
                            if (n < 0) throw new IOException("Unexpected end of file");
                            os.write(buf, 0, n);
                            left -= n;
                        }
                    }
                    os.getFD().sync();
                }
                if (out.exists() && !out.delete()) throw new IOException("Cannot replace " + out.getName());
                if (!tmp.renameTo(out)) throw new IOException("Cannot write " + out.getName());
            }
        }

        private static void shiftChunkOffsets(Box moov, long delta) throws IOException {
            for (Box trak : moov.kids) {
                if (!trak.type.equals("trak")) continue;
                Box stbl = child(child(child(trak, "mdia"), "minf"), "stbl");
                if (stbl == null) continue;
                for (Box k : stbl.kids) {
                    if (k.raw == null) continue;
                    boolean co64 = k.type.equals("co64");
                    if (!co64 && !k.type.equals("stco")) continue;
                    int hdr = u32(k.raw, 0) == 1 ? 16 : 8;
                    ByteBuffer bb = ByteBuffer.wrap(k.raw).order(ByteOrder.BIG_ENDIAN);
                    long count = u32(k.raw, hdr + 4);
                    int pos = hdr + 8;
                    for (long i = 0; i < count; i++) {
                        if (co64) {
                            bb.putLong(pos, bb.getLong(pos) + delta);
                            pos += 8;
                        } else {
                            long v = u32(k.raw, pos) + delta;
                            if (v > 0xffffffffL || v < 0) throw new IOException("File too large to tag in place");
                            bb.putInt(pos, (int) v);
                            pos += 4;
                        }
                    }
                }
            }
        }
    }
}
