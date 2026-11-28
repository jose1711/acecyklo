package sk.acecyklo;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;

/**
 * Editable cells with values. The layout is the text "spd,dist|tmov,avg":
 * rows separated by '|', fields in a row by ','.
 * In map mode it is a strip above the map, in the "data only" mode it fills the screen.
 */
public class Dashboard extends View {

    public interface EditListener { void onEditCell(int row, int col); }

    static final int MAX_ROWS = 8, MAX_COLS = 4;

    private final ArrayList<ArrayList<String>> rows = new ArrayList<ArrayList<String>>();
    private boolean full, night;
    private final float dp;
    private final Paint bg = new Paint(), line = new Paint(), label = new Paint(), value = new Paint(), unit = new Paint();
    private final GestureDetector gd;
    Tracker tracker;
    EditListener editListener;
    MapView map;

    public Dashboard(Context c) {
        super(c);
        dp = c.getResources().getDisplayMetrics().density;
        label.setAntiAlias(true);
        label.setTextSize(12 * dp);
        value.setAntiAlias(true);
        value.setTypeface(Typeface.DEFAULT_BOLD);
        unit.setAntiAlias(true);
        unit.setTextSize(12 * dp);
        line.setStrokeWidth(Math.max(1, dp));
        applyColors();
        gd = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }
            @Override public void onLongPress(MotionEvent e) {
                int r = rowAt(e.getY());
                if (r < 0) return;
                int n = rows.get(r).size();
                int col = (int) (e.getX() / (getWidth() / (float) n));
                if (col >= n) col = n - 1;
                if (editListener != null) editListener.onEditCell(r, col);
            }
        });
    }

    // ------------------------------------------------------------ layout

    void setLayout(String cfg) {
        rows.clear();
        if (cfg != null && cfg.length() > 0) {
            for (String r : cfg.split("\\|")) {
                ArrayList<String> row = new ArrayList<String>();
                for (String f : r.split(",")) if (f.length() > 0) row.add(f);
                if (!row.isEmpty()) rows.add(row);
            }
        }
        changed();
    }

    String getLayout() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < rows.size(); i++) {
            if (i > 0) sb.append('|');
            ArrayList<String> r = rows.get(i);
            for (int j = 0; j < r.size(); j++) {
                if (j > 0) sb.append(',');
                sb.append(r.get(j));
            }
        }
        return sb.toString();
    }

    String cell(int r, int c) { return rows.get(r).get(c); }
    int rowCount() { return rows.size(); }

    void setCell(int r, int c, String id) { rows.get(r).set(c, id); changed(); }

    boolean addCell(int r, int c, String id) {
        if (rows.get(r).size() >= MAX_COLS) return false;
        rows.get(r).add(c + 1, id);
        changed();
        return true;
    }

    boolean addRow(int after, String id) {
        if (rows.size() >= MAX_ROWS) return false;
        ArrayList<String> row = new ArrayList<String>();
        row.add(id);
        rows.add(Math.min(after + 1, rows.size()), row);
        changed();
        return true;
    }

    void removeCell(int r, int c) {
        rows.get(r).remove(c);
        if (rows.get(r).isEmpty()) rows.remove(r);
        changed();
    }

    void moveRow(int r, int delta) {
        int t = r + delta;
        if (t < 0 || t >= rows.size()) return;
        ArrayList<String> x = rows.remove(r);
        rows.add(t, x);
        changed();
    }

    void setFull(boolean f) { full = f; changed(); }

    void setNight(boolean n) { night = n; applyColors(); invalidate(); }

    private void changed() { requestLayout(); invalidate(); }

    /** The rows cover the whole area with an opaque background -> the map under the panel is not drawn when the panel redraws. */
    @Override public boolean isOpaque() { return tracker != null && !rows.isEmpty(); }

    private void applyColors() {
        if (night) {
            bg.setColor(0xFF000000);   // opaque: redrawing the panel does not redraw the map under it
            line.setColor(0xFF505050);
            label.setColor(0xFFB0B0B0);
            value.setColor(0xFFFFFFFF);
            unit.setColor(0xFFB0B0B0);
        } else {
            // high contrast for sunlight
            bg.setColor(0xFFFFFFFF);
            line.setColor(0xFF909090);
            label.setColor(0xFF404040);
            value.setColor(0xFF000000);
            unit.setColor(0xFF404040);
        }
    }

    // ------------------------------------------------------------ dimensions

    private float rowH(int r, int totalH) {
        if (full) return rows.isEmpty() ? 0 : totalH / (float) rows.size();
        int n = rows.get(r).size();
        switch (n) {
            case 1: return 76 * dp;
            case 2: return 62 * dp;
            case 3: return 54 * dp;
            default: return 48 * dp;
        }
    }

    private int rowAt(float y) {
        float top = 0;
        for (int r = 0; r < rows.size(); r++) {
            float h = rowH(r, getHeight());
            if (y >= top && y < top + h) return r;
            top += h;
        }
        return -1;
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        int w = MeasureSpec.getSize(wSpec);
        int h = MeasureSpec.getSize(hSpec);
        if (!full) {
            float sum = 0;
            for (int r = 0; r < rows.size(); r++) sum += rowH(r, h);
            h = Math.round(sum);
        }
        setMeasuredDimension(w, h);
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        if (map != null) map.setTopInset(full ? 0 : h);
    }

    // ------------------------------------------------------------ drawing

    @Override
    protected void onDraw(Canvas c) {
        if (tracker == null) return;
        int w = getWidth();
        float top = 0;
        float pad = 4 * dp;
        for (int r = 0; r < rows.size(); r++) {
            ArrayList<String> row = rows.get(r);
            float h = r == rows.size() - 1 ? getHeight() - top : rowH(r, getHeight());   // the last row down to the bottom
            float cw = w / (float) row.size();
            c.drawRect(0, top, w, top + h, bg);
            for (int i = 0; i < row.size(); i++) {
                String id = row.get(i);
                float x = i * cw;
                if (i > 0) c.drawLine(x, top, x, top + h, line);
                c.drawText(Fields.label(id), x + pad, top + pad - label.ascent(), label);

                String v = Fields.value(id, tracker);
                String u = Fields.unit(id, tracker);
                float labelH = label.descent() - label.ascent() + pad;
                float availH = h - labelH - pad;
                float uw = u.length() > 0 ? unit.measureText(u) + pad : 0;
                float availW = cw - 2 * pad - uw;
                float size = availH * 1.25f;
                value.setTextSize(size);
                float vw = value.measureText(v);
                if (vw > availW && vw > 0) { size *= availW / vw; value.setTextSize(size); vw = value.measureText(v); }
                float base = top + labelH + (availH - (value.descent() + value.ascent())) / 2f;
                float vx = x + (cw - vw - uw) / 2f;
                c.drawText(v, vx, base, value);
                if (uw > 0) c.drawText(u, vx + vw + pad, base, unit);
            }
            top += h;
            c.drawLine(0, top - 0.5f, w, top - 0.5f, line);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        gd.onTouchEvent(e);
        return true;
    }
}
