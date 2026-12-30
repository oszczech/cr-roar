package com.crroar.bridge;

/**
 * In-place mirror and 180-degree rotation of a Y8 IR image before streaming over RTSP (used by Sermoon S1).
 * Over a network the desktop client skips local IR rotation, so the bridge delivers frames already oriented.
 */
final class IrOrient {
    private IrOrient() { }

    /** Mirror (left-right) and/or rotate 180 degrees the first w*h bytes of d. Mirror + 180 = upside down. */
    static void apply(byte[] d, int w, int h, boolean mirror, boolean rot180) {
        apply(d, w, h, mirror, rot180, null);
    }

    /** Same as {@link #apply(byte[], int, int, boolean, boolean)}, reusing rowScratch when provided (length >= w). */
    static void apply(byte[] d, int w, int h, boolean mirror, boolean rot180, byte[] rowScratch) {
        if (w <= 0 || h <= 0 || (long) w * h > d.length) return;
        if (mirror && rot180) {
            byte[] row = rowScratch != null && rowScratch.length >= w ? rowScratch : new byte[w];
            for (int top = 0, bot = (h - 1) * w; top < bot; top += w, bot -= w) {
                System.arraycopy(d, top, row, 0, w);
                System.arraycopy(d, bot, d, top, w);
                System.arraycopy(row, 0, d, bot, w);
            }
        } else if (mirror) {
            for (int y = 0, rowOff = 0; y < h; y++, rowOff += w) reverse(d, rowOff, w);
        } else if (rot180) {
            reverse(d, 0, w * h);
        }
    }

    private static void reverse(byte[] d, int off, int n) {
        int i = off, j = off + n - 1;
        while (i + 3 < j - 3) {
            byte t0 = d[i], t1 = d[i + 1], t2 = d[i + 2], t3 = d[i + 3];
            d[i] = d[j]; d[j] = t0;
            d[i + 1] = d[j - 1]; d[j - 1] = t1;
            d[i + 2] = d[j - 2]; d[j - 2] = t2;
            d[i + 3] = d[j - 3]; d[j - 3] = t3;
            i += 4;
            j -= 4;
        }
        while (i < j) {
            byte t = d[i];
            d[i] = d[j];
            d[j] = t;
            i++;
            j--;
        }
    }
}
