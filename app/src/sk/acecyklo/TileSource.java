package sk.acecyklo;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.File;

/** Offline map in the MBTiles format (SQLite, TMS Y axis). */
final class TileSource {
    final String name;
    int minZoom = 0, maxZoom = 18;
    /** [minLon, minLat, maxLon, maxLat] or null */
    double[] bounds;
    /** the map has a labels table (tools/map/labels.py) */
    boolean hasLabels;
    /** the labels have an icon column and the map carries an icon font (table icons); null = no icons */
    byte[] iconFont;
    private boolean hasIcons;
    /** table names: labels/icons, in maps made before AceCyklo 1.16 popisy/ikony */
    private String labelTable = "labels", iconTable = "icons";
    private SQLiteDatabase db;

    TileSource(File f) {
        name = f.getName();
        db = SQLiteDatabase.openDatabase(f.getPath(), null,
                SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
        boolean haveMin = false, haveMax = false;
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT name, value FROM metadata", null);
            while (c.moveToNext()) {
                String k = c.getString(0), v = c.getString(1);
                if (k == null || v == null) continue;
                try {
                    if (k.equals("minzoom")) { minZoom = Integer.parseInt(v.trim()); haveMin = true; }
                    else if (k.equals("maxzoom")) { maxZoom = Integer.parseInt(v.trim()); haveMax = true; }
                    else if (k.equals("bounds")) {
                        String[] p = v.split(",");
                        if (p.length == 4) bounds = new double[]{
                            Double.parseDouble(p[0].trim()), Double.parseDouble(p[1].trim()),
                            Double.parseDouble(p[2].trim()), Double.parseDouble(p[3].trim())};
                    }
                } catch (NumberFormatException e) { /* ignore */ }
            }
        } catch (Exception e) {
            // some tools do not fill in the metadata
        } finally {
            if (c != null) c.close();
        }
        if (!haveMin || !haveMax) {
            // MIN and MAX in one query = a scan of the whole table (tens of seconds on an SD card);
            // ORDER BY ... LIMIT 1 uses the index
            c = null;
            try {
                if (!haveMin) {
                    c = db.rawQuery("SELECT zoom_level FROM tiles ORDER BY zoom_level ASC LIMIT 1", null);
                    if (c.moveToFirst()) minZoom = c.getInt(0);
                    c.close(); c = null;
                }
                if (!haveMax) {
                    c = db.rawQuery("SELECT zoom_level FROM tiles ORDER BY zoom_level DESC LIMIT 1", null);
                    if (c.moveToFirst()) maxZoom = c.getInt(0);
                }
            } finally {
                if (c != null) c.close();
            }
        }
        c = null;
        try {
            c = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name IN ('labels', 'popisy')", null);
            hasLabels = c.moveToFirst();
            if (hasLabels && c.getString(0).equals("popisy")) { labelTable = "popisy"; iconTable = "ikony"; }
        } catch (Exception e) {
            hasLabels = false;
        } finally {
            if (c != null) c.close();
        }
        if (hasLabels) {
            c = null;
            try {
                c = db.rawQuery("SELECT font FROM " + iconTable + " LIMIT 1", null);
                if (c.moveToFirst()) iconFont = c.getBlob(0);
                hasIcons = iconFont != null && iconFont.length > 0;
            } catch (Exception e) {
                hasIcons = false;   // an older map without icons
            } finally {
                if (c != null) c.close();
            }
        }
        if (bounds == null) {
            // estimate from the tiles at a middle zoom (at the highest there are too many to scan)
            int bz = Math.max(minZoom, Math.min(maxZoom, 10));
            c = null;
            try {
                c = db.rawQuery("SELECT MIN(tile_column), MAX(tile_column), MIN(tile_row), MAX(tile_row) FROM tiles WHERE zoom_level=" + bz, null);
                if (c.moveToFirst() && !c.isNull(0)) {
                    int n = 1 << bz;
                    double x0 = c.getInt(0) / (double) n, x1 = (c.getInt(1) + 1) / (double) n;
                    double y0 = (n - 1 - c.getInt(3)) / (double) n, y1 = (n - c.getInt(2)) / (double) n;
                    bounds = new double[]{Geo.lon(x0), Geo.lat(y1), Geo.lon(x1), Geo.lat(y0)};
                }
            } catch (Exception e) {
                // ignore
            } finally {
                if (c != null) c.close();
            }
        }
    }

    synchronized byte[] get(int z, int x, int y) {
        if (db == null) return null;
        int ty = (1 << z) - 1 - y;
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT tile_data FROM tiles WHERE zoom_level=" + z
                    + " AND tile_column=" + x + " AND tile_row=" + ty, null);
            if (c.moveToFirst()) return c.getBlob(0);
        } catch (Exception e) {
            // corrupted tile
        } finally {
            if (c != null) c.close();
        }
        return null;
    }

    /** Labels of one tile (XYZ) of level lz; null on an error. */
    synchronized java.util.ArrayList<Labels.L> labels(int lz, int tx, int ty) {
        if (db == null || !hasLabels) return null;
        java.util.ArrayList<Labels.L> out = new java.util.ArrayList<Labels.L>();
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT kind, minz, prio, name, pts, " + (hasIcons ? "icon" : "0")
                    + " FROM " + labelTable + " WHERE lz=" + lz
                    + " AND tx=" + tx + " AND ty=" + ty, null);
            while (c.moveToNext()) {
                byte[] b = c.getBlob(4);
                if (b == null || b.length < 8) continue;
                Labels.L l = new Labels.L();
                l.kind = c.getInt(0);
                l.minz = c.getInt(1);
                l.prio = c.getInt(2);
                l.name = c.getString(3);
                l.icon = c.isNull(5) ? 0 : c.getInt(5);
                if (l.name == null || l.kind < 0 || l.kind > 7) continue;
                int n = b.length / 8;
                l.x = new double[n];
                l.y = new double[n];
                for (int i = 0; i < n; i++) {
                    l.x[i] = le(b, i * 8) / 1073741824.0;
                    l.y[i] = le(b, i * 8 + 4) / 1073741824.0;
                }
                out.add(l);
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.close();
        }
        return out;
    }

    private static int le(byte[] b, int o) {
        return (b[o] & 0xFF) | (b[o + 1] & 0xFF) << 8 | (b[o + 2] & 0xFF) << 16 | (b[o + 3] & 0xFF) << 24;
    }

    synchronized void close() {
        if (db != null) db.close();
        db = null;
    }
}
