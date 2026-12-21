package sk.acecyklo;

import android.content.Context;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.SystemClock;
import android.content.SharedPreferences;
import android.hardware.GeomagneticField;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.GpsSatellite;
import android.location.GpsStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Vibrator;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/** GPS, ride statistics and GPX writing. One instance per process. */
public class Tracker implements LocationListener, GpsStatus.Listener, SensorEventListener {

    public interface Listener {
        void onTrackerUpdate();
        /** You reached the target point (index into wp). */
        void onArrive(int i);
        /** Power-saving display: switch off (sleep) or wake up; msg = the reason. */
        void onSleepChange(boolean sleep, String msg);
        /** A spoken route cue (text to show). */
        void onCue(String text);
    }

    // sounds (at the alarm volume - audible even in silent mode)
    static final int T_NEAR = 1, T_ARRIVE = 2, T_SLEEP = 3, T_WAKE = 4, T_WARN = 5, T_OK = 6;

    /**
     * Walking mode (MENU -> Mode): the thresholds are adapted to walking (slow speed, points closer,
     * direction from the compass). Values: [bicycle, walking].
     */
    public boolean walk;

    /** Alerts: 0 = full, 1 = quiet in a vehicle (public transport), 2 = text only (no sound, vibration, voice). */
    public int alertMode = 1;
    /** Riding a vehicle: faster than vehicleSpeed() for 20 s; off after 60 s of walking/riding pace. */
    public boolean inVehicle;
    private long fastSince, slowSince;
    /** > 0 = battery and user-triggered feedback: always audible. */
    private int loud;

    /** Navigation alerts are silent now (only the text and the display). */
    public boolean quiet() { return alertMode == 2 || alertMode == 1 && inVehicle; }

    public void setAlertMode(int m) { alertMode = m; voice.muted = quiet(); }

    private float vehicleSpeed() { return walk ? 3.3f : 11f; }      // 12 / 40 km/h

    private void updateVehicle(Location loc, long now) {
        if (loc.getAccuracy() > 40) return;
        boolean was = inVehicle;
        if (speed > vehicleSpeed()) {
            slowSince = 0;
            if (fastSince == 0) fastSince = now;
            else if (now - fastSince > 20000) inVehicle = true;
        } else {
            fastSince = 0;
            // walking (or riding) pace, not a vehicle stopped at a stop
            boolean own = moving && speed < (walk ? 2.2f : 7f);
            if (!inVehicle || !own) slowSince = 0;
            else if (slowSince == 0) slowSince = now;
            else if (now - slowSince > 60000) inVehicle = false;
        }
        if (was != inVehicle) {
            voice.muted = quiet();
            if (voice.muted) voice.sayNow();
            if (alertMode == 1 && listener != null)
                listener.onCue(App.s(inVehicle ? R.string.vehicle_on : R.string.vehicle_off));
        }
    }
    private double w(double bike, double foot) { return walk ? foot : bike; }

    /** Spoken cues: "now" at this distance; off route above offWarnM() for at least 6 s. */
    double nowM() { return w(40, 15); }
    double offWarnM() { return w(40, 25); }

    /** No position for longer than GPS_LOST_MS while recording = a warning. */
    static final long GPS_LOST_MS = 60000;

    /** Power-saving display: switch off if the next change is farther than sleepMin(), wake up wakeBefore() before it. */
    double sleepMin() { return w(1500, 400); }
    double wakeBefore() { return w(500, 120); }
    double offRoute() { return w(50, 30); }
    static final double TURN_DEG = 35, TURN_ARM = 25;

    /** Radius of approaching (vibration) and arriving at a point in metres. */
    float nearM() { return (float) w(150, 40); }
    float arriveM() { return (float) w(30, 12); }
    /** Points farther from the route are optional (not navigated to automatically). */
    double optionalM() { return w(150, 80); }
    /** A target you passed by this many metres in the direction of travel is marked as skipped. */
    double passedM() { return w(150, 40); }
    /** Movement along the route from which the direction of travel is determined. */
    double dirM() { return w(150, 40); }
    /** The GPS chip of the Ace has the GPS week rollover bug (1024 weeks) - the time must be shifted. */
    static final long GPS_WEEK_ROLLOVER_MS = 1024L * 7 * 24 * 3600 * 1000;

    public static final int IDLE = 0, RECORDING = 1, PAUSED = 2;

    /** Below this speed (m/s) the ride counts as stopped (~3 km/h, walking ~1.3 km/h). */
    float movingSpeed() { return (float) w(0.8, 0.35); }
    /** From this speed the GPS direction is reliable. */
    float bearingSpeed() { return (float) w(1.2, 0.7); }

    private static Tracker inst;

    /** The existing instance or null (without creating it). */
    static Tracker peek() { return inst; }

    public static synchronized Tracker get(Context c) {
        if (inst == null) inst = new Tracker(c.getApplicationContext());
        return inst;
    }

    final Context ctx;
    final LocationManager lm;
    final PowerManager.WakeLock wakeLock;

    public int state = IDLE;
    public Listener listener;
    private boolean uiActive, gpsOn;

    // --- current state ---
    public Location fix;
    long fixTime;
    public float speed = -1;          // m/s, smoothed
    public float bearing = -1;
    public int satUsed, satSeen;
    public int battery = -1;
    public double alt = Double.NaN;   // smoothed altitude
    public boolean moving;

    // --- ride statistics ---
    public double distance, ascent, descent;
    public float maxSpeed;
    long movingMs, totalAcc, segStart, lastUpdTime;
    private Location lastAcc;
    private double altRef = Double.NaN;

    // gradient: ring buffer (distance, altitude)
    private final double[] slD = new double[64], slA = new double[64];
    private int slN, slHead;
    public double slope = Double.NaN;

    // recorded track for the map (normalized Mercator 0..1)
    public double[] tX = new double[2048], tY = new double[2048];
    public int tN;

    // GPX
    private Writer gpx;
    private FileOutputStream gpxOut;     // for fsync (FAT on the SD card keeps data in the cache)
    private long lastSync;
    public File gpxFile;
    private int gpxPoints, sinceFlush;
    private boolean segOpen;
    private final SimpleDateFormat iso;

    // the route to follow
    public double[] rX, rY, rLat, rLon, rCum;
    public String routeName;
    private int rIdx = -1;
    public double remaining = Double.NaN;
    /** position on the route (m from the start) and distance from the route (m) */
    public double rPos = Double.NaN, rOff = Double.NaN;
    /** Points only: the route line is ignored (no off-route warnings, cues, turns), the target is the nearest point. */
    public boolean free;
    /** distances (m from the start) of the turns and the end of the route */
    private double[] evCum;
    public int turnCount;

    // power-saving display
    public boolean autoSleep = true;
    public boolean screenSleep;
    public long sleepSuppressUntil;
    private long sleepCand;
    public double sleepLen;
    /** reason of the last wake-up (shown after the display turns on) */
    public String wakeMsg;

    // points of interest (wpt) and navigation to them
    public Gpx.Wpt[] wp;
    public boolean[] wDone;
    /** wp indexes sorted by position on the route */
    public int[] wOrd;
    /** position of a point on the route (m from the start) and distance from the route */
    public double[] wPos, wOff;
    /** skipped (passed) points - they drop out of the automatic choice */
    public boolean[] wSkip;
    /** target chosen manually (Navigate here) - the automatic choice does not change it */
    private boolean wManual;
    /** the current target was ahead of you already (only then can it be "passed") */
    private boolean wSeenAhead;
    /** direction of travel along the route: 1 forward, -1 backward, 0 unknown */
    public int rDir;
    private double dirRef = Double.NaN;
    private boolean loop;
    private String wKey;
    public int wTarget = -1;
    public float wDist = Float.NaN, wBrg = Float.NaN;
    private boolean wNear, wArrived;
    /** arrival while the UI was inactive - shown after returning */
    public int arrivePending = -1;
    private final Vibrator vib;
    private final PowerManager pm;

    // compass (for the direction when standing)
    private final SensorManager sm;
    private boolean compassOn;
    public float azimuth = Float.NaN;
    private float declination;
    private long azTime;
    private float azSent = Float.NaN;

    private ToneGenerator tone;
    final Voice voice;
    final Notes notes = new Notes();
    final Marks marks = new Marks();
    final Wigle wigle;
    // spoken cues for the route
    public Gpx.Cues cues;
    private boolean[] cPre, cNow;
    // off route
    private long offSince, lastOffWarn;
    public boolean offWarned;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean gpsLostWarned;
    private long gpsFrom;
    private int batWarned = 101;      // the lowest threshold already announced
    public boolean charging;
    /** Old battery mode: announce that the phone is not charging (the power bank stopped). */
    public boolean oldBattery;
    static final long OLDBAT_NAG_MS = 5 * 60000;
    private boolean chargeKnown;
    private long lastBatNag;

    private final Runnable watch = new Runnable() {
        @Override public void run() { periodic(); handler.postDelayed(this, 10000); }
    };

    private Tracker(Context c) {
        ctx = c;
        notes.tracker = this;
        wigle = new Wigle(this, c);
        wigle.enabled = c.getSharedPreferences("cfg", Context.MODE_PRIVATE).getBoolean("wigle", false);
        // the battery is monitored all the time (not only with the display on)
        c.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context cc, Intent i) { onBattery(i); }
        }, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
        pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
        vib = (Vibrator) c.getSystemService(Context.VIBRATOR_SERVICE);
        sm = (SensorManager) c.getSystemService(Context.SENSOR_SERVICE);
        voice = new Voice(c);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AceCyklo");
        wakeLock.setReferenceCounted(false);
        iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        iso.setTimeZone(TimeZone.getTimeZone("UTC"));
    }

    // ------------------------------------------------------------ GPS on/off

    public void setUiActive(boolean a) { uiActive = a; ensureGps(); ensureCompass(); updateMediaButton(); }

    /** AceCyklo is in use: on screen or recording (the headset button belongs to it then). */
    boolean inUse() { return uiActive || state != IDLE; }

    private boolean mbRegistered;
    /** Wave over the proximity sensor = voice note; only with the display on and in the bicycle mode. */
    private Wave wave;

    /** The headset button to AceCyklo while in use, otherwise back to the music player. */
    void updateMediaButton() {
        boolean want = inUse();
        if (wave == null) wave = new Wave(ctx, new Wave.Action() {
            @Override public void onWave() { toggleNoteByButton(); }
        });
        wave.setOn(uiActive && !walk);
        if (want == mbRegistered) return;
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            android.content.ComponentName cn = new android.content.ComponentName(ctx, MediaButton.class);
            if (want) am.registerMediaButtonEventReceiver(cn); else am.unregisterMediaButtonEventReceiver(cn);
            mbRegistered = want;
        } catch (Exception e) { /* ignore */ }
    }

    /** Headset button: start / stop a voice note; confirmed by a tone and vibration (the display may be off). */
    void toggleNoteByButton() {
        loudOn();
        try { toggleNote(); } finally { loudOff(); }
    }

    private void loudOn() { loud++; voice.muted = false; }
    private void loudOff() { loud--; voice.muted = loud == 0 && quiet(); }

    private void toggleNote() {
        if (notes.recording()) {
            Notes.Note n = notes.stop(hasFix() ? fix : null);
            buzz(new long[]{0, 80, 100, 80});
            beep(n != null ? T_SLEEP : T_WARN);
            if (notes.listener != null) notes.listener.onNoteSaved(n, false);
        } else {
            beep(T_NEAR);
            String err = notes.start(hasFix() ? fix : null);
            if (err != null) { alert(err, T_WARN, new long[]{0, 300, 150, 300}); return; }
            buzz(new long[]{0, 80});
        }
        if (listener != null) listener.onTrackerUpdate();
    }

    public void setWalk(boolean on) {
        walk = on;
        updateMediaButton();
        ensureCompass();
        if (rLat != null) findTurns();
    }

    private void ensureCompass() {
        boolean want = uiActive && (wp != null || walk || gotoWp != null);
        if (want && !compassOn) {
            try {
                @SuppressWarnings("deprecation")
                Sensor s = sm.getDefaultSensor(Sensor.TYPE_ORIENTATION);
                if (s != null) compassOn = sm.registerListener(this, s, SensorManager.SENSOR_DELAY_UI);
            } catch (Exception e) { /* no compass */ }
        } else if (!want && compassOn) {
            sm.unregisterListener(this);
            compassOn = false;
            azimuth = Float.NaN;
        }
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        float a = e.values[0] + declination;
        if (Float.isNaN(azimuth)) azimuth = a;
        else {
            float d = ((a - azimuth + 540) % 360) - 180;
            azimuth = (azimuth + d * 0.2f + 360) % 360;
        }
        long now = System.currentTimeMillis();
        if (listener == null) return;
        if (now - azTime > 200 && (wTarget >= 0 || gotoWp != null) && !moving && (Float.isNaN(azSent)
                || Math.abs(((azimuth - azSent + 540) % 360) - 180) >= 4)) {
            // the arrow to the target in the panel: only when the direction changes (was 5x per second even at rest)
            azTime = now;
            azSent = azimuth;
            listener.onTrackerUpdate();
        } else if (walk && now - azTime > 400 && (Float.isNaN(azSent)
                || Math.abs(((azimuth - azSent + 540) % 360) - 180) >= 8)) {
            // walking: the position arrow by the compass; redraw the map only when the direction changes (the Ace is slow)
            azTime = now;
            azSent = azimuth;
            listener.onTrackerUpdate();
        }
    }

    @Override public void onAccuracyChanged(Sensor s, int acc) {}

    /** The direction you look/go (GPS course when riding, otherwise the compass; walking: compass), or -1. */
    public float heading() {
        if (walk && compassOn && !Float.isNaN(azimuth)) return azimuth;   // phone in hand = direction of view
        if (moving && bearing >= 0 && hasFix()) return bearing;
        if (compassOn && !Float.isNaN(azimuth)) return azimuth;
        return -1;
    }

    public boolean gpsEnabled() {
        try { return lm.isProviderEnabled(LocationManager.GPS_PROVIDER); }
        catch (Exception e) { return false; }
    }

    private void ensureGps() {
        boolean want = uiActive || state != IDLE;
        if (want && !gpsOn) {
            try {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0, this, Looper.getMainLooper());
                lm.addGpsStatusListener(this);
                gpsOn = true;
            } catch (Exception e) { /* a device without GPS */ }
        } else if (!want && gpsOn) {
            lm.removeUpdates(this);
            lm.removeGpsStatusListener(this);
            gpsOn = false;
            speed = -1;
            satUsed = satSeen = 0;
        }
    }

    public boolean hasFix() {
        return fix != null && System.currentTimeMillis() - fixTime < 6000;
    }

    // ------------------------------------------------------------ ride control

    public void start() {
        distance = ascent = descent = 0;
        maxSpeed = 0;
        movingMs = totalAcc = 0;
        lastAcc = null;
        altRef = Double.NaN;
        slN = 0; slope = Double.NaN;
        tN = 0;
        lastUpdTime = 0;
        openGpx();
        segStart = System.currentTimeMillis();
        state = RECORDING;
        wakeLock.acquire();
        ensureGps();
        ctx.startService(new Intent(ctx, TrackService.class));
        gpsFrom = System.currentTimeMillis();     // countdown to "GPS lost" from the start
        gpsLostWarned = false;
        prefs().edit().putBoolean("rec", true).commit();
        updateMediaButton();
        resetDrainInterval();
        java.util.Arrays.fill(rideDrainPct, 0);
        java.util.Arrays.fill(rideDrainMs, 0);
        wigle.close();
        wigle.reset();
        wigle.setActive(true);
        lastBatNag = 0;    // at the start say right away if it is not charging
        offSince = 0;
        offWarned = false;
        resetCues();
        if (qSaid != null) java.util.Arrays.fill(qSaid, false);
        setWatchdog(true);
        handler.removeCallbacks(watch);
        handler.postDelayed(watch, 10000);
        loudOn();
        beep(T_OK);
        loudOff();
    }

    // ------------------------------------------------------------ safeguards: crash, battery, GPS

    /** Watchdog: every 3 minutes checks that the recording runs (if the system killed the app, starts it). */
    private void setWatchdog(boolean on) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        PendingIntent pi = PendingIntent.getBroadcast(ctx, 0, new Intent(ctx, Watchdog.class), 0);
        am.cancel(pi);
        if (on) am.setRepeating(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + 180000, 180000, pi);
    }

    /** Every 10 s while recording: GPS loss and saving the statistics (for recovery after a crash). */
    private void periodic() {
        if (state == IDLE) { handler.removeCallbacks(watch); return; }
        long now = System.currentTimeMillis();
        if (state == RECORDING && now - Math.max(fixTime, gpsFrom) > GPS_LOST_MS && !gpsLostWarned) {
            gpsLostWarned = true;
            alert(App.s(gpsEnabled() ? R.string.gps_lost : R.string.gps_off_warn), T_WARN,
                    new long[]{0, 600, 200, 600}, R.raw.gps_lost);
        }
        if (oldBattery && chargeKnown && !charging && now - lastBatNag >= OLDBAT_NAG_MS) nagNotCharging();
        saveStats();
        flushGpx();
    }

    private void nagNotCharging() {
        lastBatNag = System.currentTimeMillis();
        loudOn();
        alert(App.s(R.string.not_charging, battery), T_WARN, new long[]{0, 700, 200, 700, 200, 700}, R.raw.not_charging);
        loudOff();
    }

    private void onBattery(Intent i) {
        int level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int sc = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        if (level < 0 || sc <= 0) return;
        battery = level * 100 / sc;
        boolean was = charging, known = chargeKnown;
        int st = i.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN);
        // plugged in but not charging (the power bank gives voltage without current) = not charging
        charging = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
                && st != BatteryManager.BATTERY_STATUS_DISCHARGING && st != BatteryManager.BATTERY_STATUS_NOT_CHARGING;
        chargeKnown = true;
        learnDrain();
        loudOn();
        try { batteryAlerts(was, known); } finally { loudOff(); }
    }

    private void batteryAlerts(boolean was, boolean known) {
        if (oldBattery && state != IDLE && known && was != charging) {
            if (charging) { beep(T_OK); voice.say(R.raw.charging); wakeMsg = App.s(R.string.charging, battery);
                            if (listener != null) listener.onSleepChange(false, wakeMsg); }
            else nagNotCharging();
        }
        if (charging || battery > 25) { batWarned = 101; return; }
        if (state == IDLE) return;
        if (battery <= 3) {
            File f = stop();
            alert(App.s(R.string.battery_ride_saved, battery) + (f != null ? " (" + f.getName() + ")" : ""),
                    T_WARN, new long[]{0, 800, 200, 800, 200, 800}, R.raw.low_battery);
            return;
        }
        int[] limits = {20, 10, 5};
        for (int lim : limits) {
            if (battery <= lim && batWarned > lim) {
                batWarned = lim;
                alert(App.s(R.string.battery_level, battery), T_WARN, new long[]{0, 500, 200, 500}, R.raw.low_battery);
                break;
            }
        }
    }

    // ------------------------------------------------------------ battery runtime estimate

    /**
     * Learning the drain while recording (the only app in the foreground): the time between drops of the level
     * by 1 %. History in prefs (separately with WiGLE scanning, it eats more), at most the last ~4 h,
     * the current ride counts twice.
     */
    static final long BAT_HIST_MS = 4 * 3600000L;
    private int bLvl = -1;          // level at the last drop (anchor), -1 = none
    private long bTime;             // elapsedRealtime of the last drop, 0 = waiting for the first drop
    private final float[] rideDrainPct = new float[2];
    private final long[] rideDrainMs = new long[2];

    private void resetDrainInterval() {
        bLvl = battery;
        bTime = 0;
    }

    void setWigleEnabled(boolean enabled) {
        if (wigle.enabled == enabled) return;
        resetDrainInterval();
        wigle.enabled = enabled;
        prefs().edit().putBoolean("wigle", enabled).commit();
        wigle.setActive(state == RECORDING);
    }

    private String batKey() { return wigle.enabled ? "batw_" : "bat_"; }

    private void learnDrain() {
        long now = SystemClock.elapsedRealtime();
        if (charging || state != RECORDING) { bLvl = -1; bTime = 0; return; }
        if (bLvl < 0 || battery > bLvl) { bLvl = battery; bTime = 0; return; }   // the phase within 1 % is unknown
        if (battery == bLvl) return;
        if (bTime > 0) {
            long dt = now - bTime;
            float d = bLvl - battery;
            if (dt > 0 && dt < 6 * 3600000L && d <= 5) {
                int mode = wigle.enabled ? 1 : 0;
                rideDrainPct[mode] += d;
                rideDrainMs[mode] += dt;
                SharedPreferences p = prefs();
                float hp = p.getFloat(batKey() + "pct", 0) + d;
                long hm = p.getLong(batKey() + "ms", 0) + dt;
                if (hm > BAT_HIST_MS) { hp *= (float) BAT_HIST_MS / hm; hm = BAT_HIST_MS; }
                p.edit().putFloat(batKey() + "pct", hp).putLong(batKey() + "ms", hm).commit();
            }
        }
        bLvl = battery;
        bTime = now;
    }

    /** Estimated time until the battery runs out (to 3 %, where the ride is saved and stopped) in ms, or -1. */
    public long batteryLeftMs() {
        if (battery < 0 || charging) return -1;
        SharedPreferences p = prefs();
        int mode = wigle.enabled ? 1 : 0;
        double pct = p.getFloat(batKey() + "pct", 0) + rideDrainPct[mode];
        double ms = p.getLong(batKey() + "ms", 0) + rideDrainMs[mode];
        if (pct < 2 || ms <= 0) return -1;
        if (bTime > 0) {
            // no drop for longer than usual: the drain is slower now
            double since = SystemClock.elapsedRealtime() - bTime, per = ms / pct;
            if (since > per) ms += since - per;
        }
        return Math.max(0, Math.round((battery - 3) * ms / pct));
    }

    /** A message with vibration, a beep, a voice (R.raw.* / File) and switching the display on. */
    void alert(String msg, int toneKind, long[] vib, Object... say) {
        voice.sayNow(say);
        alert(msg, toneKind, vib);
    }

    /** A message with vibration, a sound and switching the display on. */
    void alert(String msg, int toneKind, long[] vib) {
        screenSleep = false;
        sleepCand = 0;
        sleepSuppressUntil = System.currentTimeMillis() + 20000;
        wakeMsg = msg;
        buzz(vib);
        beep(toneKind);
        wakeScreen(6000);
        if (listener != null) listener.onSleepChange(false, msg);
    }

    private void wakeScreen(long ms) {
        try {
            PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                    | PowerManager.ACQUIRE_CAUSES_WAKEUP | PowerManager.ON_AFTER_RELEASE, "AceCyklo:message");
            wl.acquire(ms);
        } catch (Exception e) { /* ignore */ }
    }

    void beep(int kind) {
        if (loud == 0 && quiet()) return;
        try {
            if (tone == null) tone = new ToneGenerator(AudioManager.STREAM_ALARM, 100);
            switch (kind) {
                case T_NEAR:   tone.startTone(ToneGenerator.TONE_PROP_BEEP, 200); break;
                case T_ARRIVE: tone.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 1200); break;
                case T_SLEEP:  tone.startTone(ToneGenerator.TONE_PROP_ACK, 300); break;
                case T_WAKE:   tone.startTone(ToneGenerator.TONE_PROP_BEEP2, 500); break;
                case T_WARN:   tone.startTone(ToneGenerator.TONE_CDMA_HIGH_L, 1500); break;
                case T_OK:     tone.startTone(ToneGenerator.TONE_PROP_BEEP2, 400); break;
            }
        } catch (Exception e) { tone = null; }
    }

    /** Statistics into prefs - after a crash/restart the ride is restored with them. */
    void saveStats() {
        if (state == IDLE) return;
        long tot = totalMs();
        prefs().edit()
            .putFloat("st_dist", (float) distance).putFloat("st_asc", (float) ascent)
            .putFloat("st_desc", (float) descent).putFloat("st_max", maxSpeed)
            .putLong("st_mov", movingMs).putLong("st_tot", tot)
            .commit();
    }

    /** Continuing a ride after a crash: a new GPX, but the statistics from the saved ride. */
    public void restoreAfterCrash() {
        SharedPreferences p = prefs();
        start();
        distance = p.getFloat("st_dist", 0);
        ascent = p.getFloat("st_asc", 0);
        descent = p.getFloat("st_desc", 0);
        maxSpeed = p.getFloat("st_max", 0);
        movingMs = p.getLong("st_mov", 0);
        totalAcc = p.getLong("st_tot", 0);
        segStart = System.currentTimeMillis();
    }

    void flushGpx() {
        try {
            if (gpx == null) return;
            gpx.flush();
            // once a minute also to the card (otherwise minutes would be lost on a sudden power loss)
            long now = System.currentTimeMillis();
            if (now - lastSync >= 60000) { lastSync = now; gpxOut.getFD().sync(); }
        } catch (Exception e) { /* ignore */ }
    }

    public void pause() {
        if (state != RECORDING) return;
        totalAcc += System.currentTimeMillis() - segStart;
        state = PAUSED;
        resetDrainInterval();
        screenSleep = false;
        wigle.setActive(false);
        closeSeg();
        saveStats();
    }

    public void resume() {
        if (state != PAUSED) return;
        segStart = System.currentTimeMillis();
        gpsFrom = segStart;
        lastAcc = null;          // moving during a pause does not count
        lastUpdTime = 0;
        altRef = Double.NaN;     // nor the elevation (cable car, car)
        slN = 0; slope = Double.NaN;
        state = RECORDING;
        resetDrainInterval();
        wigle.setActive(true);
    }

    /** Ends the ride, returns the saved GPX file or null (if there was no point). */
    public File stop() {
        if (state == IDLE) return null;
        if (state == RECORDING) totalAcc += System.currentTimeMillis() - segStart;
        state = IDLE;
        screenSleep = false;
        File f = closeGpx();
        wigle.close();
        resetDrainInterval();
        wakeLock.release();
        ctx.stopService(new Intent(ctx, TrackService.class));
        ensureGps();
        prefs().edit().putBoolean("rec", false).commit();
        updateMediaButton();
        setWatchdog(false);
        handler.removeCallbacks(watch);
        return f;
    }

    /** Ends the ride and deletes its GPX and statistics (notes, points.txt and done points stay). */
    public void discard() {
        File f = stop();
        if (f != null) f.delete();
        distance = ascent = descent = 0;
        maxSpeed = 0;
        movingMs = totalAcc = 0;
        tN = 0;
        saveStats();
    }

    /** Does the current ride have at least one written point? */
    public boolean hasPoints() { return gpxPoints > 0; }

    public long totalMs() {
        return totalAcc + (state == RECORDING ? System.currentTimeMillis() - segStart : 0);
    }

    public long movingMs() { return movingMs; }

    // ------------------------------------------------------------ LocationListener

    @Override
    public void onLocationChanged(Location loc) {
        long now = System.currentTimeMillis();
        fixGpsTime(loc, now);
        float s;
        if (loc.hasSpeed()) s = loc.getSpeed();
        else if (fix != null && now > fixTime) s = fix.distanceTo(loc) * 1000f / (now - fixTime);
        else s = 0;
        if (s > 30) s = 30; // GPS jumps above ~108 km/h are ignored
        speed = (speed < 0 || !hasFix()) ? s : speed * 0.4f + s * 0.6f;
        fix = loc;
        fixTime = now;
        if (gpsLostWarned) {
            gpsLostWarned = false;
            if (state != IDLE) { beep(T_OK); voice.say(R.raw.gps_ok); wakeMsg = App.s(R.string.gps_back); if (listener != null) listener.onSleepChange(false, wakeMsg); }
        }
        moving = speed > movingSpeed();
        updateVehicle(loc, now);
        if (loc.hasBearing() && speed > bearingSpeed()) bearing = loc.getBearing();
        if (loc.hasAltitude()) {
            double a = loc.getAltitude();
            alt = Double.isNaN(alt) ? a : alt * 0.8 + a * 0.2;
        }

        if (state == RECORDING) {
            long dt = lastUpdTime > 0 ? Math.min(now - lastUpdTime, 5000) : 0;
            if (moving) movingMs += dt;
            if (loc.getAccuracy() <= 20 && speed > maxSpeed) maxSpeed = speed;
            if (loc.getAccuracy() <= 30) {
                if (lastAcc == null) {
                    lastAcc = loc;
                    addPoint(loc);
                } else if (moving) {
                    float d = lastAcc.distanceTo(loc);
                    if (d >= 3) {
                        distance += d;
                        lastAcc = loc;
                        addPoint(loc);
                        updateSlope();
                    }
                }
                if (moving && !Double.isNaN(alt)) {
                    if (Double.isNaN(altRef)) altRef = alt;
                    else if (alt - altRef >= 4) { ascent += alt - altRef; altRef = alt; }
                    else if (altRef - alt >= 4) { descent += altRef - alt; altRef = alt; }
                }
            }
            lastUpdTime = now;
        }
        updateRoute(loc);
        autoTarget(loc);
        updateWpt(loc);
        updateCues();
        updateQuests(loc);
        updateOffRoute(loc);
        updateSleep(loc);
        if (listener != null) listener.onTrackerUpdate();
    }

    @Override public void onStatusChanged(String p, int s, Bundle b) {}
    @Override public void onProviderEnabled(String p) {}
    @Override public void onProviderDisabled(String p) {}

    @Override
    public void onGpsStatusChanged(int event) {
        if (event != GpsStatus.GPS_EVENT_SATELLITE_STATUS) return;
        try {
            GpsStatus st = lm.getGpsStatus(null);
            int used = 0, seen = 0;
            for (GpsSatellite sat : st.getSatellites()) {
                seen++;
                if (sat.usedInFix()) used++;
            }
            satUsed = used;
            satSeen = seen;
        } catch (Exception e) { /* ignore */ }
    }

    // ------------------------------------------------------------ helpers

    private void updateSlope() {
        if (Double.isNaN(alt)) return;
        slD[slHead] = distance;
        slA[slHead] = alt;
        slHead = (slHead + 1) % slD.length;
        if (slN < slD.length) slN++;
        // find the newest sample at least 60 m back
        for (int i = 2; i <= slN; i++) {
            int j = (slHead - i + slD.length) % slD.length;
            double dd = distance - slD[j];
            if (dd >= 60) {
                slope = (alt - slA[j]) / dd * 100.0;
                return;
            }
        }
    }

    private void addPoint(Location loc) {
        if (tN == tX.length) {
            double[] nx = new double[tN * 2], ny = new double[tN * 2];
            System.arraycopy(tX, 0, nx, 0, tN);
            System.arraycopy(tY, 0, ny, 0, tN);
            tX = nx; tY = ny;
        }
        tX[tN] = Geo.x(loc.getLongitude());
        tY[tN] = Geo.y(loc.getLatitude());
        tN++;
        writePoint(loc);
    }

    private void updateRoute(Location loc) {
        if (rLat == null || rLat.length == 0) { remaining = rPos = rOff = Double.NaN; return; }
        double lat = loc.getLatitude(), lon = loc.getLongitude();
        int n = rLat.length;
        if (n == 1) {
            rIdx = 0; rPos = 0;
            rOff = Geo.fastDist(lat, lon, rLat[0], rLon[0]);
            remaining = rOff;
            return;
        }
        // search on segments (not just vertices) - on long straights the vertices are far apart
        int from = 0, to = n - 2;
        if (rIdx >= 0) { from = Math.max(0, rIdx - 30); to = Math.min(n - 2, rIdx + 300); }
        if (loop && (from == 0 || to == n - 2)) { from = 0; to = n - 2; }   // loop: across the start/finish
        double prevPos = rPos;
        double[] best = project(lat, lon, from, to, rIdx >= 0 ? rPos : Double.NaN);
        if (best[0] > 100 && rIdx >= 0) { // outside the window -> search the whole route
            double[] all = project(lat, lon, 0, n - 2);
            if (all[0] < best[0]) best = all;
        }
        rIdx = (int) best[2];
        rOff = best[0];
        rPos = best[1];
        // the next lap of a loop: cues again
        double L0 = rCum[n - 1];
        // (only a real pass through the start going forward and only after passing the middle of the lap - not GPS jumping at the start)
        if (loop && !Double.isNaN(rPos)) {
            if (rPos > Math.min(300, L0 / 4) && rPos < L0 - Math.min(300, L0 / 4)) lapArmed = true;
            if (lapArmed && rDir >= 0 && !Double.isNaN(prevPos) && prevPos - rPos > L0 / 2) {
                lapArmed = false;
                resetCues();
            }
        }
        remaining = rCum[n - 1] - rPos + rOff;
        updateDir(loc);
    }

    /** Direction of travel along the route from the movement along the route (at least 80 m). */
    private void updateDir(Location loc) {
        if (rOff > 60 || loc.getAccuracy() > 30) return;
        if (Double.isNaN(dirRef)) { dirRef = rPos; return; }
        double d = rPos - dirRef, L = rCum[rCum.length - 1];
        if (loop && Math.abs(d) > L / 2) d -= Math.signum(d) * L;
        if (Math.abs(d) > 1000) {        // a jump (shortcut off the route) - direction from scratch
            dirRef = rPos;
            rDir = 0;
            return;
        }
        if (Math.abs(d) >= dirM()) {        // a short return (looking at a point) does not change the direction
            int nd = d > 0 ? 1 : -1;
            dirRef = rPos;
            if (nd != rDir) {
                int old = rDir;
                rDir = nd;
                wSeenAhead = false;
                if (nd < 0 && state == RECORDING)
                    alert(App.s(R.string.wrong_direction), T_WARN, new long[]{0, 500, 200, 500}, R.raw.wrong_direction);
                else if (nd > 0 && old < 0 && state == RECORDING) {
                    beep(T_OK);
                    if (listener != null) listener.onCue(App.s(R.string.direction_ok));
                }
                // you turned around: a new target ahead of you, nothing is marked as skipped
                if (wp != null && !(wManual && wTarget >= 0 && !wDone[wTarget])) {
                    int c = bestCandidate();
                    if (c != wTarget) setTarget(c);
                }
            }
        }
    }

    /** Distance of a point ahead of you in the direction of travel along the route (negative = behind you), NaN if unknown. */
    public double ahead(int i) {
        if (rDir == 0 || Double.isNaN(rPos) || wPos == null) return Double.NaN;
        double d = (wPos[i] - rPos) * rDir, L = rCum[rCum.length - 1];
        if (loop) {
            if (d > L / 2) d -= L;
            if (d < -L / 2) d += L;
        }
        return d;
    }

    private static void fixGpsTime(Location loc, long now) {
        long gt = loc.getTime();
        if (now - gt < 7L * 24 * 3600 * 1000) return;
        long f = gt + GPS_WEEK_ROLLOVER_MS;
        loc.setTime(Math.abs(now - f) < 2L * 24 * 3600 * 1000 ? f : now);
    }

    /** The nearest point on segments from..to: {distance, position on the route, segment index}. */
    private double[] project(double lat, double lon, int from, int to) {
        return project(lat, lon, from, to, Double.NaN);
    }

    /**
     * Like project, but if several segments are almost equally close (there and back along the same street),
     * the one continuing from the previous position prev wins.
     */
    private double[] project(double lat, double lon, int from, int to, double prev) {
        double[] best = projectMin(lat, lon, from, to, Double.MAX_VALUE, Double.NaN);
        if (Double.isNaN(prev)) return best;
        return projectMin(lat, lon, from, to, best[0] + 20, prev);
    }

    /** With prev = NaN the nearest segment; otherwise of the segments within maxD the one with the position nearest to prev. */
    private double[] projectMin(double lat, double lon, int from, int to, double maxD, double prev) {
        double k = Math.cos(Math.toRadians(lat)) * 111195.0, m = 111195.0;
        double bd = Double.MAX_VALUE, bp = 0, bk = Double.MAX_VALUE;
        int bi = from;
        for (int i = from; i <= to; i++) {
            double bx = (rLon[i + 1] - rLon[i]) * k, by = (rLat[i + 1] - rLat[i]) * m;
            double px = (lon - rLon[i]) * k, py = (lat - rLat[i]) * m;
            double l2 = bx * bx + by * by;
            double u = l2 > 0 ? (px * bx + py * by) / l2 : 0;
            if (u < 0) u = 0; else if (u > 1) u = 1;
            double dx = px - u * bx, dy = py - u * by;
            double d = Math.sqrt(dx * dx + dy * dy);
            double pos = rCum[i] + u * (rCum[i + 1] - rCum[i]);
            double key = Double.MAX_VALUE;
            if (Double.isNaN(prev)) key = d;
            else if (d <= maxD) {
                double dp = pos - prev;
                if (loop) {                       // loop: across the start/finish it is close
                    double L = rCum[rCum.length - 1];
                    if (dp > L / 2) dp -= L; else if (dp < -L / 2) dp += L;
                }
                key = Math.abs(dp);
                // inertia: against the current direction only if there is no other way (a there-and-back detour)
                if (rDir != 0 && dp * rDir < -10) key += 500;
            }
            if (key < bk) { bk = key; bd = d; bi = i; bp = pos; }
        }
        return new double[]{bd, bp, bi};
    }

    /** Sets the spoken cues for the route (or null). */
    public void setCues(Gpx.Cues c) {
        cues = c != null && c.n > 0 ? c : null;
        resetCues();
        if (rLat != null) findTurns();
    }

    private boolean lapArmed;

    private void resetCues() {
        cPre = cues == null ? null : new boolean[cues.n];
        cNow = cues == null ? null : new boolean[cues.n];
    }

    File wptVoice(int i) {
        return cues == null || i < 0 ? null : cues.wptName.get(i);
    }

    /** A cue ~preDist before the place and again nowM() before it; only when moving along the route in its direction. */
    private void updateCues() {
        if (cues == null || Double.isNaN(rPos) || rOff > offWarnM() || rDir < 0) return;
        double NOW_M = nowM();
        for (int k = 0; k < cues.n; k++) {
            double d = cues.pos[k] - rPos;
            if (loop && d < -rCum[rCum.length - 1] / 2) d += rCum[rCum.length - 1];   // past the start of a loop
            if (d < -20) continue;                           // behind you
            if (d > cues.preDist[k] + 30) return;            // the next cue is still far away
            if (!cNow[k] && d <= NOW_M) {
                cNow[k] = cPre[k] = true;
                voice.say(cues.nowA[k]);
                if (listener != null) listener.onCue(cues.now[k]);
            } else if (!cPre[k] && d <= cues.preDist[k] && d > NOW_M + 25) {
                cPre[k] = true;
                voice.say(cues.preA[k]);
                if (listener != null) listener.onCue(cues.pre[k]);
            }
            return;
        }
    }

    /** A warning when you leave the route (and when you return to it). */
    private void updateOffRoute(Location loc) {
        if (rLat == null || state != RECORDING || Double.isNaN(rOff) || loc.getAccuracy() > 25) return;
        long now = System.currentTimeMillis();
        if (rOff > offWarnM()) {
            if (offSince == 0) offSince = now;
            if (now - offSince >= 6000 && (!offWarned || now - lastOffWarn >= 120000)) {
                offWarned = true;
                lastOffWarn = now;
                alert(App.s(R.string.off_route, Math.round(rOff)), T_WARN, new long[]{0, 400, 150, 400, 150, 400},
                        R.raw.off_route);
            }
        } else {
            offSince = 0;
            if (offWarned && rOff < 20) {
                offWarned = false;
                beep(T_OK);
                voice.say(R.raw.back_on_route);
                if (listener != null) listener.onCue(App.s(R.string.back_on_route));
            }
        }
    }

    /** Turns = a bend of the route of at least TURN_DEG between the direction TURN_ARM m before and after the vertex. */
    private void findTurns() {
        if (cues != null) {
            // with cues the "changes" are exactly the cue places (not every bend of the road)
            int m = 0;
            double[] e = new double[cues.n + 1];
            for (int k = 0; k < cues.n; k++) if (cues.pos[k] >= 0) e[m++] = cues.pos[k];
            e[m++] = rCum[rCum.length - 1];
            evCum = new double[m];
            System.arraycopy(e, 0, evCum, 0, m);
            java.util.Arrays.sort(evCum);
            turnCount = m - 1;
            return;
        }
        int n = rLat.length;
        ArrayList<Double> ev = new ArrayList<Double>();
        double last = -1e9;
        for (int i = 1; i < n - 1; i++) {
            int a = i - 1, b = i + 1;
            while (a > 0 && rCum[i] - rCum[a] < TURN_ARM) a--;
            while (b < n - 1 && rCum[b] - rCum[i] < TURN_ARM) b++;
            if (rCum[i] - rCum[a] < 5 || rCum[b] - rCum[i] < 5) continue;
            double d = Math.abs(brg(a, i) - brg(i, b)) % 360;
            if (d > 180) d = 360 - d;
            if (d >= TURN_DEG && rCum[i] - last > 30) { ev.add(rCum[i]); last = rCum[i]; }
        }
        turnCount = ev.size();
        ev.add(rCum[n - 1]);
        evCum = new double[ev.size()];
        for (int i = 0; i < evCum.length; i++) evCum[i] = ev.get(i);
    }

    private double brg(int i, int j) {
        double k = Math.cos(Math.toRadians(rLat[i]));
        return Math.toDegrees(Math.atan2((rLon[j] - rLon[i]) * k, rLat[j] - rLat[i]));
    }

    /** Distance (m along the route) to the nearest next change: a turn, an unvisited point, the end. */
    private String nextKind = "";

    public double nextChange() {
        if (evCum == null || Double.isNaN(rPos)) return Double.NaN;
        double next = Double.MAX_VALUE;
        nextKind = App.s(R.string.next_change);
        double L = rCum[rCum.length - 1];
        for (int k = 0; k < evCum.length; k++) {
            // the end of the route is a change only when going forward; going backward it is the start
            double e = k == evCum.length - 1 ? (rDir < 0 ? 0 : L) : evCum[k];
            double d = rDir == 0 ? Math.abs(e - rPos) : (e - rPos) * rDir;
            if (d > 1 && d < next) { next = d; nextKind = App.s(k == evCum.length - 1 ? R.string.route_end : R.string.next_turn); }
        }
        if (wp != null && wPos != null) {
            for (int i = 0; i < wp.length; i++) {
                if (!inAuto(i)) continue;
                double d = rDir == 0 ? Math.abs(wPos[i] - rPos) : (wPos[i] - rPos) * rDir;
                if (d > 1 && d < next) { next = d; nextKind = App.s(R.string.point_n, number(i)); }
            }
        }
        return next == Double.MAX_VALUE ? Double.NaN : next;
    }

    /** An unvisited point closer than wakeBefore() in a straight line (also points off the route). */
    private int wptNear(Location loc) {
        if (wp == null) return -1;
        for (int i = 0; i < wp.length; i++) {
            if ((inAuto(i) || i == wTarget) && !wDone[i]
                    && Geo.fastDist(loc.getLatitude(), loc.getLongitude(), wp[i].lat, wp[i].lon) <= wakeBefore()) return i;
        }
        return -1;
    }

    private void updateSleep(Location loc) {
        boolean active = autoSleep && state == RECORDING && rLat != null && !Double.isNaN(rPos);
        if (!active) {
            sleepCand = 0;
            if (screenSleep) wake(null);
            return;
        }
        if (loc.getAccuracy() > 30) return;   // change nothing with a poor signal
        double next = nextChange();
        int nearW = wptNear(loc);
        boolean near = nearW >= 0;
        if (screenSleep) {
            if (rOff > offRoute()) wake(App.s(R.string.off_route, Math.round(rOff)));
            else if (near) wake(App.s(R.string.thing_in, App.s(R.string.point_n, number(nearW)), Fields.dist((float)
                    Geo.fastDist(loc.getLatitude(), loc.getLongitude(), wp[nearW].lat, wp[nearW].lon))));
            else if (Double.isNaN(next) || next <= wakeBefore())
                wake(Double.isNaN(next) ? App.s(R.string.route_end) : App.s(R.string.thing_in, nextKind, Fields.dist((float) next)));
            return;
        }
        long now = System.currentTimeMillis();
        boolean cand = moving && rOff < offRoute() * 0.6 && !near && !Double.isNaN(next) && next > sleepMin()
                && now >= sleepSuppressUntil;
        if (!cand) { sleepCand = 0; return; }
        if (sleepCand == 0) { sleepCand = now; return; }
        if (now - sleepCand < 8000) return;      // must hold for at least 8 s
        sleepCand = 0;
        screenSleep = true;
        sleepLen = next;
        buzz(new long[]{0, 80, 120, 80});
        beep(T_SLEEP);
        if (listener != null) listener.onSleepChange(true, null);
    }

    private void wake(String msg) {
        screenSleep = false;
        sleepCand = 0;
        if (msg != null) {
            wakeMsg = msg;
            buzz(new long[]{0, 400, 150, 150});
            beep(T_WAKE);
            wakeScreen(5000);
        }
        if (listener != null) listener.onSleepChange(false, msg);
    }

    /** The user switched the display on - keep it lit for a while. */
    public void userWoke() {
        if (!screenSleep) return;
        screenSleep = false;
        sleepCand = 0;
        sleepSuppressUntil = System.currentTimeMillis() + 60000;
    }

    // ------------------------------------------------------------ points of interest

    private void updateWpt(Location loc) {
        Gpx.Wpt w = gotoWp != null ? gotoWp : wp != null && wTarget >= 0 ? wp[wTarget] : null;
        if (w == null) { wDist = wBrg = Float.NaN; return; }
        float[] res = new float[2];
        Location.distanceBetween(loc.getLatitude(), loc.getLongitude(), w.lat, w.lon, res);
        wDist = res[0];
        wBrg = (res[1] + 360) % 360;
        if (declination == 0) {
            try {
                declination = new GeomagneticField((float) loc.getLatitude(), (float) loc.getLongitude(),
                        (float) loc.getAltitude(), System.currentTimeMillis()).getDeclination();
            } catch (Exception e) { /* ignore */ }
        }
        if (gotoWp != null) { updateGoto(loc); return; }
        if (!wNear && wDist <= nearM() && wDist > arriveRadius(loc)) {
            wNear = true;
            buzz(new long[]{0, 120});
            beep(T_NEAR);
            voice.say(R.raw.approaching_point, wptVoice(wTarget));
        }
        if (!wArrived && wDist <= arriveRadius(loc)) {
            wArrived = wNear = true;
            buzz(new long[]{0, 300, 150, 300, 150, 300});
            beep(T_ARRIVE);
            voice.sayNow(R.raw.at_point, wptVoice(wTarget));
            try {
                PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                        | PowerManager.ACQUIRE_CAUSES_WAKEUP | PowerManager.ON_AFTER_RELEASE, "AceCyklo:point");
                wl.acquire(8000);
            } catch (Exception e) { /* ignore */ }
            if (listener != null && uiActive) listener.onArrive(wTarget);
            else arrivePending = wTarget;
        }
    }

    // ------------------------------------------------------------ a point chosen on the map

    /** A point from a long press on the map: navigated to instead of the route points until arrival or cancel. */
    public Gpx.Wpt gotoWp;
    private boolean gNear;

    public void setGoto(double lat, double lon) {
        Gpx.Wpt w = new Gpx.Wpt();
        w.lat = lat;
        w.lon = lon;
        w.name = App.s(R.string.goto_point);
        gotoWp = w;
        gNear = false;
        wDist = wBrg = Float.NaN;
        if (hasFix()) {
            if (usableGotoFix(fix) && Geo.fastDist(fix.getLatitude(), fix.getLongitude(), lat, lon) <= nearM()) gNear = true;
            updateWpt(fix);
        }
        ensureCompass();
    }

    public void clearGoto() {
        gotoWp = null;
        wDist = wBrg = Float.NaN;
        if (hasFix()) updateWpt(fix);
        ensureCompass();
    }

    private boolean usableGotoFix(Location loc) {
        return loc.hasAccuracy() && loc.getAccuracy() <= (walk ? 25 : 50);
    }

    private void updateGoto(Location loc) {
        if (!usableGotoFix(loc)) return;
        float r = Math.max(arriveM(), loc.getAccuracy());
        if (!gNear && wDist <= nearM() && wDist > r) {
            gNear = true;
            buzz(new long[]{0, 120});
            beep(T_NEAR);
            voice.say(R.raw.approaching_point);
        }
        if (wDist <= r) {
            voice.sayNow(R.raw.at_point);
            clearGoto();
            alert(App.s(R.string.goto_arrived), T_ARRIVE, new long[]{0, 300, 150, 300, 150, 300});
        }
    }

    /**
     * Arrived: within 30 m (up to 50 with poor GPS), for a point a bit off the route already at the nearest place of the route.
     * Walking: within 12 m (up to 25 with poor GPS), a point behind a fence up to +10 m.
     */
    private float arriveRadius(Location loc) {
        float r = Math.max(arriveM(), Math.min(loc.getAccuracy(), walk ? 25 : 50));
        if (wOff != null && wTarget >= 0 && wOff[wTarget] <= optionalM())
            r = Math.max(r, (float) Math.min(wOff[wTarget] + (walk ? 10 : 25), walk ? 40 : 100));
        return r;
    }

    void vibrate(long[] pattern) { buzz(pattern); }

    private void buzz(long[] pattern) {
        if (loud == 0 && quiet()) return;
        try { if (vib != null) vib.vibrate(pattern, -1); } catch (Exception e) { /* ignore */ }
    }

    public boolean isRouteTarget(int i) { return gotoWp == null && i >= 0 && i == wTarget; }

    public boolean arrived() { return wArrived; }

    // ------------------------------------------------------------ small tasks (StreetComplete, fixme)

    /** Task announcement: within questM() ahead of you, within questNearM() anywhere. */
    float questM() { return (float) w(45, 20); }
    float questNearM() { return (float) w(20, 10); }
    /** Small tasks along the route (wpt with type=task): not navigated to, only announced when passing. */
    public Gpx.Wpt[] qp;
    public boolean[] qDone;
    private boolean[] qSaid;
    private File[] qClip;
    private String qKey;
    public boolean questsOn = true;
    private long lastQuest;

    public void setQuests(ArrayList<Gpx.Wpt> list, File gpx) {
        qp = null; qDone = qSaid = null; qClip = null;
        if (list == null || list.isEmpty()) return;
        int n = list.size();
        qp = list.toArray(new Gpx.Wpt[n]);
        qDone = new boolean[n];
        qSaid = new boolean[n];
        qClip = new File[n];
        qKey = "qdone_" + gpx.getName();
        String saved = prefs().getString(qKey, "");
        String base = gpx.getName();
        if (base.toLowerCase().endsWith(".gpx")) base = base.substring(0, base.length() - 4);
        File dir = new File(gpx.getParentFile(), base + "_audio");
        File old = new File(gpx.getParentFile(), base + "_zvuk");      // files of AceCyklo before 1.16
        for (int i = 0; i < n; i++) {
            qDone[i] = saved.contains("\n" + key(qp[i]) + "\n");
            String l = qp[i].link;
            int k = l.indexOf("openstreetmap.org/");
            if (k < 0) continue;
            String id = l.substring(k + 18).replace('/', '_') + ".ogg";
            qClip[i] = new File(dir, "t_" + id);
            if (!qClip[i].exists() && new File(old, "u_" + id).exists()) qClip[i] = new File(old, "u_" + id);
        }
    }

    public int questsLeft() {
        int c = 0;
        if (qp != null) for (boolean d : qDone) if (!d) c++;
        return c;
    }

    public void markQuest(int i, boolean done) {
        if (qp == null) return;
        qDone[i] = done;
        StringBuilder sb = new StringBuilder("\n");
        for (int k = 0; k < qp.length; k++) if (qDone[k]) sb.append(key(qp[k])).append("\n");
        prefs().edit().putString(qKey, sb.toString()).commit();
    }

    /** Task text without the leading "Add: " of tools/quests.py ("Doplň: " with --lang sk). */
    static String stripAdd(String cmt) {
        for (String p : new String[]{"Add: ", "Doplň: "}) if (cmt.startsWith(p)) return cmt.substring(p.length());
        return cmt;
    }

    /** Announces the tasks within questM() ahead of you (or within questNearM() anywhere) at once with one message. */
    private void updateQuests(Location loc) {
        if (!questsOn || qp == null || loc.getAccuracy() > 40) return;
        double lat = loc.getLatitude(), lon = loc.getLongitude();
        float[] r = new float[2];
        StringBuilder msg = null;
        Object clip = null;
        int cnt = 0;
        for (int i = 0; i < qp.length; i++) {
            if (qDone[i] || qSaid[i]) continue;
            Gpx.Wpt q = qp[i];
            if (Math.abs(q.lat - lat) > 0.001 || Math.abs(q.lon - lon) > 0.0015) continue;
            Location.distanceBetween(lat, lon, q.lat, q.lon, r);
            if (r[0] > questM()) continue;
            if (r[0] > questNearM() && moving && bearing >= 0) {
                float a = Math.abs(((r[1] - bearing) % 360 + 540) % 360 - 180);
                if (a > 70) continue;            // behind you / to the side
            }
            qSaid[i] = true;
            cnt++;
            if (msg == null) msg = new StringBuilder();
            else msg.append("\n");
            String c = stripAdd(q.cmt).replace('\n', ' ');
            if (c.length() > 70) c = c.substring(0, 68) + "…";
            msg.append(App.s(R.string.task_msg, q.name, c));
            if (clip == null && qClip[i] != null && qClip[i].exists()) clip = qClip[i];
        }
        if (msg == null) return;
        long now = System.currentTimeMillis();
        boolean quiet = now - lastQuest < (walk ? 8000 : 15000);     // close after each other: text only
        lastQuest = now;
        if (screenSleep) { alert(msg.toString(), T_NEAR, new long[]{0, 120}); voice.say(cnt == 1 && clip != null ? clip : R.raw.task); return; }
        if (!quiet) {
            buzz(new long[]{0, 120});
            beep(T_NEAR);
            voice.say(cnt == 1 && clip != null ? clip : R.raw.task);
        }
        if (listener != null) listener.onCue(msg.toString());
    }

    /** Sets the points from the loaded route; the "done" state is remembered by the file name. */
    public void setWaypoints(ArrayList<Gpx.Wpt> list, String file) {
        wp = null; wDone = wSkip = null; wOrd = null; wPos = wOff = null;
        wTarget = -1; wManual = false; wDist = wBrg = Float.NaN;
        arrivePending = -1;
        if (list != null && !list.isEmpty()) {
            int n = list.size();
            wp = list.toArray(new Gpx.Wpt[n]);
            wDone = new boolean[n];
            wSkip = new boolean[n];
            wPos = new double[n];
            wOff = new double[n];
            wKey = "wdone_" + file;
            String saved = prefs().getString(wKey, "");
            for (int i = 0; i < n; i++) {
                wDone[i] = saved.contains("\n" + key(wp[i]) + "\n");
                if (rLat != null && rLat.length > 1) {
                    double[] pr = project(wp[i].lat, wp[i].lon, 0, rLat.length - 2);
                    wOff[i] = pr[0];
                    wPos[i] = pr[1];
                } else {
                    wOff[i] = free ? 0 : Double.MAX_VALUE;   // free: every point is a target, in GPX order
                    wPos[i] = i;
                }
            }
            Integer[] ord = new Integer[n];
            for (int i = 0; i < n; i++) ord[i] = i;
            java.util.Arrays.sort(ord, new java.util.Comparator<Integer>() {
                @Override public int compare(Integer a, Integer b) { return Double.compare(wPos[a], wPos[b]); }
            });
            wOrd = new int[n];
            for (int i = 0; i < n; i++) wOrd[i] = ord[i];
            pickNow();
        }
        ensureCompass();
    }

    private SharedPreferences prefs() { return ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE); }

    private static String key(Gpx.Wpt w) {
        return w.name + "@" + String.format(Locale.US, "%.5f,%.5f", w.lat, w.lon);
    }

    /** Sequence number of a point (1..n) along the route. */
    public int number(int i) {
        if (wOrd != null) for (int k = 0; k < wOrd.length; k++) if (wOrd[k] == i) return k + 1;
        return 0;
    }

    public int doneCount() {
        int c = 0;
        if (wDone != null) for (boolean d : wDone) if (d) c++;
        return c;
    }

    /** A point far from the route (navigation only manually). */
    public boolean optional(int i) { return wOff != null && wOff[i] > optionalM(); }

    /** The point belongs to the automatic target choice. */
    private boolean inAuto(int i) { return !wDone[i] && !wSkip[i] && !optional(i); }

    /**
     * The best next target: the nearest point ahead of you in the direction of travel along the route;
     * when the direction is unknown, the nearest along the route; when far from the route, the nearest in a straight line.
     */
    private int bestCandidate() {
        if (wp == null) return -1;
        double L = rCum == null ? 0 : rCum[rCum.length - 1];
        boolean onRoute = !Double.isNaN(rPos) && rOff < 300;
        int best = -1;
        double bk = Double.MAX_VALUE;
        for (int i = 0; i < wp.length; i++) {
            if (!inAuto(i)) continue;
            double k;
            if (fix != null && !onRoute) k = Geo.fastDist(fix.getLatitude(), fix.getLongitude(), wp[i].lat, wp[i].lon);
            else if (Double.isNaN(rPos)) k = wPos[i];                        // no position: from the start of the route
            else if (rDir == 0) k = Math.abs(wPos[i] - rPos);
            else {
                double a = ahead(i);
                k = a >= -30 ? a : (loop ? a + L : 1e9 - a);                 // behind you only at the end
            }
            if (k < bk) { bk = k; best = i; }
        }
        return best;
    }

    /** Choose the best target right away (start, after Done/Skip). */
    public void pickNow() {
        wManual = false;
        setTarget(bestCandidate());
    }

    /** Continuously: announce a passed target and switch, when off the route take the nearest. */
    private void autoTarget(Location loc) {
        if (wp == null || gotoWp != null || loc.getAccuracy() > 30) return;
        if (wTarget >= 0 && wManual && !wDone[wTarget]) return;
        if (wTarget < 0 || wDone[wTarget] || wSkip[wTarget]) {
            int c = bestCandidate();
            if (c >= 0) setTarget(c);
            return;
        }
        double a = ahead(wTarget);
        if (!Double.isNaN(a) && a >= -30 || wArrived) wSeenAhead = true;
        if (wSeenAhead && !Double.isNaN(a) && a < -passedM() && rOff < 60 && wDist > nearM()) {
            int old = wTarget;
            wSkip[old] = true;
            int c = bestCandidate();
            setTarget(c);
            alert(App.s(R.string.point_skipped, number(old)) + (c >= 0 ? App.s(R.string.point_next, number(c), wp[c].name) : ""),
                    T_WARN, new long[]{0, 500, 200, 500}, R.raw.point_skipped, wptVoice(old));
            return;
        }
        if (Double.isNaN(rPos) || rOff >= 300) {
            // off the route (a shortcut): switch if another point is much closer
            int c = bestCandidate();
            if (c >= 0 && c != wTarget && Geo.fastDist(loc.getLatitude(), loc.getLongitude(), wp[c].lat, wp[c].lon)
                    < wDist - (free ? (walk ? 40 : 150) : 300)) setTarget(c);
        }
    }

    /** Done at point i: mark it and (if it was the target) choose the next one. */
    public void markDone(int i, boolean done) {
        setDone(i, done);
        if (done) wSkip[i] = false;
        if (done && (i == wTarget || wTarget < 0)) pickNow();
        else if (!done && wTarget < 0) setTarget(i);
    }

    /** Skip: the point drops out of the automatic choice, choose the next one. */
    public void skip(int i) {
        wSkip[i] = true;
        pickNow();
    }

    /** Navigate here (manually) - holds until you mark or skip the point. */
    public void navigateTo(int i) {
        gotoWp = null;
        wSkip[i] = false;
        if (wDone[i]) setDone(i, false);     // otherwise the automatic choice would switch to the next one right away
        setTarget(i);
        wManual = true;
    }

    public void setTarget(int i) {
        if (i != wTarget) { wNear = wArrived = wSeenAhead = false; }
        wTarget = i;
        wDist = wBrg = Float.NaN;
        if (hasFix() && i >= 0) {
            // if you are already close, a short "approaching" makes no sense
            float[] r = new float[1];
            Location.distanceBetween(fix.getLatitude(), fix.getLongitude(), wp[i].lat, wp[i].lon, r);
            if (r[0] <= nearM()) wNear = true;
            updateWpt(fix);
        }
    }

    public void setDone(int i, boolean done) {
        if (wp == null) return;
        wDone[i] = done;
        StringBuilder sb = new StringBuilder("\n");
        for (int k = 0; k < wp.length; k++) if (wDone[k]) sb.append(key(wp[k])).append('\n');
        prefs().edit().putString(wKey, sb.toString()).commit();
    }

    public void resetDone() {
        if (wp == null) return;
        for (int k = 0; k < wp.length; k++) { wDone[k] = false; wSkip[k] = false; }
        prefs().edit().remove(wKey).commit();
        pickNow();
    }

    public void setRoute(Gpx.Route r, String name) {
        if (r == null || r.n == 0) { rX = rY = rLat = rLon = rCum = evCum = null; routeName = null; remaining = rPos = rOff = Double.NaN; setWaypoints(null, null); setQuests(null, null); cues = null; return; }
        cues = null;            // setCues sets the cues for the new route
        int n = r.n;
        rLat = r.lat; rLon = r.lon;
        rX = new double[n]; rY = new double[n]; rCum = new double[n];
        for (int i = 0; i < n; i++) {
            rX[i] = Geo.x(rLon[i]);
            rY[i] = Geo.y(rLat[i]);
            if (i > 0) rCum[i] = rCum[i - 1] + Geo.fastDist(rLat[i - 1], rLon[i - 1], rLat[i], rLon[i]);
        }
        routeName = name;
        offSince = 0; offWarned = false;
        rIdx = -1;
        rPos = rOff = Double.NaN;
        rDir = 0;
        dirRef = Double.NaN;
        loop = n > 1 && Geo.fastDist(rLat[0], rLon[0], rLat[n - 1], rLon[n - 1]) < 300;
        findTurns();
        if (fix != null) updateRoute(fix);
    }

    // ------------------------------------------------------------ GPX writing

    private void openGpx() {
        gpx = null;
        gpxFile = null;
        gpxPoints = 0;
        segOpen = false;
        try {
            File dir = Storage.dir(Storage.TRACKS);
            String name = new SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.US).format(new Date());
            gpxFile = new File(dir, name + ".gpx");
            for (int k = 2; gpxFile.exists(); k++) gpxFile = new File(dir, name + "_" + k + ".gpx");
            gpxOut = new FileOutputStream(gpxFile);
            gpx = new BufferedWriter(new OutputStreamWriter(gpxOut, "UTF-8"), 8192);
            gpx.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                    + "<gpx version=\"1.1\" creator=\"AceCyklo\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n"
                    + "<metadata><time>" + iso.format(new Date()) + "</time></metadata>\n"
                    + "<trk><name>" + name + "</name><type>" + (walk ? "walking" : "cycling") + "</type>\n");
            gpx.flush();
        } catch (Exception e) {
            gpx = null;
        }
    }

    private void writePoint(Location l) {
        if (gpx == null) return;
        try {
            if (!segOpen) { gpx.write("<trkseg>\n"); segOpen = true; }
            StringBuilder sb = new StringBuilder(96);
            sb.append("<trkpt lat=\"").append(String.format(Locale.US, "%.6f", l.getLatitude()))
              .append("\" lon=\"").append(String.format(Locale.US, "%.6f", l.getLongitude())).append("\">");
            if (l.hasAltitude()) sb.append("<ele>").append(String.format(Locale.US, "%.1f", l.getAltitude())).append("</ele>");
            sb.append("<time>").append(iso.format(new Date(l.getTime()))).append("</time></trkpt>\n");
            gpx.write(sb.toString());
            gpxPoints++;
            if (++sinceFlush >= 10) { gpx.flush(); sinceFlush = 0; }
        } catch (Exception e) { /* SD card removed? */ }
    }

    private void closeSeg() {
        if (gpx == null || !segOpen) return;
        try { gpx.write("</trkseg>\n"); gpx.flush(); } catch (Exception e) { }
        segOpen = false;
    }

    private File closeGpx() {
        if (gpx == null) return null;
        closeSeg();
        try {
            gpx.write("</trk>\n</gpx>\n");
            gpx.flush();
            gpxOut.getFD().sync();
        } catch (Exception e) { }
        try { gpx.close(); } catch (Exception e) { }
        gpx = null;
        gpxOut = null;
        if (gpxPoints == 0) { gpxFile.delete(); return null; }
        return gpxFile;
    }
}
