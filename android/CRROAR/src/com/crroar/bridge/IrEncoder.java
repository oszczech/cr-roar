package com.crroar.bridge;

/** Encodes one Y8 IR frame for an RTSP session (IrJpeg: ir_jpeg_over_y8 / Raptor IR MJPG; RleCodec: OB_FMT_RLE). */
interface IrEncoder {
    /** Encodes the frame; the output is buf()[0..return value). */
    int encode(byte[] y8);

    /** Optional zero-copy frame hook (default delegates to {@link #encode(byte[])}). */
    default int encode(UvcCapture.Frame f) { return encode(f.data); }

    byte[] buf();

    /** {frames encoded, bytes out, ns spent} for stream_stats. */
    long[] stats();

    /** Releases any encoder resources when the RTSP session ends. */
    default void close() {}
}
