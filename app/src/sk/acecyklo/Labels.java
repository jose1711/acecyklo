package sk.acecyklo;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Labels over the map (table `labels` in the mbtiles, made by tools/map/labels.py).
 * They are always drawn upright, even on a rotated map; overlapping ones are skipped by priority.
 * POI may have an icon from a symbol font carried by the map (table icons, tools/map/icons.py).
 */
final class Labels {
    static final int PLACE = 0, WATER = 1, MAJOR = 2, STREET = 3, PATH = 4, POI = 5, HOUSE = 6, RIVER = 7;
    static final long FLAG = 1L << 62;   // tells label keys from tile keys in the Loader
    private static final int MAX_CACHE = 150, MAX_DRAWN = 110;
    /** name of a POI with an icon only from this zoom (until then only the icon) */
    private static final int POI_NAME_Z = 17;
    /** colours of the icon groups (order as in icons.py): food, shop, health, transport, culture, water, public */
    private static final int[] ICON_COLOR = {0xFFC05800, 0xFF8E44AD, 0xFFD32F2F, 0xFF1E5FB4, 0xFF7B5A2A,
            0xFF1A8FD0, 0xFF546E7A};

    /** One label: a point (1 point) or a line; Web Mercator coordinates 0..1. */
    static final class L {
        int kind, minz, prio;
        String name;
        double[] x, y;
        float tw = -1;   // text width (cache)
        int icon;        // (group << 16) | character in the icon font; 0 = no icon
        double x0 = Double.NaN, y0, x1, y1;   // bounding box (lazy)
    }

    /**
     * A finished street name (text along a line) as a bitmap; anchor = the point of the line at s0 when drawn.
     * drawTextOnPath is expensive on 2.3 (~25 ms per name, no glyph cache), the bitmap is just copied.
     */
    private static final class PathBmp { Bitmap b; float dx, dy, ax, ay; }
    private final LinkedHashMap<String, PathBmp> pathCache = new LinkedHashMap<String, PathBmp>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, PathBmp> e) {
            if (size() > 80) { e.getValue().b.recycle(); return true; }
            return false;
        }
    };
    private final RectF pb = new RectF();
    // draw() runs on the label thread (MapView): results from the Loader, clearing and the icon font
    // from the UI thread are applied to the state only at the start of draw()
    private final ArrayList<Object[]> pending = new ArrayList<Object[]>();
    private boolean clearReq, fontReq;
    private Typeface fontNew;

    private final float dp;
    private final LinkedHashMap<Long, ArrayList<L>> cache = new LinkedHashMap<Long, ArrayList<L>>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Long, ArrayList<L>> e) { return size() > MAX_CACHE; }
    };
    private final ArrayList<L> cand = new ArrayList<L>();
    private final ArrayList<float[]> boxes = new ArrayList<float[]>();
    private final ArrayList<Object[]> lineNames = new ArrayList<Object[]>();
    private final Paint[] fill = new Paint[8], halo = new Paint[8];
    private final Paint placeBig, placeHalo, placeMid, placeMidHalo;
    private final Path path = new Path();
    private final Paint iconFill, iconBg, iconRing;
    private final float iconR;
    private float iconDy;
    private Typeface iconFont;
    private final char[] iconCh = new char[1];
    private float[] sx = new float[64], sy = new float[64], cum = new float[64];

    private static final Comparator<L> BY_PRIO = new Comparator<L>() {
        @Override public int compare(L a, L b) { return a.prio < b.prio ? -1 : a.prio > b.prio ? 1 : 0; }
    };

    Labels(float dp) {
        this.dp = dp;
        int[] color = {0xFF202020, 0xFF2860B0, 0xFF202020, 0xFF303030, 0xFF505050, 0xFF6A4A20, 0xFF707070, 0xFF2860B0};
        float[] size = {12, 12, 12.5f, 11.5f, 11, 11, 10, 11.5f};
        for (int k = 0; k < 8; k++) {
            Paint f = new Paint(Paint.ANTI_ALIAS_FLAG);
            f.setColor(color[k]);
            f.setTextSize(size[k] * dp);
            if (k == MAJOR || k == PLACE) f.setTypeface(Typeface.DEFAULT_BOLD);
            if (k == WATER || k == RIVER) f.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.ITALIC));
            Paint h = new Paint(f);
            h.setColor(0xE0FFFFFF);
            h.setStyle(Paint.Style.STROKE);
            h.setStrokeWidth(3 * dp);
            h.setStrokeJoin(Paint.Join.ROUND);
            fill[k] = f;
            halo[k] = h;
        }
        placeBig = new Paint(fill[PLACE]);
        placeBig.setTextSize(17 * dp);
        placeHalo = new Paint(halo[PLACE]);
        placeHalo.setTextSize(17 * dp);
        placeMid = new Paint(fill[PLACE]);
        placeMid.setTextSize(14.5f * dp);
        placeMidHalo = new Paint(halo[PLACE]);
        placeMidHalo.setTextSize(14.5f * dp);
        iconFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        iconFill.setTextSize(14 * dp);
        iconFill.setTextAlign(Paint.Align.CENTER);
        iconBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        iconBg.setColor(0xE6FFFFFF);
        iconRing = new Paint(Paint.ANTI_ALIAS_FLAG);
        iconRing.setStyle(Paint.Style.STROKE);
        iconRing.setStrokeWidth(1 * dp);
        iconR = 10 * dp;
    }

    /** Icon font of the current map (null = a map without icons). Takes effect on the next draw(). */
    void setIconFont(Typeface tf) {
        synchronized (pending) { fontNew = tf; fontReq = true; }
    }

    private void applyIconFont(Typeface tf) {
        iconFont = tf;
        if (tf == null) return;
        iconFill.setTypeface(tf);
        Paint.FontMetrics fm = iconFill.getFontMetrics();
        iconDy = -(fm.ascent + fm.descent) / 2;   // character vertically centred on the point
    }

    void clear() {
        synchronized (pending) { pending.clear(); clearReq = true; }
    }

    static long key(int lz, int tx, int ty) { return FLAG | ((long) lz << 48) | ((long) tx << 24) | ty; }

    /** A result from the Loader (UI thread). */
    void put(long key, ArrayList<L> list) {
        synchronized (pending) { pending.add(new Object[]{key, list != null ? list : new ArrayList<L>()}); }
    }

    @SuppressWarnings("unchecked")
    private void drain() {
        synchronized (pending) {
            if (clearReq) {
                cache.clear();
                for (PathBmp p : pathCache.values()) p.b.recycle();
                pathCache.clear();
                clearReq = false;
            }
            if (fontReq) { applyIconFont(fontNew); fontReq = false; fontNew = null; }
            for (Object[] o : pending) cache.put((Long) o[0], (ArrayList<L>) o[1]);
            pending.clear();
        }
    }

    private static void bbox(L l) {
        double a = l.x[0], b = l.y[0], c = a, d = b;
        for (int k = 1; k < l.x.length; k++) {
            a = Math.min(a, l.x[k]); c = Math.max(c, l.x[k]);
            b = Math.min(b, l.y[k]); d = Math.max(d, l.y[k]);
        }
        l.x0 = a; l.y0 = b; l.x1 = c; l.y1 = d;
    }

    private Paint fillOf(L l) {
        if (l.kind != PLACE) return fill[l.kind];
        int cls = l.prio / 100;   // 0 city, 1 town, 2 village, 3 suburb, ...
        return cls <= 1 ? placeBig : cls <= 3 ? placeMid : fill[PLACE];
    }

    private Paint haloOf(L l) {
        if (l.kind != PLACE) return halo[l.kind];
        int cls = l.prio / 100;
        return cls <= 1 ? placeHalo : cls <= 3 ? placeMidHalo : halo[PLACE];
    }

    /**
     * Draws the labels. Screen: unrotated coordinates (u) -> rotated: ax + du*cos + dv*sin, ay - du*sin + dv*cos.
     * bx0..by1 = bounding box of the screen in unrotated coordinates; want = keys to load.
     */
    void draw(Canvas c, int zoom, double world, double ox, double oy, float ax, float ay, float rcos, float rsin,
              float bx0, float by0, float bx1, float by1, int w, int h, ArrayList<Long> want) {
        drain();
        cand.clear();
        // visible area (with a margin for the label) in world coordinates 0..1
        double vx0 = (ox + bx0) / world, vx1 = (ox + bx1) / world, vy0 = (oy + by0) / world, vy1 = (oy + by1) / world;
        int top = Math.min(14, zoom);
        for (int lz = 10; lz <= top; lz++) {
            int n = 1 << lz;
            int x0 = (int) Math.floor((ox + bx0) / world * n), x1 = (int) Math.floor((ox + bx1) / world * n);
            int y0 = (int) Math.floor((oy + by0) / world * n), y1 = (int) Math.floor((oy + by1) / world * n);
            for (int ty = Math.max(0, y0); ty <= Math.min(n - 1, y1); ty++)
                for (int tx = Math.max(0, x0); tx <= Math.min(n - 1, x1); tx++) {
                    long k = key(lz, tx, ty);
                    ArrayList<L> list = cache.get(k);
                    if (list == null) {
                        want.add(k);   // Loader.want replaces the queue, hence again every frame
                        continue;
                    }
                    for (int i = 0; i < list.size(); i++) {
                        L l = list.get(i);
                        if (l.minz > zoom) continue;
                        // outside the view: neither sort nor transform (of ~1400 candidates ~150 remain)
                        if (Double.isNaN(l.x0)) bbox(l);
                        if (l.x1 < vx0 || l.x0 > vx1 || l.y1 < vy0 || l.y0 > vy1) continue;
                        cand.add(l);
                    }
                }
        }
        if (cand.isEmpty()) return;
        Collections.sort(cand, BY_PRIO);
        boxes.clear();
        lineNames.clear();
        int drawn = 0;
        float margin = 2 * dp;
        for (int i = 0; i < cand.size() && drawn < MAX_DRAWN; i++) {
            L l = cand.get(i);
            if (l.kind == PLACE && l.prio / 100 <= 3 && zoom >= 16) continue;   // no city/village/suburb when zoomed in
            Paint f = fillOf(l), hl = haloOf(l);
            if (l.kind == POI && l.name.length() > 26) l.name = l.name.substring(0, 25).trim() + "…";
            if (l.tw < 0 || l.kind == PLACE) l.tw = f.measureText(l.name);
            float th = f.getTextSize();
            int np = l.x.length;
            if (np > sx.length) { sx = new float[np * 2]; sy = new float[np * 2]; cum = new float[np * 2]; }
            for (int k = 0; k < np; k++) {
                float du = (float) (l.x[k] * world - ox) - ax, dv = (float) (l.y[k] * world - oy) - ay;
                sx[k] = ax + du * rcos + dv * rsin;
                sy[k] = ay - du * rsin + dv * rcos;
            }
            if (np == 1 && l.kind == POI && l.icon != 0 && iconFont != null) {
                if (drawIcon(c, l, f, hl, zoom, w, h, margin)) drawn++;
                continue;
            }
            if (np == 1) {
                if (l.kind == POI && (l.name.length() == 0 || zoom < POI_NAME_Z)) continue;   // icon without a font
                float px = sx[0], py = sy[0] + th / 3;
                float l0 = px - l.tw / 2, t0 = py - th, r0 = px + l.tw / 2, b0 = py + th * 0.3f;
                if (l0 < 0 || r0 > w || t0 < 0 || b0 > h) continue;   // only a whole label (otherwise a cut-off end sticks out)
                if (hits(l0 - margin, t0 - margin, r0 + margin, b0 + margin)) continue;
                boxes.add(new float[]{l0 - margin, t0 - margin, r0 + margin, b0 + margin});
                c.drawText(l.name, l0, py, hl);
                c.drawText(l.name, l0, py, f);
                drawn++;
                continue;
            }
            // line: length on the screen
            cum[0] = 0;
            for (int k = 1; k < np; k++) cum[k] = cum[k - 1] + (float) Math.hypot(sx[k] - sx[k - 1], sy[k] - sy[k - 1]);
            float len = cum[np - 1], need = l.tw + 6 * dp;
            if (len < need) continue;
            // text in the middle of the longest visible part of the line
            float step = 8 * dp, bestA = -1, bestB = -1, runA = -1;
            for (float s = 0; ; s += step) {
                boolean last = s >= len;
                if (last) s = len;
                float qx = at(sx, np, s), qy = at(sy, np, s);
                boolean in = qx >= 4 * dp && qx <= w - 4 * dp && qy >= 4 * dp && qy <= h - 4 * dp;
                if (in && runA < 0) runA = s;
                if ((!in || last) && runA >= 0) {
                    float e = in ? s : s - step;
                    if (e - runA > bestB - bestA) { bestA = runA; bestB = e; }
                    runA = -1;
                }
                if (last) break;
            }
            if (bestA < 0 || bestB - bestA < need) continue;
            float s0 = (bestA + bestB - need) / 2, s1 = s0 + need;
            float mx = at(sx, np, s0 + need / 2), my = at(sy, np, s0 + need / 2);
            if (nearSame(l.name, mx, my, 160 * dp)) continue;
            // text bounds: several squares along the line
            float half = th * 0.65f;
            boolean hit = false;
            int nb = Math.max(2, (int) (need / (th * 1.5f)) + 1);
            float[][] bs = new float[nb][];
            for (int b = 0; b < nb && !hit; b++) {
                float s = s0 + need * b / (nb - 1);
                float bx = at(sx, np, s), by = at(sy, np, s);
                bs[b] = new float[]{bx - half, by - half, bx + half, by + half};
                hit = hits(bs[b][0], bs[b][1], bs[b][2], bs[b][3]);
            }
            if (hit) continue;
            // direction: text left to right (otherwise it would be upside down)
            boolean rev = at(sx, np, s1) < at(sx, np, s0);
            path.reset();
            buildPath(np, s0, s1, rev);
            float voff = th * 0.35f;
            float kx = at(sx, np, s0), ky = at(sy, np, s0);
            // the shape of the line on the screen does not change when panning (whole-pixel offsets), only its position
            {
                String key = System.identityHashCode(l) + "/" + l.name + "/" + zoom + "/" + Math.round(rcos * 1000) + ","
                        + Math.round(rsin * 1000) + "/" + Math.round(s0 * 4) + "/" + Math.round(s1 * 4) + (rev ? "r" : "");
                PathBmp pc = pathCache.get(key);
                if (pc == null) {
                    path.computeBounds(pb, false);
                    float pad = th + 4 * dp;
                    int bl = (int) Math.floor(pb.left - pad), bt = (int) Math.floor(pb.top - pad);
                    int bwid = (int) Math.ceil(pb.right + pad) - bl, bhei = (int) Math.ceil(pb.bottom + pad) - bt;
                    Bitmap b = null;
                    try { b = Bitmap.createBitmap(Math.max(1, bwid), Math.max(1, bhei), Bitmap.Config.ARGB_8888); }
                    catch (OutOfMemoryError e) { /* without the cache */ }
                    if (b != null) {
                        Canvas bc = new Canvas(b);
                        bc.translate(-bl, -bt);
                        bc.drawTextOnPath(l.name, path, 3 * dp, voff, hl);
                        bc.drawTextOnPath(l.name, path, 3 * dp, voff, f);
                        pc = new PathBmp();
                        pc.b = b; pc.dx = bl; pc.dy = bt; pc.ax = kx; pc.ay = ky;
                        pathCache.put(key, pc);
                    }
                }
                if (pc != null) c.drawBitmap(pc.b, pc.dx + Math.round(kx - pc.ax), pc.dy + Math.round(ky - pc.ay), null);
                else {
                    c.drawTextOnPath(l.name, path, 3 * dp, voff, hl);
                    c.drawTextOnPath(l.name, path, 3 * dp, voff, f);
                }
            }
            for (float[] b : bs) boxes.add(b);
            lineNames.add(new Object[]{l.name, mx, my});
            drawn++;
        }
    }

    /** A POI icon in a circle, the name below it (if the zoom is large enough and the name fits). */
    private boolean drawIcon(Canvas c, L l, Paint f, Paint hl, int zoom, int w, int h, float margin) {
        float px = sx[0], py = sy[0], r = iconR;
        if (px - r < 0 || px + r > w || py - r < 0 || py + r > h) return false;
        if (hits(px - r, py - r, px + r, py + r)) return false;
        boxes.add(new float[]{px - r, py - r, px + r, py + r});
        int color = ICON_COLOR[Math.min(ICON_COLOR.length - 1, (l.icon >>> 16) & 0xFF)];
        iconRing.setColor(color);
        iconFill.setColor(color);
        c.drawCircle(px, py, r, iconBg);
        c.drawCircle(px, py, r - dp / 2, iconRing);
        iconCh[0] = (char) (l.icon & 0xFFFF);
        c.drawText(iconCh, 0, 1, px, py + iconDy, iconFill);
        if (l.name.length() == 0 || zoom < POI_NAME_Z) return true;
        float th = f.getTextSize(), ty = py + r + th * 0.9f;
        float l0 = px - l.tw / 2, t0 = ty - th, r0 = px + l.tw / 2, b0 = ty + th * 0.3f;
        if (l0 < 0 || r0 > w || b0 > h) return true;
        if (hits(l0 - margin, t0 - margin, r0 + margin, b0 + margin)) return true;
        boxes.add(new float[]{l0 - margin, t0 - margin, r0 + margin, b0 + margin});
        c.drawText(l.name, l0, ty, hl);
        c.drawText(l.name, l0, ty, f);
        return true;
    }

    private boolean hits(float l, float t, float r, float b) {
        for (int i = 0; i < boxes.size(); i++) {
            float[] o = boxes.get(i);
            if (l < o[2] && r > o[0] && t < o[3] && b > o[1]) return true;
        }
        return false;
    }

    private boolean nearSame(String name, float x, float y, float d) {
        for (int i = 0; i < lineNames.size(); i++) {
            Object[] o = lineNames.get(i);
            if (name.equals(o[0]) && Math.hypot((Float) o[1] - x, (Float) o[2] - y) < d) return true;
        }
        return false;
    }

    /** Value of a coordinate at length s along the polyline (sx/sy, cum). */
    private float at(float[] v, int np, float s) {
        for (int k = 1; k < np; k++) {
            if (cum[k] >= s) {
                float seg = cum[k] - cum[k - 1];
                float u = seg > 0 ? (s - cum[k - 1]) / seg : 0;
                return v[k - 1] + (v[k] - v[k - 1]) * u;
            }
        }
        return v[np - 1];
    }

    /** The part of the line between s0 and s1 into path (reversed with rev). */
    private void buildPath(int np, float s0, float s1, boolean rev) {
        float px0 = at(sx, np, s0), py0 = at(sy, np, s0), px1 = at(sx, np, s1), py1 = at(sy, np, s1);
        if (!rev) {
            path.moveTo(px0, py0);
            for (int k = 1; k < np - 1; k++) if (cum[k] > s0 && cum[k] < s1) path.lineTo(sx[k], sy[k]);
            path.lineTo(px1, py1);
        } else {
            path.moveTo(px1, py1);
            for (int k = np - 2; k >= 1; k--) if (cum[k] > s0 && cum[k] < s1) path.lineTo(sx[k], sy[k]);
            path.lineTo(px0, py0);
        }
    }
}
