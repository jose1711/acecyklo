package sk.acecyklo;

import android.location.Location;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

/**
 * Quick marks when mapping on foot: tap = a new object (bench, bin, lamp...) with its position into
 * points.txt (line "mark", the link column holds the tags). tools/to_josm.py turns them into links
 * that add the node in JOSM. The list of marks is in AceCyklo/marks.txt (Name TAB tag=value;tag=value),
 * value "?" = ask (e.g. a house number).
 */
final class Marks {
    static final class Preset {
        String name, tags;
        Preset(String n, String t) { name = n; tags = t; }
        boolean asks() { return tags.contains("=?"); }
    }

    static final class Mark {
        double lat, lon;
        String name;
    }

    private static final int[] DEFAULT_NAMES = {
        R.string.mark_bench, R.string.mark_bin, R.string.mark_lamp, R.string.mark_tree, R.string.mark_hydrant,
        R.string.mark_bike_parking, R.string.mark_recycling, R.string.mark_bollard, R.string.mark_entrance,
        R.string.mark_housenumber,
    };
    private static final String[] DEFAULT_TAGS = {
        "amenity=bench", "amenity=waste_basket", "highway=street_lamp", "natural=tree", "emergency=fire_hydrant",
        "amenity=bicycle_parking", "amenity=recycling;recycling_type=container", "barrier=bollard", "entrance=yes",
        "addr:housenumber=?",
    };
    /** points.txt line kind of a mark; "znacka" in files of AceCyklo before 1.16 */
    static final String KIND = "mark", KIND_OLD = "znacka";

    final ArrayList<Preset> presets = new ArrayList<Preset>();
    final ArrayList<Mark> list = new ArrayList<Mark>();
    Preset last;

    /** Loads the marks (creates the file with the defaults) and the marks already written to points.txt (for the map). */
    void load() {
        presets.clear();
        list.clear();
        if (!Storage.ok()) { defaults(); return; }
        File f = new File(Storage.root(), "marks.txt");
        if (!f.exists()) writeDefaults(f);
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            for (String line; (line = r.readLine()) != null; ) {
                line = line.trim();
                if (line.length() == 0 || line.startsWith("#")) continue;
                int k = line.indexOf('\t');
                if (k <= 0 || k == line.length() - 1) continue;
                presets.add(new Preset(line.substring(0, k).trim(), line.substring(k + 1).trim()));
            }
            r.close();
        } catch (Exception e) { /* defaults below */ }
        if (presets.isEmpty()) defaults();
        File b = new File(Storage.root(), "points.txt");
        if (!b.exists()) return;
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(b), "UTF-8"));
            for (String line; (line = r.readLine()) != null; ) {
                String[] p = line.split("\t");
                if (p.length < 6 || !KIND.equals(p[1]) && !KIND_OLD.equals(p[1])) continue;
                String[] ll = p[5].split(",");
                if (ll.length != 2) continue;
                try {
                    Mark m = new Mark();
                    m.lat = Double.parseDouble(ll[0]);
                    m.lon = Double.parseDouble(ll[1]);
                    m.name = p[3];
                    list.add(m);
                } catch (NumberFormatException e) { /* corrupted line */ }
            }
            r.close();
        } catch (Exception e) { /* no marks on the map */ }
    }

    private void defaults() {
        for (int i = 0; i < DEFAULT_TAGS.length; i++) presets.add(new Preset(App.s(DEFAULT_NAMES[i]), DEFAULT_TAGS[i]));
    }

    private void writeDefaults(File f) {
        try {
            Writer w = new OutputStreamWriter(new FileOutputStream(f), "UTF-8");
            w.write(App.s(R.string.marks_file_header));
            for (int i = 0; i < DEFAULT_TAGS.length; i++) w.write(App.s(DEFAULT_NAMES[i]) + "\t" + DEFAULT_TAGS[i] + "\n");
            w.close();
        } catch (Exception e) { /* SD card */ }
    }

    /** Tags with the value filled in for "?". */
    static String fill(String tags, String value) {
        return tags.replace("=?", "=" + value.replace('\t', ' ').replace(';', ',').trim());
    }

    /** Writes a mark; returns an error or null. */
    String add(Preset p, String tags, Location fix) {
        if (fix == null) return App.s(R.string.mark_no_gps);
        if (!Storage.ok()) return App.s(R.string.sd_unavailable);
        String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(fix.getTime()));
        String name = p.name;
        int q = tags.indexOf("addr:housenumber=");
        if (p.asks() && q >= 0) name = p.name + " " + tags.substring(q + 17).split(";")[0];
        String line = ts + "\t" + KIND + "\t-\t" + name + "\t" + tags + "\t"
                + String.format(Locale.US, "%.6f,%.6f", fix.getLatitude(), fix.getLongitude())
                + "\t" + Math.round(fix.getAccuracy()) + "\n";
        try {
            Writer out = new OutputStreamWriter(new FileOutputStream(new File(Storage.root(), "points.txt"), true), "UTF-8");
            out.write(line);
            out.close();
        } catch (Exception e) {
            return App.s(R.string.write_failed);
        }
        Mark m = new Mark();
        m.lat = fix.getLatitude();
        m.lon = fix.getLongitude();
        m.name = name;
        list.add(m);
        last = p;
        return null;
    }
}
