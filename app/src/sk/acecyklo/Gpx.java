package sk.acecyklo;

import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;

/** Reading a GPX route and repairing unfinished recordings. */
final class Gpx {
    private Gpx() {}

    /** A point of interest (wpt) with a description. */
    static final class Wpt {
        double lat, lon;
        String name = "", cmt = "", desc = "", link = "", type = "";
    }

    static final class Route {
        double[] lat = new double[512], lon = new double[512];
        int n;
        final ArrayList<Wpt> wpts = new ArrayList<Wpt>();

        void add(double la, double lo) {
            if (n == lat.length) {
                double[] a = new double[n * 2], b = new double[n * 2];
                System.arraycopy(lat, 0, a, 0, n);
                System.arraycopy(lon, 0, b, 0, n);
                lat = a; lon = b;
            }
            lat[n] = la; lon[n] = lo; n++;
        }

        void trim() {
            double[] a = new double[n], b = new double[n];
            System.arraycopy(lat, 0, a, 0, n);
            System.arraycopy(lon, 0, b, 0, n);
            lat = a; lon = b;
        }
    }

    /** Reads the trkpt/rtept points (if there are none, then wpt) and the list of wpt with descriptions. */
    static Route parse(File f) throws Exception {
        Route track = new Route(), wpts = new Route();
        InputStream in = new BufferedInputStream(new FileInputStream(f), 8192);
        try {
            XmlPullParser p = Xml.newPullParser();
            p.setInput(in, null);
            int ev;
            while ((ev = p.next()) != XmlPullParser.END_DOCUMENT) {
                if (ev != XmlPullParser.START_TAG) continue;
                String name = p.getName();
                boolean pt = "trkpt".equals(name) || "rtept".equals(name);
                boolean wp = "wpt".equals(name);
                if (!pt && !wp) continue;
                String la = p.getAttributeValue(null, "lat"), lo = p.getAttributeValue(null, "lon");
                if (la == null || lo == null) continue;
                double dla, dlo;
                try {
                    dla = Double.parseDouble(la);
                    dlo = Double.parseDouble(lo);
                } catch (NumberFormatException e) { continue; }
                (pt ? track : wpts).add(dla, dlo);
                if (wp) {
                    Wpt w = readWpt(p);
                    w.lat = dla;
                    w.lon = dlo;
                    track.wpts.add(w);
                }
            }
        } finally {
            in.close();
        }
        Route r = track.n > 0 ? track : wpts;
        if (r != track) r.wpts.addAll(track.wpts);
        r.trim();
        return r;
    }

    /** Reads the sub-elements of a wpt up to its end tag. */
    private static Wpt readWpt(XmlPullParser p) throws Exception {
        Wpt w = new Wpt();
        int depth = p.getDepth();
        int ev;
        while ((ev = p.next()) != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.END_TAG && p.getDepth() == depth) break;
            if (ev != XmlPullParser.START_TAG || p.getDepth() != depth + 1) continue;
            String n = p.getName();
            if ("link".equals(n)) {
                String href = p.getAttributeValue(null, "href");
                if (href != null) w.link = href;
                continue;
            }
            if (!"name".equals(n) && !"cmt".equals(n) && !"desc".equals(n) && !"type".equals(n)) continue;
            String txt = p.nextText();
            txt = txt == null ? "" : txt.trim();
            if ("name".equals(n)) w.name = txt;
            else if ("cmt".equals(n)) w.cmt = txt;
            else if ("desc".equals(n)) w.desc = txt;
            else w.type = txt;
        }
        return w;
    }

    /**
     * Spoken cues for a route (file &lt;route&gt;.cues next to the GPX, made by tools/cues.py;
     * AceCyklo before 1.16 used &lt;route&gt;.pokyny).
     * Line: position_m TAB lead_m TAB text_ahead TAB text_now TAB audio_ahead TAB audio_now;
     * '#' = comment, "point N file" = spoken name of a point (wpt index in the GPX).
     */
    static final class Cues {
        double[] pos, preDist;
        String[] pre, now;
        File[] preA, nowA;
        /** sounds of the point names by the order of wpt in the GPX */
        java.util.HashMap<Integer, File> wptName = new java.util.HashMap<Integer, File>();
        int n;
    }

    static Cues loadCues(File gpx) {
        String base = gpx.getName();
        if (base.toLowerCase().endsWith(".gpx")) base = base.substring(0, base.length() - 4);
        File f = new File(gpx.getParentFile(), base + ".cues");
        if (!f.exists()) f = new File(gpx.getParentFile(), base + ".pokyny");
        if (!f.exists()) return null;
        File dir = f.getParentFile();
        ArrayList<String[]> rows = new ArrayList<String[]>();
        Cues c = new Cues();
        try {
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new FileInputStream(f), "UTF-8"));
            String line;
            while ((line = r.readLine()) != null) {
                if (line.length() == 0 || line.charAt(0) == '#') continue;
                String[] p = line.split("\t", -1);
                if ((p[0].equals("point") || p[0].equals("bod")) && p.length >= 3) {
                    try { c.wptName.put(Integer.parseInt(p[1]), new File(dir, p[2])); } catch (NumberFormatException e) { }
                    continue;
                }
                if (p.length >= 6) rows.add(p);
            }
            r.close();
        } catch (Exception e) {
            return null;
        }
        int n = rows.size();
        c.n = n;
        c.pos = new double[n]; c.preDist = new double[n];
        c.pre = new String[n]; c.now = new String[n];
        c.preA = new File[n]; c.nowA = new File[n];
        for (int i = 0; i < n; i++) {
            String[] p = rows.get(i);
            try {
                c.pos[i] = Double.parseDouble(p[0]);
                c.preDist[i] = Double.parseDouble(p[1]);
            } catch (NumberFormatException e) { c.pos[i] = -1; }
            c.pre[i] = p[2];
            c.now[i] = p[3];
            c.preA[i] = p[4].length() > 0 ? new File(dir, p[4]) : null;
            c.nowA[i] = p[5].length() > 0 ? new File(dir, p[5]) : null;
        }
        return c;
    }

    /** If the app crashed during a ride, the GPX has no end tags - adds them. */
    static void repairAll(File dir) {
        File[] files = Storage.list(dir, ".gpx", false);
        for (File f : files) {
            try {
                long len = f.length();
                if (len == 0) continue;
                RandomAccessFile raf = new RandomAccessFile(f, "rw");
                // after a power loss FAT may write the length but not the data - the end is zeros (even tens of KB)
                long end = len;
                byte[] chunk = new byte[4096];
                while (end > 0) {
                    int n = (int) Math.min(chunk.length, end);
                    raf.seek(end - n);
                    raf.readFully(chunk, 0, n);
                    int k = n;
                    while (k > 0 && chunk[k - 1] == 0) k--;
                    end -= n - k;
                    if (k > 0) break;
                }
                int tail = (int) Math.min(16384, end);
                byte[] b = new byte[tail];
                raf.seek(end - tail);
                raf.readFully(b);
                boolean zeros = end < len;
                len = end;
                if (indexOf(b, "</gpx>") >= 0) {
                    if (zeros) raf.setLength(len);      // a complete file, only zeros after it
                    raf.close();
                    continue;
                }
                // after a power loss the file may end with a cut-off point or zeros (FAT) -
                // cut after the last complete point / segment / trk header
                int pt = lastEnd(b, "</trkpt>"), sg = lastEnd(b, "</trkseg>"), hd = lastEnd(b, "</type>");
                int cut = Math.max(pt, Math.max(sg, hd));
                if (cut < 0) { raf.close(); continue; }          // we do not know where the end is - better not touch it
                while (cut < tail && (b[cut] == '\n' || b[cut] == '\r')) cut++;
                raf.setLength(len - tail + cut);
                raf.seek(len - tail + cut);
                boolean segOpen = pt > sg;
                raf.write(((segOpen ? "</trkseg>\n" : "") + "</trk>\n</gpx>\n").getBytes("UTF-8"));
                raf.close();
            } catch (Exception e) { /* ignore */ }
        }
    }

    private static int indexOf(byte[] b, String s) {
        outer:
        for (int i = 0; i + s.length() <= b.length; i++) {
            for (int k = 0; k < s.length(); k++) if (b[i + k] != s.charAt(k)) continue outer;
            return i;
        }
        return -1;
    }

    /** Index after the last occurrence of s (or -1). */
    private static int lastEnd(byte[] b, String s) {
        outer:
        for (int i = b.length - s.length(); i >= 0; i--) {
            for (int k = 0; k < s.length(); k++) if (b[i + k] != s.charAt(k)) continue outer;
            return i + s.length();
        }
        return -1;
    }
}
