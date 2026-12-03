package sk.acecyklo;

import android.location.Location;
import android.media.MediaRecorder;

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
import java.util.TimeZone;

/**
 * Quick voice notes (POI to process later).
 * AceCyklo/notes/YYYY-MM-DD_HH-MM-SS.m4a (or .3gp), list notes.txt and notes.gpx
 * (points linking to the sound - can be opened in JOSM / another editor).
 */
final class Notes {
    static final long MAX_MS = 120000;

    /** A note on the map. */
    static final class Note {
        double lat, lon;
        long time;
        String file;
        int sec;
    }

    final ArrayList<Note> list = new ArrayList<Note>();
    /** Called after an automatic stop (length limit) - the app shows a message; may be null. */
    interface Listener { void onNoteSaved(Note n, boolean limit); }
    Listener listener;
    Tracker tracker;
    private MediaRecorder rec;
    private Note cur;
    private long recStart;
    private boolean loaded;

    boolean recording() { return rec != null; }

    long elapsed() { return rec == null ? 0 : System.currentTimeMillis() - recStart; }

    static File dir() { return Storage.dir(Storage.NOTES); }

    /** Starts recording; returns an error or null. */
    String start(Location fix) {
        if (rec != null) return null;
        if (!Storage.ok()) return App.s(R.string.sd_unavailable);
        load();
        long now = System.currentTimeMillis();
        String base = new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(new Date(now));
        Note n = new Note();
        n.time = now;
        n.lat = n.lon = Double.NaN;
        if (fix != null) { n.lat = fix.getLatitude(); n.lon = fix.getLongitude(); }
        // AAC is cleaner; if the phone cannot do it, AMR (phone quality, but works everywhere)
        for (int k = 0; k < 2; k++) {
            String ext = k == 0 ? ".m4a" : ".3gp";
            File f = new File(dir(), base + ext);
            for (int j = 2; f.exists(); j++) f = new File(dir(), base + "_" + j + ext);
            MediaRecorder r = new MediaRecorder();
            try {
                r.setAudioSource(MediaRecorder.AudioSource.MIC);
                if (k == 0) {
                    r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
                    r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                    r.setAudioSamplingRate(16000);
                    r.setAudioEncodingBitRate(32000);
                } else {
                    r.setOutputFormat(MediaRecorder.OutputFormat.THREE_GPP);
                    r.setAudioEncoder(MediaRecorder.AudioEncoder.AMR_NB);
                }
                r.setAudioChannels(1);
                r.setOutputFile(f.getPath());
                // the length limit also applies with the screen off / app in the background (the screen timer does not run then)
                r.setMaxDuration((int) MAX_MS);
                r.setOnInfoListener(new MediaRecorder.OnInfoListener() {
                    @Override public void onInfo(MediaRecorder mr, int what, int extra) {
                        if (what != MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED || mr != rec) return;
                        Location fx = tracker != null && tracker.hasFix() ? tracker.fix : null;
                        Note n = stop(fx);
                        if (tracker != null) tracker.vibrate(new long[]{0, 80, 100, 80});
                        if (listener != null) listener.onNoteSaved(n, true);
                    }
                });
                r.prepare();
                r.start();
                rec = r;
                n.file = f.getName();
                cur = n;
                recStart = now;
                return null;
            } catch (Exception e) {
                r.release();
                f.delete();
            }
        }
        return App.s(R.string.mic_failed);
    }

    /** Stops recording and saves the note; returns it (or null). */
    Note stop(Location fix) {
        if (rec == null) return null;
        Note n = cur;
        boolean ok = true;
        try { rec.stop(); } catch (Exception e) { ok = false; }   // too short recordings fail
        rec.release();
        rec = null;
        cur = null;
        if (!ok) { new File(dir(), n.file).delete(); return null; }
        n.sec = (int) Math.round((System.currentTimeMillis() - recStart) / 1000.0);
        if (Double.isNaN(n.lat) && fix != null) { n.lat = fix.getLatitude(); n.lon = fix.getLongitude(); }
        list.add(n);
        save(n);
        return n;
    }

    static boolean isPhoto(Note n) { return n.file != null && n.file.toLowerCase(Locale.US).endsWith(".jpg"); }

    /** A new file for a photo (YYYY-MM-DD_HH-MM-SS.jpg, _2... on a clash). */
    File newPhotoFile() {
        String base = new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(new Date());
        File f = new File(dir(), base + ".jpg");
        for (int j = 2; f.exists(); j++) f = new File(dir(), base + "_" + j + ".jpg");
        return f;
    }

    /** A saved photo as a note (sec = 0). */
    Note addPhoto(File f, Location fix) {
        load();
        Note n = new Note();
        n.time = System.currentTimeMillis();
        n.lat = n.lon = Double.NaN;
        if (fix != null) { n.lat = fix.getLatitude(); n.lon = fix.getLongitude(); }
        n.file = f.getName();
        n.sec = 0;
        list.add(n);
        save(n);
        return n;
    }

    /** Loads the existing notes (for the map). */
    void load() {
        if (loaded || !Storage.ok()) return;
        loaded = true;
        File f = new File(dir(), "notes.txt");
        if (!f.exists()) return;
        try {
            BufferedReader in = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            String line;
            while ((line = in.readLine()) != null) {
                String[] p = line.split("\t");
                if (p.length < 5) continue;
                try {
                    Note n = new Note();
                    n.time = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).parse(p[0]).getTime();
                    n.lat = p[1].length() > 0 ? Double.parseDouble(p[1]) : Double.NaN;
                    n.lon = p[2].length() > 0 ? Double.parseDouble(p[2]) : Double.NaN;
                    n.sec = Integer.parseInt(p[3]);
                    n.file = p[4];
                    list.add(n);
                } catch (Exception e) { /* bad line */ }
            }
            in.close();
        } catch (Exception e) { /* ignore */ }
    }

    private void save(Note n) {
        boolean pos = !Double.isNaN(n.lat);
        String line = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(n.time)) + "\t"
                + (pos ? String.format(Locale.US, "%.6f", n.lat) : "") + "\t"
                + (pos ? String.format(Locale.US, "%.6f", n.lon) : "") + "\t" + n.sec + "\t" + n.file + "\n";
        try {
            Writer out = new OutputStreamWriter(new FileOutputStream(new File(dir(), "notes.txt"), true), "UTF-8");
            out.write(line);
            out.close();
        } catch (Exception e) { /* SD card */ }
        writeGpx();
    }

    private void writeGpx() {
        SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        iso.setTimeZone(TimeZone.getTimeZone("UTC"));
        SimpleDateFormat hm = new SimpleDateFormat("d.M. HH:mm", Locale.US);
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
          .append("<gpx version=\"1.1\" creator=\"AceCyklo\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n");
        for (Note n : list) {
            if (Double.isNaN(n.lat)) continue;
            sb.append(String.format(Locale.US, "<wpt lat=\"%.6f\" lon=\"%.6f\">", n.lat, n.lon))
              .append("<time>").append(iso.format(new Date(n.time))).append("</time>")
              .append("<name>").append(App.s(isPhoto(n) ? R.string.gpx_photo : R.string.gpx_note)).append(' ')
              .append(hm.format(new Date(n.time))).append("</name>")
              .append("<desc>").append(isPhoto(n) ? App.s(R.string.gpx_photo_desc) : n.sec + " s").append(", ").append(n.file).append("</desc>")
              .append("<link href=\"").append(n.file).append("\"><text>").append(n.file).append("</text></link>")
              .append("</wpt>\n");
        }
        sb.append("</gpx>\n");
        try {
            File tmp = new File(dir(), "notes.gpx.tmp");
            Writer out = new OutputStreamWriter(new FileOutputStream(tmp), "UTF-8");
            out.write(sb.toString());
            out.close();
            tmp.renameTo(new File(dir(), "notes.gpx"));
        } catch (Exception e) { /* SD card */ }
    }
}
