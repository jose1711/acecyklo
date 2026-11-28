package sk.acecyklo;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Bitmap;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Locale;

/**
 * Benchmark of tile reading and decoding (for development): adb shell am start -n sk.acecyklo/.MainActivity
 *   -e bench "map1.mbtiles,map2.mbtiles" [-e benchz 16]
 * The same tiles (by the first map) from all maps, 3 rounds; the result in AceCyklo/bench.txt.
 */
final class Bench {
    static void run(String files, int z) {
        StringBuilder out = new StringBuilder();
        try {
            String[] fs = files.split(",");
            ArrayList<int[]> keys = new ArrayList<int[]>();
            SQLiteDatabase db0 = open(fs[0]);
            Cursor c = db0.rawQuery("SELECT tile_column, tile_row FROM tiles WHERE zoom_level=" + z
                    + " ORDER BY tile_column * 7919 + tile_row * 104729 % 1000003 LIMIT 40", null);
            while (c.moveToNext()) keys.add(new int[]{c.getInt(0), c.getInt(1)});
            c.close();
            db0.close();
            out.append(String.format(Locale.US, "z%d, tiles %d\n", z, keys.size()));
            TileDecoder dec = new TileDecoder();
            for (int round = 0; round < 3; round++) {
                for (String f : fs) {
                    SQLiteDatabase db = open(f);
                    long tr = 0, td = 0, bytes = 0;
                    int ok = 0;
                    for (int[] k : keys) {
                        long a = System.nanoTime();
                        Cursor q = db.rawQuery("SELECT tile_data FROM tiles WHERE zoom_level=" + z
                                + " AND tile_column=" + k[0] + " AND tile_row=" + k[1], null);
                        byte[] d = q.moveToFirst() ? q.getBlob(0) : null;
                        q.close();
                        long b = System.nanoTime();
                        if (d == null) continue;
                        Bitmap bm = dec.decode(d);
                        long e = System.nanoTime();
                        if (bm != null) { ok++; bm.recycle(); }
                        tr += b - a; td += e - b; bytes += d.length;
                    }
                    db.close();
                    int n = Math.max(1, ok);
                    out.append(String.format(Locale.US, "round %d %-28s read %5.1f ms  decode %5.1f ms  total %5.1f ms  %5.1f KB  (ok %d)\n",
                            round + 1, f, tr / 1e6 / n, td / 1e6 / n, (tr + td) / 1e6 / n, bytes / 1024.0 / n, ok));
                }
            }
        } catch (Throwable t) {
            out.append("error: ").append(t).append('\n');
        }
        android.util.Log.i("AceBench", out.toString());
        try {
            FileOutputStream o = new FileOutputStream(new File(Storage.root(), "bench.txt"));
            o.write(out.toString().getBytes("UTF-8"));
            o.close();
        } catch (Exception e) { /* SD card */ }
    }

    private static SQLiteDatabase open(String name) {
        return SQLiteDatabase.openDatabase(new File(Storage.dir(Storage.MAPS), name.trim()).getPath(), null,
                SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
    }
}
