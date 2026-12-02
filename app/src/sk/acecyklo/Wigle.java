package sk.acecyklo;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.location.Location;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Wi-Fi networks for wigle.net: while recording scans every few seconds and writes the networks seen
 * with the GPS position into AceCyklo/wigle/WigleWifi_*.csv (format WigleWifi-1.4, upload on wigle.net).
 * Wi-Fi must be on to scan (Android 2.3 has no scanning with Wi-Fi off): switched on for the ride
 * and back off at the end; a scan-only WifiLock keeps it alive with the display off.
 */
final class Wigle {
    static final String DIR = "wigle";
    /** Scan interval when moving / standing. */
    static final long SCAN_MS = 5000, SCAN_STILL_MS = 30000;
    /** A network is written again only after moving this far from its last row (or with a stronger signal). */
    static final float REPEAT_M = 30;

    private final Tracker t;
    private final Context ctx;
    private final Handler h = new Handler();
    /** The user switch (pref "wigle"). */
    boolean enabled;
    private boolean active, registered;
    private static final String WIFI_OWNED = "wigleEnabledRadio";
    private WifiManager wm;
    private WifiManager.WifiLock lock;
    private RandomAccessFile out;
    private long committedBytes;
    private boolean writeError;
    private File file;
    private long lastScan;
    /** BSSID -> {lat, lon, rssi} of the last written row. */
    private final HashMap<String, double[]> last = new HashMap<String, double[]>();
    /** Networks of this ride (unique BSSID) and written rows. */
    int networks, rows;
    // Bound the retry buffer on small phones if the SD card stays unavailable.
    private static final int MAX_PENDING_ROWS = 1024;
    private final StringBuilder pendingCsv = new StringBuilder();
    private final HashMap<String, double[]> pendingLast = new HashMap<String, double[]>();
    private int pendingRows;
    private boolean overflowReported;
    private final SimpleDateFormat utc = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);

    Wigle(Tracker t, Context c) {
        this.t = t;
        ctx = c;
        utc.setTimeZone(TimeZone.getTimeZone("UTC"));
    }

    private final BroadcastReceiver rx = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            // Older Android versions omit this extra. An explicit false means cached results.
            if (i.getBooleanExtra("resultsUpdated", true)) onResults();
        }
    };

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!active) return;
            long now = android.os.SystemClock.elapsedRealtime();
            if (lastScan == 0 || now - lastScan >= (t.moving ? SCAN_MS : SCAN_STILL_MS)) {
                lastScan = now;
                flushPending();
                if (t.hasFix()) {
                    try { wm.startScan(); } catch (Exception e) { /* ignore */ }
                }
            }
            h.postDelayed(this, 1000);
        }
    };

    /** Scanning on (recording and enabled) / off; the file stays open until close(). */
    void setActive(boolean on) {
        on = on && enabled;
        if (on == active) return;
        if (on) {
            try {
                wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
                if (wm == null) return;
                int state = wm.getWifiState();
                if (state == WifiManager.WIFI_STATE_UNKNOWN) return;
                if (state != WifiManager.WIFI_STATE_ENABLED && state != WifiManager.WIFI_STATE_ENABLING) {
                    SharedPreferences prefs = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE);
                    if (!prefs.edit().putBoolean(WIFI_OWNED, true).commit()) return;
                    if (!wm.setWifiEnabled(true)) {
                        restoreWifi(ctx);
                        return;
                    }
                }
                lock = wm.createWifiLock(WifiManager.WIFI_MODE_SCAN_ONLY, "AceCyklo:wigle");
                lock.setReferenceCounted(false);
                lock.acquire();
                ctx.registerReceiver(rx, new IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION));
                registered = true;
                active = true;
                lastScan = 0;
                h.post(tick);
                return;
            } catch (RuntimeException e) { /* unwind a partially completed activation below */ }
        }
        active = false;
        h.removeCallbacks(tick);
        if (registered) {
            ctx.unregisterReceiver(rx);
            registered = false;
        }
        if (lock != null) {
            try { if (lock.isHeld()) lock.release(); } catch (RuntimeException ignored) { }
            lock = null;
        }
        restoreWifi(ctx);
        flushPending();
    }

    /** The ownership flag survives a process kill and is cleared after the radio accepts restoration. */
    static void restoreWifi(Context ctx) {
        SharedPreferences prefs = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE);
        if (!prefs.getBoolean(WIFI_OWNED, false)) return;
        try {
            WifiManager wifi = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            if (wifi != null && wifi.setWifiEnabled(false)) prefs.edit().remove(WIFI_OWNED).commit();
        } catch (RuntimeException e) { /* retain the flag for the next recovery */ }
    }

    void close() {
        setActive(false);
        flushPending();
        if (pendingRows > 0) {
            android.widget.Toast.makeText(ctx, App.s(R.string.wigle_unsaved, pendingRows), android.widget.Toast.LENGTH_LONG).show();
            clearPending();
        }
        closeOutput();
        if (file != null && committedBytes == 0) file.delete();
        file = null;
        committedBytes = 0;
        writeError = false;
    }

    /** A new ride: counters from zero. */
    void reset() {
        last.clear();
        networks = rows = 0;
    }

    private void onResults() {
        if (!active || !t.hasFix()) return;
        Location f = t.fix;
        if (f.getAccuracy() > 50) return;
        List<ScanResult> list;
        try { list = wm.getScanResults(); } catch (Exception e) { return; }
        if (list == null || list.isEmpty()) return;
        double la = f.getLatitude(), lo = f.getLongitude();
        String time = utc.format(new Date(f.getTime()));
        String tail = "," + String.format(Locale.US, "%.7f,%.7f,%d,%d", la, lo,
                Math.round(f.hasAltitude() ? f.getAltitude() : 0), Math.round(f.getAccuracy())) + ",WIFI\n";
        for (ScanResult r : list) {
            if (r.BSSID == null) continue;
            String mac = r.BSSID.toLowerCase(Locale.US);
            double[] previous = pendingLast.get(mac);
            if (previous == null) previous = last.get(mac);
            if (previous != null && Geo.fastDist(la, lo, previous[0], previous[1]) < REPEAT_M && r.level <= previous[2]) continue;
            if (pendingRows >= MAX_PENDING_ROWS) {
                flushPending();
                if (pendingRows >= MAX_PENDING_ROWS) {
                    if (!overflowReported) android.widget.Toast.makeText(ctx, R.string.wigle_buffer_full, android.widget.Toast.LENGTH_LONG).show();
                    overflowReported = true;
                    return;
                }
            }
            pendingLast.put(mac, new double[]{la, lo, r.level});
            pendingCsv.append(mac).append(',').append(csv(r.SSID)).append(',').append(csv(r.capabilities)).append(',')
                      .append(time).append(',').append(channel(r.frequency)).append(',').append(r.level).append(tail);
            pendingRows++;
        }
        flushPending();
    }

    private void flushPending() {
        if (pendingRows == 0) return;
        try {
            if (out == null) open();
            out.write(pendingCsv.toString().getBytes("UTF-8"));
            committedBytes = out.getFilePointer();
        } catch (IOException e) {
            // A short write can leave half a CSV row. Restore the last complete batch.
            if (out != null) {
                try { out.setLength(committedBytes); } catch (IOException ignored) { /* retry on open */ }
            }
            closeOutput();
            reportWriteError();
            return;
        } catch (SecurityException e) {
            closeOutput();
            reportWriteError();
            return;
        }
        last.putAll(pendingLast);
        networks = last.size();
        rows += pendingRows;
        clearPending();
        writeError = false;
    }

    private void clearPending() {
        pendingLast.clear();
        pendingCsv.setLength(0);
        pendingRows = 0;
        overflowReported = false;
    }

    private void closeOutput() {
        if (out != null) {
            try { out.close(); } catch (IOException e) { reportWriteError(); }
            out = null;
        }
    }

    private void reportWriteError() {
        if (!writeError) android.widget.Toast.makeText(ctx, R.string.wigle_write_error, android.widget.Toast.LENGTH_LONG).show();
        writeError = true;
    }

    private void open() throws IOException {
        if (file == null || !file.exists()) {
            File dir = Storage.dir(DIR);
            String base = "WigleWifi_" + new SimpleDateFormat("yyyyMMddHHmmss", Locale.US).format(new Date());
            File candidate = new File(dir, base + ".csv");
            for (int i = 1; !candidate.createNewFile(); i++) candidate = new File(dir, base + "_" + i + ".csv");
            file = candidate;
            committedBytes = 0;
        }
        out = new RandomAccessFile(file, "rw");
        out.setLength(committedBytes);
        out.seek(committedBytes);
        if (committedBytes > 0) return;
        String ver = "?";
        try { ver = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName; } catch (Exception e) { }
        String header = "WigleWifi-1.4,appRelease=AceCyklo " + ver + ",model=" + Build.MODEL + ",release=" + Build.VERSION.RELEASE
                + ",device=" + Build.DEVICE + ",display=" + Build.DISPLAY + ",board=" + Build.BOARD + ",brand=" + Build.BRAND + "\n"
                + "MAC,SSID,AuthMode,FirstSeen,Channel,RSSI,CurrentLatitude,CurrentLongitude,AltitudeMeters,AccuracyMeters,Type\n";
        out.write(header.getBytes("UTF-8"));
    }

    static int channel(int f) {
        if (f == 2484) return 14;
        if (f >= 2412 && f < 2484) return (f - 2407) / 5;
        if (f >= 5000 && f < 6000) return (f - 5000) / 5;
        return 0;
    }

    private static String csv(String s) {
        if (s == null) return "";
        if (s.indexOf(',') < 0 && s.indexOf('"') < 0 && s.indexOf('\n') < 0 && s.indexOf('\r') < 0) return s;
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }
}
