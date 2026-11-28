package sk.acecyklo;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.nio.IntBuffer;
import java.util.zip.Inflater;

/**
 * Tile decoding into RGB_565 (one instance per thread, the buffers are reused):
 *  - JPEG/PNG via BitmapFactory,
 *  - 'Z565' + zlib(RGB565 LE) (tools/map/render.py 565z) - straight into the bitmap, ~2x faster than JPEG,
 *  - 'P4Z1' + zlib(palette 16 x RGB565 LE + 4 bits per pixel, high nibble = left pixel) (render.py p4z):
 *    a byte = two pixels, hence a table of 256 pixel pairs (int) and one pass over the array.
 */
final class TileDecoder {
    private final Inflater inf = new Inflater();
    private final BitmapFactory.Options opts = new BitmapFactory.Options();
    private byte[] raw = new byte[256 * 256 * 2];
    private int[] px = new int[256 * 128];
    private final int[] pair = new int[256];
    private final int[] pal = new int[16];

    TileDecoder() {
        opts.inPreferredConfig = Bitmap.Config.RGB_565;
        opts.inDither = false;          // flat map colours, dithering only costs time
    }

    private static boolean magic(byte[] d, char a, char b, char c, char e) {
        return d.length > 4 && d[0] == a && d[1] == b && d[2] == c && d[3] == e;
    }

    /** zlib from byte 4 into raw, returns the length or -1. */
    private int inflate(byte[] d) throws Exception {
        inf.reset();
        inf.setInput(d, 4, d.length - 4);
        int n = 0;
        while (!inf.finished()) {
            if (n == raw.length) { byte[] r2 = new byte[raw.length * 2]; System.arraycopy(raw, 0, r2, 0, n); raw = r2; }
            int k = inf.inflate(raw, n, raw.length - n);
            if (k == 0 && (inf.needsInput() || inf.needsDictionary())) return -1;
            n += k;
        }
        return n;
    }

    Bitmap decode(byte[] d) throws Exception {
        if (magic(d, 'Z', '5', '6', '5')) {
            int n = inflate(d);
            int side = (int) Math.sqrt(n / 2);
            if (n < 0 || side * side * 2 != n) return null;
            Bitmap b = Bitmap.createBitmap(side, side, Bitmap.Config.RGB_565);
            b.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(raw, 0, n));
            return b;
        }
        if (magic(d, 'P', '4', 'Z', '1')) {
            int n = inflate(d) - 32;
            int side = (int) Math.sqrt(n * 2);
            if (n <= 0 || side * side != n * 2) return null;
            byte[] r = raw;
            for (int i = 0; i < 16; i++) pal[i] = (r[2 * i] & 0xFF) | (r[2 * i + 1] & 0xFF) << 8;
            // int = two RGB565 pixels; ARM is little-endian -> the lower 16 bits are the left pixel
            for (int v = 0; v < 256; v++) pair[v] = pal[v >> 4] | pal[v & 15] << 16;
            if (px.length < n) px = new int[n];
            int[] p = px, t = pair;
            for (int i = 0; i < n; i++) p[i] = t[r[32 + i] & 0xFF];
            Bitmap b = Bitmap.createBitmap(side, side, Bitmap.Config.RGB_565);
            b.copyPixelsFromBuffer(IntBuffer.wrap(p, 0, n));
            return b;
        }
        return BitmapFactory.decodeByteArray(d, 0, d.length, opts);
    }
}
