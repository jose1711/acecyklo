package sk.acecyklo;

import android.os.Environment;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;

/** Folders on the SD card: AceCyklo/maps, AceCyklo/tracks, AceCyklo/navigation, AceCyklo/notes. */
final class Storage {
    private Storage() {}

    static final String MAPS = "maps", TRACKS = "tracks", NAVIGATION = "navigation", NOTES = "notes";
    /** Folders and files of AceCyklo before 1.16 (Slovak names) -> new names. */
    private static final String[][] OLD = {
        {"mapy", MAPS}, {"trasy", TRACKS}, {"navigacia", NAVIGATION}, {"poznamky", NOTES},
        {"body.txt", "points.txt"}, {"znacky.txt", "marks.txt"},
        {"notes/poznamky.txt", "notes/notes.txt"}, {"notes/poznamky.gpx", "notes/notes.gpx"},
    };

    static boolean ok() {
        return Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState());
    }

    static File root() { return new File(Environment.getExternalStorageDirectory(), "AceCyklo"); }

    static File dir(String name) {
        File d = new File(new File(Environment.getExternalStorageDirectory(), "AceCyklo"), name);
        if (!d.exists()) d.mkdirs();
        return d;
    }

    static void init() {
        if (!ok()) return;
        migrate();
        dir(MAPS);
        dir(TRACKS);
        dir(NAVIGATION);
    }

    /** Renames the folders and files of older versions (only when the new name does not exist yet). */
    private static void migrate() {
        File r = root();
        for (String[] o : OLD) {
            File a = new File(r, o[0]), b = new File(r, o[1]);
            if (a.exists() && !b.exists()) a.renameTo(b);
        }
    }

    /** A path saved by an older version (settings) -> the path after migrate(). */
    static String migratePath(String p) {
        if (p == null) return null;
        String r = root().getPath() + "/";
        for (String[] o : OLD) {
            if (p.startsWith(r + o[0] + "/")) return r + o[1] + p.substring(r.length() + o[0].length());
        }
        return p;
    }

    /** Files with the given extension, sorted by name (newest GPX on top). */
    static File[] list(File dir, String ext, boolean newestFirst) {
        File[] all = dir.listFiles();
        ArrayList<File> out = new ArrayList<File>();
        if (all != null) for (File f : all) {
            if (f.isFile() && f.getName().toLowerCase().endsWith(ext)) out.add(f);
        }
        File[] arr = out.toArray(new File[out.size()]);
        Arrays.sort(arr);
        if (newestFirst) {
            for (int i = 0, j = arr.length - 1; i < j; i++, j--) { File t = arr[i]; arr[i] = arr[j]; arr[j] = t; }
        }
        return arr;
    }
}
