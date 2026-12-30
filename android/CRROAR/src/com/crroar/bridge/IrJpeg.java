package com.crroar.bridge;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;

import java.io.OutputStream;
import java.util.Arrays;
import java.util.IdentityHashMap;

/**
 * Y8 -> JPEG for Raptor Infrared MJPG and optional "ir_jpeg_over_y8" mode. The Y plane is wrapped as NV21
 * with neutral chroma (U = V = 128) and compressed with YuvImage.compressToJpeg (platform libjpeg-turbo).
 * Uses an unsynchronized growable output buffer and compresses zero-copy directly from NV21-backed capture
 * frames (falling back to an internal NV21 staging buffer when given plain Y8 arrays).
 */
final class IrJpeg implements IrEncoder {
    /** Unsynchronized ByteArrayOutputStream replacement: avoids ~4,000 synchronized 4 KB JNI callbacks/sec. */
    static final class Out extends OutputStream {
        private byte[] buf;
        private int count;

        Out(int cap) {
            buf = new byte[cap];
        }

        byte[] buf() { return buf; }
        int len() { return count; }
        void reset() { count = 0; }

        private void ensure(int need) {
            if (need <= buf.length) return;
            int next = Math.max(need, buf.length + (buf.length >> 1));
            buf = Arrays.copyOf(buf, next);
        }

        @Override public void write(int b) {
            ensure(count + 1);
            buf[count++] = (byte) b;
        }

        @Override public void write(byte[] b, int off, int len) {
            if (len <= 0) return;
            ensure(count + len);
            System.arraycopy(b, off, buf, count, len);
            count += len;
        }
    }

    static int nv21Size(int w, int h) {
        return w * h + ((w + 1) / 2) * ((h + 1) / 2) * 2;
    }

    final int w, h;
    private volatile int quality;
    private final int yLen, nv21Len;
    private final Rect rect;
    private byte[] nv21;
    private YuvImage fallbackYuv;
    private final IdentityHashMap<byte[], YuvImage> frameImages = new IdentityHashMap<>(24);
    final Out out;
    long encodes, encodeNs, bytes;

    IrJpeg(int w, int h, int quality) {
        this.w = w;
        this.h = h;
        this.quality = Math.max(1, Math.min(100, quality));
        this.yLen = w * h;
        this.nv21Len = nv21Size(w, h);
        this.rect = new Rect(0, 0, w, h);
        this.out = new Out(Math.max(512 * 1024, yLen * 3 / 4));
    }

    @Override public byte[] buf() { return out.buf(); }
    @Override public long[] stats() { return new long[]{encodes, bytes, encodeNs}; }
    int quality() { return quality; }
    void setQuality(int q) { quality = Math.max(1, Math.min(100, q)); }

    /** Zero-copy path when UvcCapture pre-allocated a neutral NV21 chroma tail in Frame.data. */
    @Override public int encode(UvcCapture.Frame f) {
        if (f == null || f.data == null) return 0;
        if (f.nv21Backed && f.data.length >= nv21Len) {
            long t = System.nanoTime();
            YuvImage img = frameImages.get(f.data);
            if (img == null) {
                img = new YuvImage(f.data, ImageFormat.NV21, w, h, null);
                frameImages.put(f.data, img);
            }
            out.reset();
            boolean ok = img.compressToJpeg(rect, quality, out);
            encodeNs += System.nanoTime() - t;
            if (!ok || out.len() <= 0) return 0;
            encodes++;
            bytes += out.len();
            return out.len();
        }
        return encode(f.data);
    }

    /** Encodes a plain Y8 frame; the JPEG is in out.buf()[0..return value). */
    @Override public int encode(byte[] y) {
        if (y == null || y.length < yLen) return 0;
        long t = System.nanoTime();
        if (nv21 == null) {
            nv21 = new byte[nv21Len];
            Arrays.fill(nv21, yLen, nv21.length, (byte) 128);
            fallbackYuv = new YuvImage(nv21, ImageFormat.NV21, w, h, null);
        }
        System.arraycopy(y, 0, nv21, 0, yLen);
        out.reset();
        boolean ok = fallbackYuv.compressToJpeg(rect, quality, out);
        encodeNs += System.nanoTime() - t;
        if (!ok || out.len() <= 0) return 0;
        encodes++;
        bytes += out.len();
        return out.len();
    }

    @Override public void close() {
        frameImages.clear();
    }
}
