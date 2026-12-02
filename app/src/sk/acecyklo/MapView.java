package sk.acecyklo;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.location.Location;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.Map;

/** A simple offline map: tiles from MBTiles, track, route and position. */
public class MapView extends View {

    /** Tap on a point (index into Tracker.wp) or on the navigation panel (index of the target). */
    public interface WptListener {
        void onWptTap(int i);
        void onQuestTap(int i);
        /** Tap on the panel while navigating to a point from the map. */
        void onGotoTap();
        /** Long press on the map at this place. */
        void onMapLongPress(double lat, double lon);
    }

    static final int BG = 0xFFEDE9DD;
    static final int MAX_CACHE = 40;   // ~5 MB at RGB_565

    final Tracker t;
    private TileSource src;
    int zoom = 14;
    double cLat = 48.1486, cLon = 17.1077;
    boolean follow = true;
    /** After panning, the map returns to the position by itself after this many seconds without a touch (0 = never). */
    int autoCenterS = 20;
    long lastTouch;
    private int topInset;
    WptListener wptListener;
    private String flash;
    private long flashUntil;
    private final Paint flashBg = new Paint(), flashText = new Paint();
    private float panelTop = -1;
    // the last drawn offset (for hit-testing taps)
    private double lastOx, lastOy, lastWorld;
    /** a pinch since the finger went down (the long press must not fire) */
    private boolean scaled;

    // map rotation in 90 degree steps: direction of travel up within +-45
    boolean autoRotate = true;
    /** Zoom in when approaching the navigated point, restore the original zoom after leaving. */
    boolean autoZoom = true;
    private int azSaved = -1, azTarget = -1;
    private boolean azUser;
    /** direction (azimuth) that is up; 0 = north */
    int rot;
    private int rotCand = -1;
    private long rotCandSince;
    static final float ROT_HYST = 20;       // rotate only at a deviation over 45+20 degrees
    static final long ROT_HOLD_MS = 6000;   // and when it lasts at least 6 s
    private float ax, ay, rcos = 1, rsin = 0;
    private final float[] pt = new float[2];
    private final Paint north = new Paint(), northBg = new Paint();
    private final float dp;

    private final LinkedHashMap<Long, Bitmap> cache = new LinkedHashMap<Long, Bitmap>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Long, Bitmap> e) {
            if (size() > MAX_CACHE) { e.getValue().recycle(); return true; }
            return false;
        }
    };
    private final HashSet<Long> missing = new HashSet<Long>();
    private final Loader loader = new Loader();
    private final Labels labels;
    private final ArrayList<Long> want = new ArrayList<Long>();
    // labels are drawn into a bitmap with a margin; panning only shifts it (drawing text is expensive on the Ace)
    private Bitmap lblBmp;
    private double lblOx, lblOy;
    private int lblZoom = -1, lblRot = -1;
    private float lblAx, lblAy;
    boolean lblDirty = true;
    private final ArrayList<Long> lblWant = new ArrayList<Long>();
    private final Paint lblPaint = new Paint();

    private final Paint tilePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint bgPaint = new Paint();
    private final float[] ROUTE_DASH;
    private final ArrayList<Path> runs = new ArrayList<Path>();
    private final ArrayList<Float> runPhase = new ArrayList<Float>();
    private final Paint grid = new Paint(), track = new Paint(), route = new Paint(),
            trackCase = new Paint(), routeCase = new Paint(), aheadP = new Paint(), aheadCase = new Paint(),
            pos = new Paint(),
            posEdge = new Paint(), accP = new Paint(), text = new Paint(), textBg = new Paint(), scale = new Paint();
    private final Paint wFill = new Paint(), wEdge = new Paint(), wNum = new Paint(), wLine = new Paint(),
            panelBg = new Paint(), panelBig = new Paint(), panelSmall = new Paint(), arrow = new Paint();
    private final Path path = new Path(), arrowPath = new Path();
    private final RectF dst = new RectF();
    private final android.graphics.Rect clip = new android.graphics.Rect();

    private final GestureDetector gd;
    private final ScaleGestureDetector sgd;
    private float scaleAcc = 1f;

    public MapView(Context c, Tracker tracker) {
        super(c);
        t = tracker;
        dp = c.getResources().getDisplayMetrics().density;
        labels = new Labels(dp);
        grid.setColor(0xFFCFCAB8);
        bgPaint.setColor(BG);
        // high contrast against the base map: route black-and-white dashed, ridden track magenta with a casing
        routeCase.setColor(0xFFFFFFFF);
        routeCase.setStrokeWidth(8 * dp);
        route.setColor(0xFF000000);
        route.setStrokeWidth(5 * dp);
        ROUTE_DASH = new float[]{12 * dp, 10 * dp};
        trackCase.setColor(0xFFFFFFFF);
        trackCase.setStrokeWidth(9 * dp);
        track.setColor(0xFFD000D0);
        track.setStrokeWidth(5 * dp);
        // the nearest part of the route ahead of you: solid and thicker (on there-and-back stretches it is clear where to go now)
        aheadCase.setColor(0xFFFFFFFF);
        aheadCase.setStrokeWidth(11 * dp);
        aheadP.setColor(0xFF000000);
        aheadP.setStrokeWidth(6 * dp);
        for (Paint p : new Paint[]{track, route, trackCase, routeCase, aheadP, aheadCase}) {
            p.setStyle(Paint.Style.STROKE);
            // route and track without AA (thick lines, AA is expensive in software rendering); the part ahead with AA
            p.setAntiAlias(p == aheadP || p == aheadCase);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
        }
        pos.setColor(0xFF1060FF);
        pos.setAntiAlias(true);
        posEdge.setColor(0xFFFFFFFF);
        posEdge.setStyle(Paint.Style.STROKE);
        posEdge.setStrokeWidth(2 * dp);
        posEdge.setAntiAlias(true);
        accP.setColor(0x301060FF);
        accP.setAntiAlias(true);
        text.setColor(0xFF000000);
        text.setTextSize(13 * dp);
        text.setAntiAlias(true);
        textBg.setColor(0xC0FFFFFF);
        scale.setColor(0xFF000000);
        scale.setStrokeWidth(2 * dp);
        wFill.setAntiAlias(true);
        wEdge.setAntiAlias(true);
        wEdge.setStyle(Paint.Style.STROKE);
        wEdge.setStrokeWidth(2 * dp);
        wEdge.setColor(0xFFFFFFFF);
        wNum.setAntiAlias(true);
        wNum.setColor(0xFFFFFFFF);
        wNum.setTypeface(Typeface.DEFAULT_BOLD);
        wNum.setTextAlign(Paint.Align.CENTER);
        wLine.setAntiAlias(true);
        wLine.setStyle(Paint.Style.STROKE);
        wLine.setStrokeWidth(3 * dp);
        wLine.setColor(0xD0FF7000);
        wLine.setPathEffect(new DashPathEffect(new float[]{10 * dp, 7 * dp}, 0));
        panelBg.setColor(0xF0FFFFFF);
        panelBig.setAntiAlias(true);
        panelBig.setTypeface(Typeface.DEFAULT_BOLD);
        panelBig.setColor(0xFF000000);
        panelBig.setTextSize(28 * dp);
        panelSmall.setAntiAlias(true);
        panelSmall.setColor(0xFF202020);
        panelSmall.setTextSize(14 * dp);
        arrow.setAntiAlias(true);
        north.setAntiAlias(true);
        north.setColor(0xFFD02020);
        northBg.setAntiAlias(true);
        northBg.setColor(0xE8FFFFFF);
        flashBg.setColor(0xF0202020);
        flashText.setAntiAlias(true);
        flashText.setColor(0xFFFFD040);
        flashText.setTypeface(Typeface.DEFAULT_BOLD);
        flashText.setTextSize(17 * dp);

        gd = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }
            @Override public boolean onScroll(MotionEvent a, MotionEvent b, float dx, float dy) {
                pan(dx, dy);
                return true;
            }
            @Override public boolean onDoubleTap(MotionEvent e) { center(); return true; }   // centre on the position
            @Override public boolean onSingleTapConfirmed(MotionEvent e) { tap(e.getX(), e.getY()); return true; }
            @Override public void onLongPress(MotionEvent e) { longPress(e.getX(), e.getY()); }
        });
        sgd = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScaleBegin(ScaleGestureDetector d) { scaleAcc = 1f; scaled = true; return true; }
            @Override public boolean onScale(ScaleGestureDetector d) {
                scaleAcc *= d.getScaleFactor();
                if (scaleAcc > 1.6f) { zoomBy(1); scaleAcc = 1f; }
                else if (scaleAcc < 0.62f) { zoomBy(-1); scaleAcc = 1f; }
                return true;
            }
        });
        loader.start();
    }

    // ------------------------------------------------------------ public control

    void setSource(TileSource s) {
        TileSource old = src;
        src = s;
        for (Bitmap b : cache.values()) b.recycle();
        cache.clear();
        missing.clear();
        labels.clear();
        lblDirty = true;
        lblGen++;
        lblWant.clear();
        if (old != null) old.close();
        labels.setIconFont(s != null ? iconTypeface(s.iconFont) : null);
        if (s != null) {
            if (zoom > s.maxZoom + 3) zoom = s.maxZoom + 3;
            if (zoom < s.minZoom) zoom = s.minZoom;
            if (s.bounds != null && !t.hasFix()) {
                double[] b = s.bounds;
                if (cLon < b[0] || cLon > b[2] || cLat < b[1] || cLat > b[3]) {
                    cLon = (b[0] + b[2]) / 2;
                    cLat = (b[1] + b[3]) / 2;
                }
            }
        }
        invalidate();
    }

    TileSource source() { return src; }

    /** A prominent message at the top of the map for the given time. */
    void flash(String msg, long ms) {
        flash = msg;
        flashUntil = System.currentTimeMillis() + ms;
        invalidate();
        // clear the message when it ends even if nothing else redraws the map
        removeCallbacks(flashEnd);
        postDelayed(flashEnd, ms + 50);
    }

    private final Runnable flashEnd = new Runnable() {
        @Override public void run() { invalidate(); }
    };

    void setTopInset(int px) { topInset = px; invalidate(); }

    void zoomBy(int d) {
        if (azSaved >= 0) azUser = true;     // manual zoom at a point: the automatic zoom no longer changes it, only restores it at the end
        int max = src != null ? Math.min(19, src.maxZoom + 3) : 18;
        int min = src != null ? Math.max(2, src.minZoom) : 2;
        int z = Math.max(min, Math.min(max, zoom + d));
        if (z != zoom) { zoom = z; invalidate(); }
    }

    void center() {
        follow = true;
        invalidate();
    }

    void shutdown() {
        loader.quit();
        if (lblThread != null) lblThread.quit();
        if (src != null) src.close();
    }

    private void pan(float sdx, float sdy) {
        follow = false;
        // screen offset -> offset in the unrotated map
        float dx = sdx * rcos - sdy * rsin, dy = sdx * rsin + sdy * rcos;
        double world = 256.0 * (1 << zoom);
        double x = Geo.x(cLon) + dx / world, y = Geo.y(cLat) + dy / world;
        y = Math.max(0.001, Math.min(0.999, y));
        x = x - Math.floor(x);
        cLon = Geo.lon(x);
        cLat = Geo.lat(y);
        invalidate();
    }

    private void tap(float x, float y) {
        if (wptListener == null) return;
        if (panelTop >= 0 && y >= panelTop) {
            if (t.gotoWp != null) wptListener.onGotoTap();
            else if (t.wTarget >= 0) wptListener.onWptTap(t.wTarget);
            return;
        }
        if (lastWorld == 0) return;
        int best = -1;
        float bd = 26 * dp;
        if (t.wp != null) for (int i = 0; i < t.wp.length; i++) {
            toScreen(Geo.x(t.wp[i].lon) * lastWorld - lastOx, Geo.y(t.wp[i].lat) * lastWorld - lastOy);
            float d = (float) Math.hypot(pt[0] - x, pt[1] - y);
            if (d < bd) { bd = d; best = i; }
        }
        if (best >= 0) { wptListener.onWptTap(best); return; }
        if (t.qp == null || !t.questsOn) return;
        bd = 20 * dp;
        for (int i = 0; i < t.qp.length; i++) {
            toScreen(Geo.x(t.qp[i].lon) * lastWorld - lastOx, Geo.y(t.qp[i].lat) * lastWorld - lastOy);
            float d = (float) Math.hypot(pt[0] - x, pt[1] - y);
            if (d < bd) { bd = d; best = i; }
        }
        if (best >= 0) wptListener.onQuestTap(best);
    }

    /** Long press: the place under the finger (screen -> unrotated map -> lat/lon). */
    private void longPress(float x, float y) {
        if (wptListener == null || scaled || lastWorld == 0 || panelTop >= 0 && y >= panelTop) return;
        float sx = x - ax, sy = y - ay;
        float dx = sx * rcos - sy * rsin, dy = sx * rsin + sy * rcos;
        double px = (ax + dx + lastOx) / lastWorld, py = (ay + dy + lastOy) / lastWorld;
        if (py <= 0 || py >= 1) return;
        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
        wptListener.onMapLongPress(Geo.lat(py), Geo.lon(px - Math.floor(px)));
    }

    // ------------------------------------------------------------ rotation

    /** Unrotated map coordinates -> screen (into pt). */
    private void toScreen(double px, double py) {
        float dx = (float) px - ax, dy = (float) py - ay;
        // canvas.rotate(-rot): x' = dx*cos + dy*sin, y' = -dx*sin + dy*cos
        pt[0] = ax + dx * rcos + dy * rsin;
        pt[1] = ay - dx * rsin + dy * rcos;
    }

    private static float diff(float a, float b) {
        float d = (a - b) % 360;
        if (d > 180) d -= 360;
        if (d < -180) d += 360;
        return d;
    }

    /**
     * Automatic zoom at a point: from t.nearM() (bicycle 150 m, walking 40 m) the map gradually zooms in
     * so that both you and the point are on the screen (only in, never back); after leaving (1.6x farther),
     * a target change or Done the original zoom returns. Does nothing on a panned map (not following).
     */
    private void updateAutoZoom(int w, int h) {
        if (azSaved >= 0) {
            boolean gone = !autoZoom || t.wp == null || t.gotoWp != null || t.wTarget != azTarget || azTarget >= t.wp.length
                    || t.wDone[azTarget] || Float.isNaN(t.wDist) || t.wDist > t.nearM() * 1.6f;
            if (gone) {
                zoom = azSaved;
                azSaved = azTarget = -1;
                zoomBy(0);                       // clamped by the map
                return;
            }
        }
        if (!autoZoom || !follow || src == null || !t.hasFix() || t.wp == null || t.gotoWp != null || t.wTarget < 0
                || Float.isNaN(t.wDist) || t.wDone[t.wTarget]) return;
        if (azSaved < 0) {
            if (t.wDist > t.nearM()) return;
            azSaved = zoom;
            azTarget = t.wTarget;
            azUser = false;
        }
        if (azUser) return;
        int max = Math.min(19, src.maxZoom + 2);
        double fit = 0.4 * Math.min(w, h - topInset);           // the point within 40 % of the shorter side from the position
        int want = zoom;
        for (int z = zoom + 1; z <= max; z++) {
            if (Math.max(t.wDist, 15) / Geo.mpp(cLat, z) <= fit) want = z; else break;
        }
        if (want > zoom) zoom = want;
    }

    /** Choice of the up direction: the nearest multiple of 90 to the direction of travel, with hysteresis and time. */
    private void updateRotation() {
        if (!autoRotate) { rot = 0; rotCand = -1; return; }
        // walking: by the compass (also when standing), otherwise by the GPS direction of travel
        float hd = t.walk ? t.heading() : t.moving ? t.bearing : -1;
        if (!follow || hd < 0 || !t.hasFix()) { rotCand = -1; return; }
        if (Math.abs(diff(hd, rot)) <= 45 + ROT_HYST) { rotCand = -1; return; }
        int want = (Math.round(hd / 90f) % 4) * 90;
        long now = System.currentTimeMillis();
        if (want != rotCand) { rotCand = want; rotCandSince = now; return; }
        if (now - rotCandSince >= ROT_HOLD_MS) { rot = want; rotCand = -1; }
    }

    // ------------------------------------------------------------ drawing

    @Override
    protected void onDraw(Canvas c) {
        // redraw only under the opaque top panel (its per-second tick): the map is not visible there
        if (topInset > 0 && c.getClipBounds(clip) && clip.bottom <= topInset) return;
        long tA = System.nanoTime();
        int w = getWidth(), h = getHeight();
        Location fix = t.hasFix() ? t.fix : null;
        if (follow && fix != null) { cLat = fix.getLatitude(); cLon = fix.getLongitude(); }
        updateAutoZoom(w, h);

        double world = 256.0 * (1 << zoom);
        // pivot and offset on whole pixels: tiles go 1:1 without resampling (also when rotated by 90)
        ax = Math.round(w / 2f);
        ay = Math.round(topInset + (h - topInset) * 0.6f);
        double ox = Math.floor(Geo.x(cLon) * world - ax + 0.5);
        double oy = Math.floor(Geo.y(cLat) * world - ay + 0.5);

        lastOx = ox; lastOy = oy; lastWorld = world;
        updateRotation();
        rcos = (float) Math.cos(Math.toRadians(rot));
        rsin = (float) Math.sin(Math.toRadians(rot));

        // the map layer (tiles, lines) is drawn rotated around the position
        c.save();
        c.rotate(-rot, ax, ay);
        float bx0 = 0, by0 = 0, bx1 = w, by1 = h;
        if (rot != 0) {
            // bounding box of the rotated screen in unrotated coordinates
            bx0 = by0 = Float.MAX_VALUE; bx1 = by1 = -Float.MAX_VALUE;
            float[][] cs = {{0, 0}, {w, 0}, {0, h}, {w, h}};
            for (float[] k : cs) {
                float dx = k[0] - ax, dy = k[1] - ay;
                float ux = ax + dx * rcos - dy * rsin, uy = ay + dx * rsin + dy * rcos;
                bx0 = Math.min(bx0, ux); bx1 = Math.max(bx1, ux);
                by0 = Math.min(by0, uy); by1 = Math.max(by1, uy);
            }
        }
        want.clear();
        drawTiles(c, bx0, by0, bx1, by1, ox, oy);
        long tB = System.nanoTime();
        if (t.rX != null) {
            drawLine(c, t.rX, t.rY, t.rX.length, world, ox, oy, routeCase, route, ROUTE_DASH, bx0, by0, bx1, by1);
            drawAhead(c, world, ox, oy);
        }
        if (t.tN > 1) drawLine(c, t.tX, t.tY, t.tN, world, ox, oy, trackCase, track, null, bx0, by0, bx1, by1);
        Gpx.Wpt tgt = t.gotoWp != null ? t.gotoWp : t.wp != null && t.wTarget >= 0 ? t.wp[t.wTarget] : null;
        if (tgt != null && fix != null) {
            c.drawLine((float) (Geo.x(fix.getLongitude()) * world - ox), (float) (Geo.y(fix.getLatitude()) * world - oy),
                    (float) (Geo.x(tgt.lon) * world - ox), (float) (Geo.y(tgt.lat) * world - oy), wLine);
        }
        if (fix != null) {
            float accPx = (float) (fix.getAccuracy() / Geo.mpp(fix.getLatitude(), zoom));
            if (accPx > 8 * dp) c.drawCircle((float) (Geo.x(fix.getLongitude()) * world - ox),
                    (float) (Geo.y(fix.getLatitude()) * world - oy), accPx, accP);
        }
        c.restore();
        long tC = System.nanoTime();

        // labels upright over the map (if the map has them)
        if (src != null && src.hasLabels) drawLabels(c, w, h, world, ox, oy, bx0, by0, bx1, by1);
        loader.want(want);
        long tD = System.nanoTime();

        // marks and position upright
        drawNotes(c, world, ox, oy);
        if (zoom >= 15 && !t.marks.list.isEmpty()) drawMarks(c, world, ox, oy);
        if (t.qp != null && t.questsOn && zoom >= 14) drawQuests(c, world, ox, oy);
        if (t.wp != null) drawWpts(c, world, ox, oy);
        if (t.gotoWp != null) drawGoto(c, world, ox, oy);

        if (fix != null) {
            toScreen(Geo.x(fix.getLongitude()) * world - ox, Geo.y(fix.getLatitude()) * world - oy);
            float px = pt[0], py = pt[1];
            float hd = t.walk ? t.heading() : t.moving ? t.bearing : -1;
            if (hd >= 0) {
                c.save();
                c.rotate(hd - rot, px, py);
                Path a = new Path();
                float s = 11 * dp;
                a.moveTo(px, py - s * 1.3f);
                a.lineTo(px + s, py + s);
                a.lineTo(px, py + s * 0.45f);
                a.lineTo(px - s, py + s);
                a.close();
                c.drawPath(a, pos);
                c.drawPath(a, posEdge);
                c.restore();
            } else {
                c.drawCircle(px, py, 8 * dp, pos);
                c.drawCircle(px, py, 8 * dp, posEdge);
            }
        }

        // scale bar
        double mpp = Geo.mpp(cLat, zoom);
        double target = mpp * 90 * dp;
        double nice = Math.pow(10, Math.floor(Math.log10(target)));
        if (target / nice >= 5) nice *= 5; else if (target / nice >= 2) nice *= 2;
        float len = (float) (nice / mpp);
        boolean panel = t.wp != null || t.gotoWp != null;
        float panelH = panel ? 72 * dp : 0;
        float sx = 8 * dp, sy = h - panelH - 10 * dp;
        String sl = nice >= 1000 ? ((int) (nice / 1000)) + " km" : ((int) nice) + " m";
        c.drawRect(sx - 3 * dp, sy - 18 * dp, sx + Math.max(len, text.measureText(sl)) + 3 * dp, sy + 5 * dp, textBg);
        c.drawLine(sx, sy, sx + len, sy, scale);
        c.drawText(sl, sx, sy - 5 * dp, text);

        // GPS and map status
        String msg = null;
        if (!t.gpsEnabled()) msg = App.s(R.string.gps_off);
        else if (fix == null) msg = App.s(R.string.gps_searching, t.satUsed, t.satSeen);
        else if (!follow) {
            long left = autoCenterS > 0 ? (lastTouch + autoCenterS * 1000L - System.currentTimeMillis() + 999) / 1000 : -1;
            msg = left > 0 ? App.s(R.string.panned_recenter_in, left) : App.s(R.string.panned_recenter_tap);
        }
        if (src == null) msg = (msg == null ? "" : msg + "\n") + App.s(R.string.no_map);
        if (msg != null) {
            String[] lines = msg.split("\n");
            float y = topInset + 8 * dp;
            for (String l : lines) {
                float tw = text.measureText(l);
                c.drawRect(ax - tw / 2 - 4 * dp, y, ax + tw / 2 + 4 * dp, y + 20 * dp, textBg);
                c.drawText(l, ax - tw / 2, y + 15 * dp, text);
                y += 22 * dp;
            }
        }

        if (rot != 0) drawNorth(c, w - 22 * dp, topInset + 22 * dp);

        if (panel) drawPanel(c, w, h, panelH);
        else panelTop = -1;

        if (flash != null && System.currentTimeMillis() < flashUntil) {
            // message/cue wrapped onto at most 4 lines
            float y = topInset + 34 * dp, pad = 8 * dp, lh = 22 * dp;
            ArrayList<String> lines = wrap(flash, flashText, w - 2 * pad, 4);
            c.drawRect(0, y, w, y + lines.size() * lh + 10 * dp, flashBg);
            float base = y + 5 * dp + lh / 2 - (flashText.ascent() + flashText.descent()) / 2;
            for (String l : lines) {
                c.drawText(l, (w - flashText.measureText(l)) / 2, base, flashText);
                base += lh;
            }
        } else flash = null;
        perf.frame(tA, tB, tC, tD, System.nanoTime());
    }

    private final Perf perf = new Perf();

    /**
     * Drawing time by parts (for development), every 10 s into the log:
     *   adb logcat -s AceDraw
     */
    private static final class Perf {
        private long tiles, lines, labels, rest, max, since;
        private int n;
        void frame(long a, long b, long c, long d, long e) {
            tiles += b - a; lines += c - b; labels += d - c; rest += e - d;
            max = Math.max(max, e - a);
            n++;
            if (since == 0) since = e;
            if (e - since < 10000000000L) return;
            android.util.Log.i("AceDraw", String.format(java.util.Locale.US,
                    "%d frames: tiles %.1f  lines %.1f  labels %.1f  rest %.1f  total %.1f  max %.1f ms",
                    n, tiles / 1e6 / n, lines / 1e6 / n, labels / 1e6 / n, rest / 1e6 / n,
                    (tiles + lines + labels + rest) / 1e6 / n, max / 1e6));
            tiles = lines = labels = rest = max = 0; n = 0; since = e;
        }
    }

    /** The map always covers the whole area: the parents (root/window background) are not drawn when it redraws. */
    @Override public boolean isOpaque() { return true; }

    /** Icon font from the map -> Typeface (Android 2.3 can only load a font from a file/asset, hence via the cache). */
    private Typeface iconTypeface(byte[] font) {
        if (font == null) return null;
        java.io.File f = new java.io.File(getContext().getCacheDir(),
                "icons-" + Integer.toHexString(java.util.Arrays.hashCode(font)) + "-" + font.length + ".ttf");
        try {
            if (!f.exists() || f.length() != font.length) {
                java.io.File tmp = new java.io.File(f.getPath() + ".tmp");
                java.io.FileOutputStream o = new java.io.FileOutputStream(tmp);
                try { o.write(font); } finally { o.close(); }
                if (!tmp.renameTo(f)) return null;
            }
            return Typeface.createFromFile(f);
        } catch (Exception e) {
            return null;   // no icons, labels still work
        }
    }

    // labels are rebuilt on a low-priority thread into a second bitmap; until it is ready,
    // the old one is drawn shifted (a rebuild takes 100-400 ms, on the UI thread panning would freeze)
    private Bitmap lblBack;
    private boolean lblBusy;
    private int lblGen;
    private android.os.HandlerThread lblThread;
    private android.os.Handler lblHandler;

    /** Labels from the bitmap; rebuilds it only on a zoom/rotation change, new data or a larger pan. */
    private void drawLabels(Canvas c, int w, int h, double world, double ox, double oy,
                            float bx0, float by0, float bx1, float by1) {
        int m = (int) (96 * dp);
        int bw = w + 2 * m, bh = h + 2 * m;
        // offset since the last drawing in screen coordinates (the rotation is the same)
        double ddx = lblOx - ox, ddy = lblOy - oy;
        float sdx = (float) (ddx * rcos + ddy * rsin), sdy = (float) (-ddx * rsin + ddy * rcos);
        boolean same = lblBmp != null && lblBmp.getWidth() == bw && lblBmp.getHeight() == bh
                && zoom == lblZoom && rot == lblRot && ax == lblAx && ay == lblAy;
        if ((lblDirty || !same || Math.abs(sdx) > m * 0.8f || Math.abs(sdy) > m * 0.8f) && !lblBusy)
            startLabelJob(w, h, m, world, ox, oy, bx0, by0, bx1, by1);
        want.addAll(lblWant);   // keep requesting missing labels until they arrive (Loader.want replaces the queue)
        if (same && Math.abs(sdx) < m && Math.abs(sdy) < m) c.drawBitmap(lblBmp, sdx - m, sdy - m, lblPaint);
    }

    private void startLabelJob(int w, int h, final int m, final double world, final double ox, final double oy,
                               final float bx0, final float by0, final float bx1, final float by1) {
        final int bw = w + 2 * m, bh = h + 2 * m;
        if (lblBack == null || lblBack.getWidth() != bw || lblBack.getHeight() != bh) {
            if (lblBack != null) lblBack.recycle();
            try { lblBack = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888); }
            catch (OutOfMemoryError e) { lblBack = null; return; }
        }
        if (lblHandler == null) {
            lblThread = new android.os.HandlerThread("labels", android.os.Process.THREAD_PRIORITY_BACKGROUND);
            lblThread.start();
            lblHandler = new android.os.Handler(lblThread.getLooper());
        }
        lblBusy = true;
        lblDirty = false;
        final Bitmap back = lblBack;
        final int z = zoom, r = rot, gen = lblGen;
        final float a = ax, b = ay, rc = rcos, rs = rsin;
        lblHandler.post(new Runnable() {
            @Override public void run() {
                final ArrayList<Long> jw = new ArrayList<Long>();
                back.eraseColor(0);
                // bitmap = the screen shifted by m: ox-m, pivot ax+m; bounding box in unrotated coordinates extended by m
                labels.draw(new Canvas(back), z, world, ox - m, oy - m, a + m, b + m, rc, rs,
                        bx0, by0, bx1 + 2 * m, by1 + 2 * m, bw, bh, jw);
                post(new Runnable() {
                    @Override public void run() {
                        lblBusy = false;
                        if (gen != lblGen || back != lblBack) { invalidate(); return; }   // a different map in the meantime
                        lblBack = lblBmp;
                        lblBmp = back;
                        lblOx = ox; lblOy = oy; lblZoom = z; lblRot = r; lblAx = a; lblAy = b;
                        lblWant.clear();
                        lblWant.addAll(jw);
                        invalidate();
                    }
                });
            }
        });
    }

    /** North indicator (only when the map is not north up). */
    private void drawNorth(Canvas c, float x, float y) {
        float r = 16 * dp;
        c.drawCircle(x, y, r, northBg);
        c.drawCircle(x, y, r, scale);
        c.save();
        c.rotate(-rot, x, y);
        arrowPath.reset();
        arrowPath.moveTo(x, y - r * 0.8f);
        arrowPath.lineTo(x + r * 0.35f, y + r * 0.1f);
        arrowPath.lineTo(x - r * 0.35f, y + r * 0.1f);
        arrowPath.close();
        c.drawPath(arrowPath, north);
        c.restore();
        panelSmall.setTextSize(10 * dp);
        panelSmall.setTextAlign(Paint.Align.CENTER);
        c.drawText(App.s(R.string.north), x, y + r + 11 * dp, panelSmall);
        panelSmall.setTextAlign(Paint.Align.LEFT);
        panelSmall.setTextSize(14 * dp);
    }

    /** Small tasks: a yellow diamond, done ones grey (a tap can undo them). */
    private void drawQuests(Canvas c, double world, double ox, double oy) {
        float r = 7 * dp;
        Path p = new Path();
        for (int pass = 0; pass < 2; pass++) for (int i = 0; i < t.qp.length; i++) {
            if (t.qDone[i] != (pass == 0)) continue;     // done ones below the open ones
            toScreen(Geo.x(t.qp[i].lon) * world - ox, Geo.y(t.qp[i].lat) * world - oy);
            float px = pt[0], py = pt[1];
            if (px < -r || py < -r || px > getWidth() + r || py > getHeight() + r) continue;
            p.reset();
            p.moveTo(px, py - r); p.lineTo(px + r, py); p.lineTo(px, py + r); p.lineTo(px - r, py); p.close();
            wFill.setColor(t.qDone[i] ? 0xFFA0A0A0 : 0xFFFFD000);
            c.drawPath(p, wFill);
            wEdge.setColor(0xFF000000);
            c.drawPath(p, wEdge);
            wEdge.setColor(0xFFFFFFFF);
        }
    }

    /** Voice notes: a blue square. */
    private void drawNotes(Canvas c, double world, double ox, double oy) {
        float r = 6 * dp;
        wFill.setColor(0xFF0060E0);
        for (Notes.Note n : t.notes.list) {
            if (Double.isNaN(n.lat)) continue;
            toScreen(Geo.x(n.lon) * world - ox, Geo.y(n.lat) * world - oy);
            float px = pt[0], py = pt[1];
            if (px < -r || py < -r || px > getWidth() + r || py > getHeight() + r) continue;
            if (Notes.isPhoto(n)) {            // photo: a green circle
                wFill.setColor(0xFF10A040);
                c.drawCircle(px, py, r * 1.1f, wFill);
                c.drawCircle(px, py, r * 1.1f, wEdge);
                wFill.setColor(0xFF0060E0);
                continue;
            }
            c.drawRect(px - r, py - r, px + r, py + r, wFill);
            c.drawRect(px - r, py - r, px + r, py + r, wEdge);
        }
    }

    /** Quick marks (mapping on foot): small turquoise diamonds, so nothing gets mapped twice. */
    private void drawMarks(Canvas c, double world, double ox, double oy) {
        float r = 5 * dp;
        wFill.setColor(0xFF00A0A0);
        Path d = new Path();
        for (int i = 0; i < t.marks.list.size(); i++) {
            Marks.Mark m = t.marks.list.get(i);
            toScreen(Geo.x(m.lon) * world - ox, Geo.y(m.lat) * world - oy);
            float px = pt[0], py = pt[1];
            if (px < -r || py < -r || px > getWidth() + r || py > getHeight() + r) continue;
            d.reset();
            d.moveTo(px, py - r); d.lineTo(px + r, py); d.lineTo(px, py + r); d.lineTo(px - r, py); d.close();
            c.drawPath(d, wFill);
            c.drawPath(d, wEdge);
        }
    }

    private void drawWpts(Canvas c, double world, double ox, double oy) {
        // done ones first, then the waiting ones, the target on top
        for (int pass = 0; pass < 3; pass++) {
            for (int i = 0; i < t.wp.length; i++) {
                boolean target = t.isRouteTarget(i), done = t.wDone[i] || t.wSkip[i];
                boolean opt = !target && !done && t.optional(i);
                if (pass == 0 && !(done && !target) || pass == 1 && (done || target) || pass == 2 && !target) continue;
                toScreen(Geo.x(t.wp[i].lon) * world - ox, Geo.y(t.wp[i].lat) * world - oy);
                float px = pt[0], py = pt[1];
                if (px < -30 * dp || py < -30 * dp || px > getWidth() + 30 * dp || py > getHeight() + 30 * dp) continue;
                float r = (target ? 13 : 10) * dp;
                // optional (far from the route): a white circle with a purple edge and a number
                wFill.setColor(target ? 0xFFFF6A00 : done ? 0xFF8A8A8A : opt ? 0xFFFFFFFF : 0xFF8E2BC2);
                c.drawCircle(px, py, r, wFill);
                if (opt) {
                    wEdge.setColor(0xFF8E2BC2);
                    c.drawCircle(px, py, r, wEdge);
                    wEdge.setColor(0xFFFFFFFF);
                    wNum.setColor(0xFF8E2BC2);
                } else c.drawCircle(px, py, r, wEdge);
                wNum.setTextSize((target ? 13 : 11) * dp);
                c.drawText(String.valueOf(t.number(i)), px, py - (wNum.ascent() + wNum.descent()) / 2, wNum);
                wNum.setColor(0xFFFFFFFF);
            }
        }
    }

    /** The point from the map: a red target (two rings and a dot). */
    private void drawGoto(Canvas c, double world, double ox, double oy) {
        toScreen(Geo.x(t.gotoWp.lon) * world - ox, Geo.y(t.gotoWp.lat) * world - oy);
        float px = pt[0], py = pt[1], r = 12 * dp;
        wFill.setColor(0xFFD01818);
        c.drawCircle(px, py, r, wFill);
        c.drawCircle(px, py, r, wEdge);
        wFill.setColor(0xFFFFFFFF);
        c.drawCircle(px, py, r * 0.62f, wFill);
        wFill.setColor(0xFFD01818);
        c.drawCircle(px, py, r * 0.32f, wFill);
    }

    private void drawPanel(Canvas c, int w, int h, float ph) {
        panelTop = h - ph;
        c.drawRect(0, panelTop, w, h, panelBg);
        c.drawLine(0, panelTop, w, panelTop, scale);
        float pad = 6 * dp;
        float cx = pad + ph / 2 - pad, cy = panelTop + ph / 2;
        float rad = ph / 2 - pad;
        String big, small;
        boolean g = t.gotoWp != null;
        if (!g && t.wTarget < 0) {
            big = App.s(R.string.all_done);
            small = App.s(R.string.points_done_menu, t.doneCount(), t.wp.length);
            arrow.setColor(0xFF20A040);
            c.drawCircle(cx, cy, rad, arrow);
        } else {
            Gpx.Wpt tw = g ? t.gotoWp : t.wp[t.wTarget];
            boolean here = !g && t.arrived() && !Float.isNaN(t.wDist) && t.wDist < 80;
            float head = t.heading();
            if (here) {
                arrow.setColor(0xFF20A040);
                c.drawCircle(cx, cy, rad, arrow);
                wNum.setTextSize(22 * dp);
                c.drawText(String.valueOf(t.number(t.wTarget)), cx, cy - (wNum.ascent() + wNum.descent()) / 2, wNum);
                big = App.s(R.string.arrived);
            } else {
                arrow.setColor(g ? 0xFFD01818 : 0xFFFF6A00);
                c.drawCircle(cx, cy, rad, arrow);
                if (!Float.isNaN(t.wBrg)) {
                    float rot = head >= 0 ? t.wBrg - head : t.wBrg - this.rot;
                    c.save();
                    c.rotate(rot, cx, cy);
                    arrowPath.reset();
                    float s = rad * 0.78f;
                    arrowPath.moveTo(cx, cy - s);
                    arrowPath.lineTo(cx + s * 0.62f, cy + s * 0.72f);
                    arrowPath.lineTo(cx, cy + s * 0.32f);
                    arrowPath.lineTo(cx - s * 0.62f, cy + s * 0.72f);
                    arrowPath.close();
                    c.drawPath(arrowPath, wNum);
                    c.restore();
                    if (head < 0 && this.rot == 0) {
                        // no direction of travel/compass: the arrow is relative to north (the map is north up)
                        panelSmall.setTextSize(11 * dp);
                        panelSmall.setTextAlign(Paint.Align.CENTER);
                        c.drawText(Fields.dir(0), cx, cy - rad - panelSmall.ascent() + dp, panelSmall);
                        panelSmall.setTextAlign(Paint.Align.LEFT);
                        panelSmall.setTextSize(14 * dp);
                    }
                }
                big = Fields.dist(t.wDist);
                if (!Float.isNaN(t.wBrg)) big += "  " + Fields.dir(t.wBrg);
            }
            small = g ? tw.name : t.number(t.wTarget) + "/" + t.wp.length + "  " + tw.name;
        }
        float tx = cx + rad + 2 * pad, avail = w - tx - pad;
        float bigBase = panelTop + pad - panelBig.ascent() - 2 * dp;
        c.drawText(ellipsize(big, panelBig, avail), tx, bigBase, panelBig);
        c.drawText(ellipsize(small, panelSmall, avail), tx, bigBase + panelBig.descent() + 2 * dp - panelSmall.ascent(), panelSmall);
    }

    private static ArrayList<String> wrap(String s, Paint p, float w, int max) {
        ArrayList<String> out = new ArrayList<String>();
        String line = "";
        for (String word : s.split(" ")) {
            String t = line.length() == 0 ? word : line + " " + word;
            if (p.measureText(t) <= w || line.length() == 0) line = t;
            else { out.add(line); line = word; }
        }
        if (line.length() > 0) out.add(line);
        while (out.size() > max) {
            String last = out.remove(out.size() - 1);
            out.set(out.size() - 1, ellipsize(out.get(out.size() - 1) + " " + last, p, w));
        }
        return out;
    }

    private static String ellipsize(String s, Paint p, float w) {
        if (p.measureText(s) <= w) return s;
        int n = s.length();
        while (n > 1 && p.measureText(s, 0, n) + p.measureText("…") > w) n--;
        return s.substring(0, n) + "…";
    }

    /** Tiles covering the box [bx0,bx1]x[by0,by1] in unrotated screen coordinates. */
    private void drawTiles(Canvas c, float bx0, float by0, float bx1, float by1, double ox, double oy) {
        if (src == null) {
            c.drawColor(BG);
            double step = 256;
            double gx = Math.floor((ox + bx0) / step) * step - ox, gy = Math.floor((oy + by0) / step) * step - oy;
            for (double x = gx; x < bx1; x += step) c.drawLine((float) x, by0, (float) x, by1, grid);
            for (double y = gy; y < by1; y += step) c.drawLine(bx0, (float) y, bx1, (float) y, grid);
            return;
        }
        int zs = Math.max(src.minZoom, Math.min(src.maxZoom, zoom));
        double ts = 256.0 * Math.pow(2, zoom - zs);
        int n = 1 << zs;
        int x0 = (int) Math.floor((ox + bx0) / ts), x1 = (int) Math.floor((ox + bx1) / ts);
        int y0 = (int) Math.floor((oy + by0) / ts), y1 = (int) Math.floor((oy + by1) / ts);
        // 1:1 and a whole-pixel offset (ox, oy are rounded) -> copy without a filter; otherwise scaling with a filter
        boolean exact = ts == 256;
        for (int ty = y0; ty <= y1; ty++) {
            for (int tx = x0; tx <= x1; tx++) {
                float l = (float) (tx * ts - ox), tp = (float) (ty * ts - oy);
                dst.set(l, tp, l + (float) ts, tp + (float) ts);
                if (ty < 0 || ty >= n) { c.drawRect(dst, bgPaint); continue; }
                int wx = ((tx % n) + n) % n;
                long key = ((long) zs << 48) | ((long) wx << 24) | ty;
                Bitmap b = cache.get(key);
                if (b != null && exact && b.getWidth() == 256) c.drawBitmap(b, l, tp, null);
                else if (b != null) c.drawBitmap(b, null, dst, tilePaint);
                else {
                    // the background is no longer drawn full-screen, a missing tile gets it itself
                    c.drawRect(dst, bgPaint);
                    if (!missing.contains(key)) {
                        want.add(key);
                        c.drawRect(dst.left + 1, dst.top + 1, dst.right - 1, dst.bottom - 1, textBg);
                    }
                }
            }
        }
    }

    static final double AHEAD_M = 1500;

    /** The part of the route from the position AHEAD_M ahead in the direction of travel (across the start on a loop). */
    private void drawAhead(Canvas c, double world, double ox, double oy) {
        double[] cum = t.rCum, xs = t.rX, ys = t.rY;
        if (cum == null || Double.isNaN(t.rPos) || Double.isNaN(t.rOff) || t.rOff > 150 || xs.length < 2) return;
        int n = xs.length;
        double L = cum[n - 1];
        boolean loop = Geo.fastDist(t.rLat[0], t.rLon[0], t.rLat[n - 1], t.rLon[n - 1]) < 300;
        int dir = t.rDir < 0 ? -1 : 1;
        path.reset();
        boolean first = true;
        double done = 0, p = t.rPos;
        int i = seg(cum, p);
        for (int guard = 0; done < AHEAD_M && guard < 2 * n + 4; guard++) {
            // position p on segment i
            double u = cum[i + 1] > cum[i] ? (p - cum[i]) / (cum[i + 1] - cum[i]) : 0;
            float x = (float) ((xs[i] + (xs[i + 1] - xs[i]) * u) * world - ox);
            float y = (float) ((ys[i] + (ys[i + 1] - ys[i]) * u) * world - oy);
            if (first) { path.moveTo(x, y); first = false; } else path.lineTo(x, y);
            // the next node in the direction of travel
            double next = dir > 0 ? cum[i + 1] : cum[i];
            double d = Math.abs(next - p);
            if (done + d >= AHEAD_M) {
                double q = p + dir * (AHEAD_M - done);
                u = cum[i + 1] > cum[i] ? (q - cum[i]) / (cum[i + 1] - cum[i]) : 0;
                path.lineTo((float) ((xs[i] + (xs[i + 1] - xs[i]) * u) * world - ox),
                        (float) ((ys[i] + (ys[i + 1] - ys[i]) * u) * world - oy));
                break;
            }
            done += d;
            p = next;
            if (dir > 0) {
                i++;
                if (i >= n - 1) { if (!loop) break; i = 0; p = 0; }
            } else {
                i--;
                if (i < 0) { if (!loop) break; i = n - 2; p = L; }
            }
        }
        if (first) return;
        c.drawPath(path, aheadCase);
        c.drawPath(path, aheadP);
    }

    /** Index of the route segment on which position p lies (cum[i] <= p <= cum[i+1]). */
    private static int seg(double[] cum, double p) {
        int k = java.util.Arrays.binarySearch(cum, p);
        if (k < 0) k = -k - 2;
        return Math.max(0, Math.min(cum.length - 2, k));
    }

    /**
     * A line only from the segments within the view (bx0..by1 = bounding box of the screen in unrotated
     * coordinates) with a margin. Each visible stretch is a separate stroke; a dashed line gets its phase
     * by the length from the start, so that the dashes do not jump when panning.
     */
    private void drawLine(Canvas c, double[] xs, double[] ys, int n, double world, double ox, double oy,
                          Paint casing, Paint p, float[] dash, float bx0, float by0, float bx1, float by1) {
        if (n < 2) return;
        float m = 16 * dp;
        float cx0 = bx0 - m, cy0 = by0 - m, cx1 = bx1 + m, cy1 = by1 + m;
        float minStep = 2 * dp;
        float period = dash != null ? dash[0] + dash[1] : 0;
        path.reset();
        int nr = 0;
        Path run = null;
        boolean open = false;
        float lx = 0, ly = 0;
        float px = (float) (xs[0] * world - ox), py = (float) (ys[0] * world - oy);
        double len = 0;
        for (int i = 1; i < n; i++) {
            float x = (float) (xs[i] * world - ox), y = (float) (ys[i] * world - oy);
            boolean vis = !((px < cx0 && x < cx0) || (px > cx1 && x > cx1) || (py < cy0 && y < cy0) || (py > cy1 && y > cy1));
            if (vis) {
                if (!open) {
                    path.moveTo(px, py);
                    if (dash != null) {
                        if (nr == runs.size()) { runs.add(new Path()); runPhase.add(0f); }
                        run = runs.get(nr);
                        run.reset();
                        run.moveTo(px, py);
                        runPhase.set(nr, (float) (len % period));
                        nr++;
                    }
                    lx = px; ly = py; open = true;
                }
                if (i == n - 1 || Math.abs(x - lx) >= minStep || Math.abs(y - ly) >= minStep) {
                    path.lineTo(x, y);
                    if (run != null) run.lineTo(x, y);
                    lx = x; ly = y;
                }
            } else if (open) {
                if (lx != px || ly != py) { path.lineTo(px, py); if (run != null) run.lineTo(px, py); }
                open = false; run = null;
            }
            if (dash != null) { float dx = x - px, dy = y - py; len += Math.sqrt(dx * dx + dy * dy); }
            px = x; py = y;
        }
        if (open && (lx != px || ly != py)) { path.lineTo(px, py); if (run != null) run.lineTo(px, py); }
        if (path.isEmpty()) return;
        c.drawPath(path, casing);
        if (dash == null) { c.drawPath(path, p); return; }
        for (int k = 0; k < nr; k++) {
            p.setPathEffect(new DashPathEffect(dash, runPhase.get(k)));
            c.drawPath(runs.get(k), p);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        lastTouch = System.currentTimeMillis();
        if (e.getAction() == MotionEvent.ACTION_DOWN) scaled = false;
        else if ((e.getAction() & MotionEvent.ACTION_MASK) == MotionEvent.ACTION_POINTER_DOWN) scaled = true;
        sgd.onTouchEvent(e);
        if (!sgd.isInProgress()) gd.onTouchEvent(e);
        return true;
    }

    // ------------------------------------------------------------ tile loading

    private final class Loader extends Thread {
        private final LinkedList<Long> q = new LinkedList<Long>();
        private volatile boolean stop;
        Loader() {
            setDaemon(true);
            setPriority(Thread.MIN_PRIORITY + 1);
        }

        private final TileDecoder dec = new TileDecoder();

        void want(ArrayList<Long> keys) {
            synchronized (q) {
                q.clear();
                q.addAll(keys);
                q.notify();
            }
        }

        void quit() {
            stop = true;
            synchronized (q) { q.notify(); }
        }

        @Override
        public void run() {
            while (!stop) {
                final long key;
                synchronized (q) {
                    while (q.isEmpty() && !stop) {
                        try { q.wait(); } catch (InterruptedException e) { return; }
                    }
                    if (stop) return;
                    key = q.removeFirst();
                }
                final TileSource s = src;
                if (s == null) continue;
                if ((key & Labels.FLAG) != 0) {
                    int lz = (int) ((key >> 48) & 0xFF), tx = (int) ((key >> 24) & 0xFFFFFF), ty = (int) (key & 0xFFFFFF);
                    final java.util.ArrayList<Labels.L> list = s.labels(lz, tx, ty);
                    post(new Runnable() {
                        @Override public void run() {
                            if (src != s) return;
                            labels.put(key, list);
                            lblDirty = true;
                            invalidate();
                        }
                    });
                    continue;
                }
                int z = (int) (key >> 48), x = (int) ((key >> 24) & 0xFFFFFF), y = (int) (key & 0xFFFFFF);
                byte[] data = s.get(z, x, y);
                Bitmap bm = null;
                if (data != null) {
                    try { bm = dec.decode(data); }
                    catch (OutOfMemoryError e) { bm = null; }
                    catch (Exception e) { bm = null; }     // corrupted tile
                }
                final Bitmap result = bm;
                post(new Runnable() {
                    @Override public void run() {
                        if (src != s) { if (result != null) result.recycle(); return; }
                        if (result != null) {
                            if (cache.containsKey(key)) result.recycle();
                            else cache.put(key, result);
                        }
                        else {
                            if (missing.size() > 2000) missing.clear();
                            missing.add(key);
                        }
                        invalidate();
                    }
                });
            }
        }
    }
}
