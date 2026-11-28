package sk.acecyklo;

import android.app.Activity;
import android.app.KeyguardManager;
import android.app.WallpaperManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Bundle;
import android.os.Handler;
import android.os.PowerManager;
import android.os.Vibrator;
import android.telephony.PhoneStateListener;
import android.telephony.TelephonyManager;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Random;

/**
 * Anti-theft alarm: after a countdown it looks like an ordinary lock screen with cracked glass and
 * does not react to touch; movement (accelerometer) starts the siren at max. volume after 5 s of beeping.
 * Disarming: tap the corners in the order top left, top right, bottom right, bottom left (within 6 s).
 */
public class SentryActivity extends Activity implements SensorEventListener {

    static final int ARM_S = 15;              // countdown before arming
    static final long PRE_MS = 5000;          // beeping before the siren (time to disarm)
    static final float MOVE = 1.3f;           // m/s2 deviation from rest = movement
    static final long SIREN_MS = 60000;       // siren for at most a minute, then it guards again
    static final float DIM = 0.02f;           // Samsung would treat 0 as a switched-off display (and switch off the accelerometer)
    static final int MAX_SIRENS = 3;          // then only vibrations (so that it does not go on forever)
    static final long VOLKEY_MS = 5000;       // emergency disarm: hold volume down for 5 s
    static final float BASE_STILL = 0.4f;     // the rest position is accepted only if the phone does not move
    static final String TAG = "AceCykloAlarm";

    private static final int S_COUNT = 0, S_ARMED = 1, S_PRE = 2, S_SIREN = 3;
    private int state = S_COUNT;
    private int countdown = ARM_S;
    private long preStart;

    private SensorManager sm;
    private float[] base;                     // gravity vector at rest
    private int baseN, moveHits;
    private long events;

    private PowerManager.WakeLock cpu;
    private Vibrator vib;
    private AudioManager am;
    private int oldVol = -1;
    private Siren siren;
    private long sirenStart;
    private KeyguardManager.KeyguardLock kl;
    private boolean resumed, inCall, keyguardOff;
    private int sirens;
    private long volDown;
    private final int[] keys = new int[3];
    private final long[] keyT = new long[3];
    private float baseMin[] = new float[3], baseMax[] = new float[3];
    private long baseSince;                   // since when the rest position is being collected
    private TelephonyManager tm;
    private final PhoneStateListener phone = new PhoneStateListener() {
        @Override public void onCallStateChanged(int st, String nr) {
            boolean was = inCall;
            inCall = st != TelephonyManager.CALL_STATE_IDLE;
            if (inCall && state == S_COUNT) { disarm(); return; }
            if (inCall && !was) {
                // a call: no alarm and no pushing in front of the call screen
                Log.d(TAG, "call");
                if (state == S_SIREN) stopSiren();
                if (state != S_COUNT) state = S_ARMED;
                moveHits = 0;
                showUntil = 0;
                applyScreen();
            } else if (!inCall && was) {
                base = null; baseN = 0; moveHits = 0;     // a new rest position after the call
                // the display may have stayed off (proximity sensor) - without it the Ace does not measure movement
                wake();
                if (!resumed) h.postDelayed(relaunch, 200);
            }
        }
    };
    private final Runnable relaunch = new Runnable() {
        @Override public void run() {
            if (disarmed || resumed || inCall) return;
            Intent i = new Intent(SentryActivity.this, SentryActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            startActivity(i);
        }
    };
    private final Handler h = new Handler();
    private SentryView view;
    private long cornerStart;
    private int corner;
    private boolean screenOn = true, disarmed;
    private long showUntil;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (state == S_COUNT) {
                if (--countdown <= 0) arm();
                if (countdown < -30) { Log.d(TAG, "alarm screen not visible - cancelled"); disarm(); return; }
                view.invalidate();
            } else if (state == S_SIREN && siren == null && !inCall) {
                stopSiren();              // the siren failed (AudioTrack) - volume already restored, keeps guarding
                state = S_ARMED;
                moveHits = 0;             // the rest position stays (the thief may keep moving)
                applyScreen();
            } else if (state == S_SIREN && System.currentTimeMillis() - sirenStart > SIREN_MS) {
                stopSiren();
                state = S_ARMED;          // guards again with the original rest position - further movement = another siren
                moveHits = 0;
                applyScreen();
            } else if (state == S_PRE) {
                long t = System.currentTimeMillis() - preStart;
                if (!resumed) h.post(relaunch);   // disarming is only possible on this screen - show it first
                if (t >= PRE_MS) startSiren();
                else beep(80);
            }
            if (volDown > 0 && System.currentTimeMillis() - volDown >= VOLKEY_MS) { volDown = 0; disarm(); return; }
            if (state == S_ARMED && showUntil > 0 && System.currentTimeMillis() >= showUntil) { showUntil = 0; applyScreen(); }
            if (state == S_ARMED && System.currentTimeMillis() % 60000 < 1000) Log.d(TAG, "sensor events " + events);
            view.invalidate();
            h.postDelayed(this, 1000);
        }
    };

    private final BroadcastReceiver screen = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            screenOn = Intent.ACTION_SCREEN_ON.equals(i.getAction());
            Log.d(TAG, "display " + (screenOn ? "on" : "off") + ", events " + events);
            // with the display off the Ace switches off the accelerometer - switching the display off is therefore an alarm
            if (!screenOn && state != S_COUNT && !disarmed && !inCall) tamper("display off");
            else if (!screenOn && state == S_COUNT) wake();
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
                | WindowManager.LayoutParams.FLAG_FULLSCREEN
                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        sm = (SensorManager) getSystemService(SENSOR_SERVICE);
        vib = (Vibrator) getSystemService(VIBRATOR_SERVICE);
        am = (AudioManager) getSystemService(AUDIO_SERVICE);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        cpu = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AceCyklo:alarm");
        cpu.acquire();
        try {
            kl = ((KeyguardManager) getSystemService(KEYGUARD_SERVICE)).newKeyguardLock("AceCykloAlarm");
        } catch (Exception e) { kl = null; }
        tm = (TelephonyManager) getSystemService(TELEPHONY_SERVICE);
        try { tm.listen(phone, PhoneStateListener.LISTEN_CALL_STATE); } catch (Exception e) { /* no permission */ }
        view = new SentryView(this);
        setContentView(view);
        sm.registerListener(this, sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER), SensorManager.SENSOR_DELAY_UI);
        IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        registerReceiver(screen, f);
        // Samsung 2.3: after removing the lock screen the display sometimes goes off before KEEP_SCREEN_ON takes effect
        wake();
        h.post(tick);
    }

    /** Leaving the screen (Home) while guarding = tampering: come back and start the alarm. */
    @Override
    protected void onUserLeaveHint() {
        // leaving during the countdown (Home) = cancel; otherwise the alarm would arm in the background
        if (state == S_COUNT && !disarmed) { Log.d(TAG, "cancelled during the countdown"); disarm(); return; }
        if (!disarmed && !inCall) tamper("left the app");
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        volDown = 0;                           // key-up could go to another window
        if (state == S_COUNT) return;          // display off during the countdown: the tick wakes it, arm() waits
        h.removeCallbacks(relaunch);
        if (!disarmed && !isFinishing() && !inCall) h.postDelayed(relaunch, 200);
    }

    /** Display off, Home etc.: light up, show the cracked screen and beep (then the siren). */
    private void tamper(String why) {
        Log.d(TAG, "tampering: " + why);
        wake();
        if (state == S_ARMED) startPre();
        applyScreen();
    }

    private void startPre() {
        state = S_PRE;
        preStart = System.currentTimeMillis();
        beep(150);
    }

    /** Brightness: normal during the countdown, zero when guarding (black, looks off), full when shown/alarming. */
    private void applyScreen() {
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        boolean show = state == S_PRE || state == S_SIREN || System.currentTimeMillis() < showUntil;
        if (state == S_COUNT) lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        else lp.screenBrightness = show ? 1f : DIM;
        getWindow().setAttributes(lp);
        view.invalidate();
    }

    private void arm() {
        if (!resumed) { wake(); return; }       // never guard off-screen - tries again in a second
        state = S_ARMED;
        base = null; baseN = 0; moveHits = 0;
        // the system lock screen would get in front of the alarm after the display goes off/on (and touches would not work)
        if (kl != null && !keyguardOff) try { kl.disableKeyguard(); keyguardOff = true; } catch (Exception e) { }
        // the display must stay on (otherwise the Ace switches off the accelerometer), but black and without backlight
        if (!screenOn) wake();
        applyScreen();
        Log.d(TAG, "armed");
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        events++;
        if (state == S_COUNT) return;
        float[] v = e.values;
        if (inCall) return;
        if (base == null || baseN < 20) {
            // rest position: average of 20 samples, only if the phone did not move meanwhile
            if (base == null) { base = new float[3]; baseN = 0; baseSince = System.currentTimeMillis(); }
            for (int k = 0; k < 3; k++) {
                if (baseN == 0) baseMin[k] = baseMax[k] = v[k];
                baseMin[k] = Math.min(baseMin[k], v[k]);
                baseMax[k] = Math.max(baseMax[k], v[k]);
                base[k] = (base[k] * baseN + v[k]) / (baseN + 1);
            }
            baseN++;
            boolean still = true;
            if (baseN == 20) for (int k = 0; k < 3; k++) if (baseMax[k] - baseMin[k] > BASE_STILL) still = false;
            // it moved - again; but not forever (vibrating surface, call in hand): after 10 s the average applies,
            // otherwise the alarm would silently not guard
            if (!still && System.currentTimeMillis() - baseSince < 10000) baseN = 0;
            else if (!still) Log.d(TAG, "rest position without rest - accepted after 10 s");
            return;
        }
        float dx = v[0] - base[0], dy = v[1] - base[1], dz = v[2] - base[2];
        float d = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (d > MOVE) moveHits++;
        else if (moveHits > 0) moveHits--;
        // a slow drift (wind tilts the bike, sensor temperature) is absorbed into the rest position (~30 s)
        if (d < MOVE / 3) for (int k = 0; k < 3; k++) base[k] += (v[k] - base[k]) * 0.002f;
        if (state == S_ARMED && moveHits >= 3) {
            Log.d(TAG, "movement " + d);
            wake();
            startPre();
            applyScreen();
        }
    }

    @Override public void onAccuracyChanged(Sensor s, int a) {}

    private void wake() {
        try {
            PowerManager.WakeLock wl = ((PowerManager) getSystemService(POWER_SERVICE)).newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP, "AceCyklo:alarm-on");
            wl.acquire(3000);
        } catch (Exception e) { /* ignore */ }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private void beep(int ms) {
        Tracker.get(this).beep(Tracker.T_NEAR);
        try { vib.vibrate(ms); } catch (Exception e) { /* ignore */ }
    }

    private void startSiren() {
        if (state == S_SIREN) return;
        if (sirens >= MAX_SIRENS) {
            // after 3 sirens only vibrations
            Log.d(TAG, "siren limit");
            try { vib.vibrate(new long[]{0, 800, 300, 800, 300, 800}, -1); } catch (Exception e) { }
            state = S_ARMED;
            moveHits = 0;
            applyScreen();
            return;
        }
        sirens++;
        state = S_SIREN;
        sirenStart = System.currentTimeMillis();
        oldVol = am.getStreamVolume(AudioManager.STREAM_ALARM);
        // if the process died during the siren, App restores the volume on the next start
        getSharedPreferences("cfg", MODE_PRIVATE).edit().putInt("alarmOldVol", oldVol).commit();
        am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0);
        siren = new Siren(new Runnable() {
            @Override public void run() {
                // the siren failed: restore the volume right away (the tick then switches back to guarding)
                h.post(new Runnable() { @Override public void run() { siren = null; stopSiren(); } });
            }
        });
        siren.start();
        try { vib.vibrate(new long[]{0, 800, 300}, 0); } catch (Exception e) { /* ignore */ }
        wake();
        applyScreen();
    }

    private void stopSiren() {
        if (siren != null) siren.quit();
        siren = null;
        try { vib.cancel(); } catch (Exception e) { /* ignore */ }
        if (oldVol >= 0) am.setStreamVolume(AudioManager.STREAM_ALARM, oldVol, 0);
        oldVol = -1;
        getSharedPreferences("cfg", MODE_PRIVATE).edit().remove("alarmOldVol").commit();
    }

    private void disarm() {
        Log.d(TAG, "disarmed");
        disarmed = true;
        h.removeCallbacks(relaunch);
        stopSiren();
        finish();
    }

    /** Secret disarm: the corners in the order TL, TR, BR, BL within 6 s. */
    private void touchCorner(float x, float y) {
        int w = view.getWidth(), hh = view.getHeight();
        float r = Math.min(w, hh) * 0.2f;
        int c = -1;
        if (x < r && y < r) c = 0;
        else if (x > w - r && y < r) c = 1;
        else if (x > w - r && y > hh - r) c = 2;
        else if (x < r && y > hh - r) c = 3;
        long now = System.currentTimeMillis();
        if (c == corner && (corner == 0 || now - cornerStart < 6000)) {
            if (corner == 0) cornerStart = now;
            if (++corner == 4) disarm();
        } else {
            corner = 0;
            if (c == 0) { corner = 1; cornerStart = now; }
        }
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        if (e.getAction() == MotionEvent.ACTION_DOWN) {
            if (state == S_COUNT) {
                // during the countdown any touch of the button at the bottom cancels it
                if (e.getY() > view.getHeight() * 0.8f) { disarm(); return true; }
            }
            touchCorner(e.getX(), e.getY());
            if (state == S_ARMED && !disarmed) {
                // touch: briefly show the "cracked" screen (without an alarm)
                showUntil = System.currentTimeMillis() + 10000;
                applyScreen();
            }
        }
        return true;   // the screen "does not react"
    }

    /**
     * Emergency disarm without touch: volume up, down, up (within 4 s) and then hold down for 5 s.
     * Holding "down" alone (a thief wants to silence the siren) does not disarm. Other keys are blocked.
     */
    @Override public boolean onKeyDown(int code, KeyEvent e) {
        if (e.getRepeatCount() > 0) return true;
        long now = System.currentTimeMillis();
        volDown = 0;
        if (code == KeyEvent.KEYCODE_VOLUME_DOWN && keys[0] == KeyEvent.KEYCODE_VOLUME_UP
                && keys[1] == KeyEvent.KEYCODE_VOLUME_DOWN && keys[2] == KeyEvent.KEYCODE_VOLUME_UP
                && now - keyT[0] < 4000) volDown = now;
        keys[0] = keys[1]; keys[1] = keys[2]; keys[2] = code;
        keyT[0] = keyT[1]; keyT[1] = keyT[2]; keyT[2] = now;
        return true;
    }
    @Override public boolean onKeyUp(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_VOLUME_DOWN) volDown = 0;
        return true;
    }
    @Override public void onBackPressed() { }

    @Override
    protected void onDestroy() {
        h.removeCallbacksAndMessages(null);
        try { tm.listen(phone, PhoneStateListener.LISTEN_NONE); } catch (Exception e) { }
        sm.unregisterListener(this);
        try { unregisterReceiver(screen); } catch (Exception e) { }
        stopSiren();
        if (kl != null && keyguardOff) try { kl.reenableKeyguard(); } catch (Exception e) { }
        if (cpu.isHeld()) cpu.release();
        super.onDestroy();
    }

    // ------------------------------------------------------------ siren

    /** A wailing tone 700-1600 Hz (square - as loud as possible), at the alarm volume. */
    private static final class Siren extends Thread {
        private volatile boolean run = true;
        private final Runnable onFail;
        Siren(Runnable onFail) { this.onFail = onFail; }
        void quit() { run = false; }
        @Override public void run() {
            AudioTrack t = null;
            boolean ok = false;
            try {
                int rate = 22050;
                int buf = Math.max(AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT), 4096);
                t = new AudioTrack(AudioManager.STREAM_ALARM, rate, AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, buf, AudioTrack.MODE_STREAM);
                if (t.getState() != AudioTrack.STATE_INITIALIZED) return;
                loop(t, rate);
                ok = true;
            } catch (Throwable e) {
                Log.w(TAG, "siren failed", e);
            } finally {
                if (t != null) {
                    try { t.stop(); } catch (Throwable e) { }
                    t.release();
                }
                if (!ok && run) onFail.run();
            }
        }

        private void loop(AudioTrack t, int rate) {
            short[] s = new short[1024];
            double ph = 0, sweep = 0;
            t.play();
            while (run) {
                for (int i = 0; i < s.length; i++) {
                    sweep += 1.0 / rate;
                    double f = 700 + 900 * (0.5 - 0.5 * Math.cos(2 * Math.PI * sweep / 1.2));
                    ph += f / rate;
                    s[i] = (short) ((ph % 1.0) < 0.5 ? 30000 : -30000);
                }
                if (t.write(s, 0, s.length) < 0) throw new IllegalStateException("write");
            }
        }
    }

    // ------------------------------------------------------------ screen

    /** An ordinary lock screen (wallpaper, clock) with cracked glass and a damaged LCD. */
    private final class SentryView extends View {
        private Bitmap img, glass;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        SentryView(Context c) { super(c); setBackgroundColor(0xFF000000); }

        @Override
        protected void onDraw(Canvas c) {
            int w = getWidth(), hh = getHeight();
            float dp = getResources().getDisplayMetrics().density;
            if (state == S_COUNT) {
                p.setColor(0xFFFFFFFF);
                p.setTextAlign(Paint.Align.CENTER);
                p.setTextSize(22 * dp);
                c.drawText(App.s(R.string.alarm_arms_in), w / 2f, hh * 0.3f, p);
                p.setTextSize(90 * dp);
                c.drawText(String.valueOf(Math.max(0, countdown)), w / 2f, hh * 0.5f, p);
                p.setTextSize(15 * dp);
                p.setColor(0xFFBBBBBB);
                c.drawText(App.s(R.string.alarm_disarm_1), w / 2f, hh * 0.62f, p);
                c.drawText(App.s(R.string.alarm_disarm_2), w / 2f, hh * 0.62f + 20 * dp, p);
                c.drawText(App.s(R.string.alarm_disarm_3), w / 2f, hh * 0.62f + 40 * dp, p);
                p.setColor(0xFF404040);
                c.drawRect(0, hh * 0.85f, w, hh, p);
                p.setColor(0xFFFFFFFF);
                p.setTextSize(20 * dp);
                c.drawText(App.s(R.string.cancel), w / 2f, hh * 0.93f, p);
                return;
            }
            boolean show = state == S_PRE || state == S_SIREN || System.currentTimeMillis() < showUntil;
            if (!show) { c.drawColor(0xFF000000); return; }
            if (img == null || img.getWidth() != w || img.getHeight() != hh) render(w, hh, dp);
            c.drawBitmap(img, 0, 0, null);
            // a clock as on the lock screen (current, so that it looks alive) - under the glass
            p.setTextAlign(Paint.Align.LEFT);
            p.setColor(0xF0FFFFFF);
            p.setShadowLayer(3, 0, 1, 0xA0000000);
            p.setTextSize(64 * dp);
            c.drawText(new SimpleDateFormat("HH:mm", Locale.US).format(new Date()), 14 * dp, hh * 0.78f, p);
            p.setTextSize(17 * dp);
            c.drawText(new SimpleDateFormat(App.s(R.string.lock_date_format), Locale.getDefault()).format(new Date()), 18 * dp, hh * 0.78f + 26 * dp, p);
            p.clearShadowLayer();
            c.drawBitmap(glass, 0, 0, null);       // broken glass and LCD above everything
        }

        // ---------------------------------------------------------------- broken glass

        /** A crack as a polyline (points x,y) and its thickness at the start. */
        private final class Crack {
            final java.util.ArrayList<float[]> pts = new java.util.ArrayList<float[]>();
            float width;
            double angle;
            Crack(float w0) { width = w0; }
            /** The point at distance d from the start (or null if the crack is shorter). */
            float[] at(float d) {
                float acc = 0;
                for (int i = 1; i < pts.size(); i++) {
                    float[] a = pts.get(i - 1), b = pts.get(i);
                    float l = (float) Math.hypot(b[0] - a[0], b[1] - a[1]);
                    if (acc + l >= d) {
                        float u = l > 0 ? (d - acc) / l : 0;
                        return new float[]{a[0] + (b[0] - a[0]) * u, a[1] + (b[1] - a[1]) * u};
                    }
                    acc += l;
                }
                return null;
            }
        }

        /** Wallpaper (with shifted shards) into img, cracks + LCD into the transparent glass. */
        private void render(int w, int hh, float dp) {
            img = Bitmap.createBitmap(w, hh, Bitmap.Config.RGB_565);
            glass = Bitmap.createBitmap(w, hh, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(img), g = new Canvas(glass);
            c.drawColor(0xFF202830);
            try {
                Drawable wp = WallpaperManager.getInstance(getContext()).getDrawable();
                if (wp != null) {
                    int iw = wp.getIntrinsicWidth(), ih = wp.getIntrinsicHeight();
                    float sc = Math.max(w / (float) Math.max(iw, 1), hh / (float) Math.max(ih, 1));
                    int dw = (int) (iw * sc), dh = (int) (ih * sc);
                    wp.setBounds((w - dw) / 2, (hh - dh) / 2, (w + dw) / 2, (hh + dh) / 2);
                    wp.draw(c);
                }
            } catch (Throwable e) { /* no wallpaper */ }
            Bitmap base = img.copy(Bitmap.Config.RGB_565, false);
            Random r = new Random(11);
            float diag = (float) Math.hypot(w, hh);

            // the main impact top right, a smaller one in the bottom left corner (a fall on the corner)
            float cx = w * 0.70f, cy = hh * 0.27f;
            impact(c, g, base, r, cx, cy, 13, diag * 0.95f, new float[]{10, 19, 32, 50, 76, 112, 160}, dp, true);
            impact(c, g, base, r, w * 0.03f, hh * 0.985f, 6, diag * 0.35f, new float[]{7, 15, 28}, dp, false);
            lcd(g, r, cx, cy, w, hh, dp);
            base.recycle();
        }

        /** One impact: radial cracks, web, shards, crushed spot. */
        private void impact(Canvas c, Canvas g, Bitmap base, Random r, float cx, float cy, int n, float maxLen,
                            float[] rings, float dp, boolean crush) {
            // radial cracks: straight segments with an occasional bend, reaching the edge or ending
            Crack[] rad = new Crack[n];
            double a0 = r.nextDouble() * Math.PI * 2;
            for (int k = 0; k < n; k++) {
                Crack cr = new Crack((1.3f + r.nextFloat()) * dp);
                cr.angle = a0 + k * Math.PI * 2 / n + (r.nextDouble() - 0.5) * (Math.PI * 2 / n) * 0.7;
                float len = maxLen * (0.25f + r.nextFloat() * 0.85f);
                walk(cr, r, cx, cy, cr.angle, len, dp, 4 * dp);
                rad[k] = cr;
            }
            java.util.Arrays.sort(rad, new java.util.Comparator<Crack>() {
                @Override public int compare(Crack x, Crack y) { return Double.compare(norm(x.angle), norm(y.angle)); }
            });
            // web: straight links between neighbouring radial cracks, dense near the centre, sparse farther
            java.util.ArrayList<Crack> web = new java.util.ArrayList<Crack>();
            float[][][] ringPts = new float[rings.length][n][];
            boolean[][] chord = new boolean[rings.length][n];
            for (int ri = 0; ri < rings.length; ri++) {
                for (int k = 0; k < n; k++) {
                    float d = rings[ri] * dp * (0.65f + r.nextFloat() * 0.7f);   // irregular web
                    ringPts[ri][k] = rad[k].at(d);
                }
                float prob = 0.93f - ri * 0.12f;
                for (int k = 0; k < n; k++) {
                    float[] a = ringPts[ri][k], b = ringPts[ri][(k + 1) % n];
                    if (a == null || b == null || r.nextFloat() > prob) continue;
                    chord[ri][k] = true;
                    Crack cr = new Crack((0.95f + r.nextFloat() * 0.6f) * dp * Math.max(0.55f, 1 - ri * 0.08f));
                    cr.pts.add(a);
                    if (r.nextInt(4) == 0) {         // unfinished: ends in the glass between the cracks
                        float u = 0.35f + r.nextFloat() * 0.4f;
                        b = new float[]{a[0] + (b[0] - a[0]) * u + (float) r.nextGaussian() * 2 * dp,
                                        a[1] + (b[1] - a[1]) * u + (float) r.nextGaussian() * 2 * dp};
                        chord[ri][k] = false;
                    }
                    // sometimes one bend in the middle of a link
                    if (r.nextInt(3) == 0) {
                        float mx = (a[0] + b[0]) / 2 + (float) r.nextGaussian() * 2 * dp;
                        float my = (a[1] + b[1]) / 2 + (float) r.nextGaussian() * 2 * dp;
                        cr.pts.add(new float[]{mx, my});
                    }
                    cr.pts.add(b);
                    web.add(cr);
                }
            }
            // shards between the web: the image under them slightly shifted and lit differently (refraction)
            Paint bmp = new Paint(Paint.FILTER_BITMAP_FLAG);
            Paint tint = new Paint(Paint.ANTI_ALIAS_FLAG);
            for (int ri = 0; ri + 1 < rings.length; ri++) {
                for (int k = 0; k < n; k++) {
                    float[] a = ringPts[ri][k], b = ringPts[ri][(k + 1) % n];
                    float[] cc = ringPts[ri + 1][(k + 1) % n], d = ringPts[ri + 1][k];
                    if (!chord[ri][k] || !chord[ri + 1][k] || r.nextInt(4) == 0) continue;
                    Path sh = new Path();
                    sh.moveTo(a[0], a[1]); sh.lineTo(b[0], b[1]); sh.lineTo(cc[0], cc[1]); sh.lineTo(d[0], d[1]); sh.close();
                    c.save();
                    c.clipPath(sh);
                    float sc2 = 1.6f - ri * 0.2f;
                    float ox = (float) r.nextGaussian() * sc2 * dp, oy = (float) r.nextGaussian() * sc2 * dp;
                    c.drawBitmap(base, ox, oy, bmp);
                    c.restore();
                    int v = r.nextInt(4);
                    tint.setColor(v == 0 ? 0x26FFFFFF : v == 1 ? 0x12FFFFFF : v == 2 ? 0x1E000000 : 0x00000000);
                    g.drawPath(sh, tint);
                }
            }
            // drawing the cracks: shadows first, then the light edges
            for (Crack cr : web) line(g, r, cr, dp, 1f);
            for (Crack cr : rad) line(g, r, cr, dp, 1f);
            if (!crush) return;
            // the crushed impact spot: milky glass and tiny shards
            Paint m = new Paint(Paint.ANTI_ALIAS_FLAG);
            m.setShader(new android.graphics.RadialGradient(cx, cy, 13 * dp, 0x90FFFFFF, 0x00FFFFFF,
                    android.graphics.Shader.TileMode.CLAMP));
            g.drawCircle(cx, cy, 13 * dp, m);
            Paint f = new Paint(Paint.ANTI_ALIAS_FLAG);
            f.setStyle(Paint.Style.STROKE);
            for (int k = 0; k < 70; k++) {
                double a = r.nextDouble() * Math.PI * 2;
                float d = (float) Math.abs(r.nextGaussian()) * 7 * dp;
                float x = cx + (float) Math.cos(a) * d, y = cy + (float) Math.sin(a) * d;
                double b2 = r.nextDouble() * Math.PI;
                float l = (1.5f + r.nextFloat() * 4) * dp;
                f.setStrokeWidth((0.4f + r.nextFloat() * 0.6f) * dp);
                f.setColor(r.nextInt(3) == 0 ? 0x70000000 : 0xB0FFFFFF);
                g.drawLine(x, y, x + (float) Math.cos(b2) * l, y + (float) Math.sin(b2) * l, f);
            }
            // chipped glass: a few small light triangles
            Paint chip = new Paint(Paint.ANTI_ALIAS_FLAG);
            for (int k = 0; k < 6; k++) {
                double a = r.nextDouble() * Math.PI * 2;
                float d = (2 + r.nextFloat() * 6) * dp, s2 = (2 + r.nextFloat() * 3) * dp;
                float x = cx + (float) Math.cos(a) * d, y = cy + (float) Math.sin(a) * d;
                Path t = new Path();
                t.moveTo(x, y); t.lineTo(x + s2, y + s2 * 0.3f); t.lineTo(x + s2 * 0.4f, y + s2); t.close();
                chip.setColor(r.nextBoolean() ? 0x60FFFFFF : 0x50000000);
                g.drawPath(t, chip);
            }
        }

        private double norm(double a) { a %= Math.PI * 2; return a < 0 ? a + Math.PI * 2 : a; }

        /** A radial crack: straight segments, sometimes a bend, sometimes a branch at a sharp angle. */
        private void walk(Crack cr, Random r, float x, float y, double a, float len, float dp, float start) {
            x += (float) Math.cos(a) * start;
            y += (float) Math.sin(a) * start;
            cr.pts.add(new float[]{x, y});
            float done = 0;
            while (done < len) {
                float step = (15 + r.nextInt(55)) * dp;
                a += r.nextInt(3) == 0 ? r.nextGaussian() * 0.22 : r.nextGaussian() * 0.04;
                x += (float) Math.cos(a) * step;
                y += (float) Math.sin(a) * step;
                cr.pts.add(new float[]{x, y});
                done += step;
                if (done > 40 * dp && r.nextInt(6) == 0 && cr.width > 0.9f * dp) {
                    Crack br = new Crack(cr.width * 0.6f);
                    walk(br, r, x, y, a + (r.nextBoolean() ? 1 : -1) * (0.35 + r.nextDouble() * 0.35),
                            (len - done) * (0.2f + r.nextFloat() * 0.4f), dp, 0);
                    branches.add(br);
                }
            }
        }

        private final java.util.ArrayList<Crack> branches = new java.util.ArrayList<Crack>();

        /**
         * A crack: a dark shadow (shifted), a thin light edge of varying brightness (a glint where
         * it catches the light) and narrowing away from the impact.
         */
        private void line(Canvas g, Random r, Crack cr, float dp, float strength) {
            Paint sh = new Paint(Paint.ANTI_ALIAS_FLAG), hi = new Paint(Paint.ANTI_ALIAS_FLAG), gl = new Paint(Paint.ANTI_ALIAS_FLAG);
            sh.setStyle(Paint.Style.STROKE); hi.setStyle(Paint.Style.STROKE); gl.setStyle(Paint.Style.STROKE);
            sh.setStrokeCap(Paint.Cap.ROUND); hi.setStrokeCap(Paint.Cap.ROUND);
            float wdt = cr.width;
            for (int i = 1; i < cr.pts.size(); i++) {
                float[] a = cr.pts.get(i - 1), b = cr.pts.get(i);
                float k = Math.max(0.35f, 1f - i * 0.07f);
                float sw = wdt * k;
                // soft light around (scattering in the glass)
                gl.setStrokeWidth(sw * 3.2f);
                gl.setColor(0x14FFFFFF);
                g.drawLine(a[0], a[1], b[0], b[1], gl);
                sh.setStrokeWidth(sw * 1.1f);
                sh.setColor(((int) (0x48 * strength * k + 0x14) << 24));
                g.drawLine(a[0] + 0.5f * dp, a[1] + 0.6f * dp, b[0] + 0.5f * dp, b[1] + 0.6f * dp, sh);
                // mostly matte, glossy in places (light reflects off the fracture)
                int al = r.nextInt(4) == 0 ? 0xF0 : 0x48 + r.nextInt(0x60);
                al = (int) (al * strength * (0.55f + 0.45f * k));
                hi.setStrokeWidth(Math.max(0.5f * dp, sw * 0.5f));
                hi.setColor((Math.min(255, al) << 24) | 0xFFFFFF);
                g.drawLine(a[0], a[1], b[0], b[1], hi);
            }
            if (cr.pts.size() > 0 && !branches.isEmpty()) {
                java.util.ArrayList<Crack> bs = new java.util.ArrayList<Crack>(branches);
                branches.clear();
                for (Crack b : bs) line(g, r, b, dp, strength * 0.85f);
            }
        }

        /** A damaged LCD under the impact: a small black blot with streaks and a few bad columns. */
        private void lcd(Canvas g, Random r, float cx, float cy, int w, int hh, float dp) {
            Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
            // the core of the blot right at the impact (liquid crystals leak), slightly shifted
            float bx = cx + 3 * dp, by = cy + 4 * dp;
            for (int k = 0; k < 5; k++) {
                float x = bx + (float) r.nextGaussian() * 3 * dp, y = by + (float) r.nextGaussian() * 3 * dp;
                float rad = (5 + r.nextFloat() * 5) * dp;
                ink.setShader(new android.graphics.RadialGradient(x, y, rad, 0xFF000000, 0x00000000,
                        android.graphics.Shader.TileMode.CLAMP));
                g.drawCircle(x, y, rad, ink);
            }
            // streaks: dark "bleeding" along several directions
            for (int k = 0; k < 5; k++) {
                double a = r.nextDouble() * Math.PI * 2;
                float x = bx, y = by;
                int steps = 4 + r.nextInt(6);
                for (int st = 0; st < steps; st++) {
                    float rad = (4.5f - st * 0.4f) * dp;
                    if (rad < 1) break;
                    ink.setShader(new android.graphics.RadialGradient(x, y, rad, 0xD0000000, 0x00000000,
                            android.graphics.Shader.TileMode.CLAMP));
                    g.drawCircle(x, y, rad, ink);
                    a += r.nextGaussian() * 0.4;
                    x += (float) Math.cos(a) * 2.5f * dp;
                    y += (float) Math.sin(a) * 2.5f * dp;
                }
            }
            ink.setShader(null);
            // bad columns: just a few thin lines through the impact spot, one coloured, wider and fainter
            Paint col = new Paint();
            float x = cx - 6 * dp;
            col.setColor(0xFFFF30FF); col.setAlpha(200);
            g.drawRect(x, 0, x + dp, hh, col);
            col.setColor(0xFF30FFFF); col.setAlpha(140);
            g.drawRect(x + 9 * dp, 0, x + 10 * dp, hh, col);
            col.setColor(0xFF20E020); col.setAlpha(70);
            g.drawRect(x + 14 * dp, cy, x + 18 * dp, hh, col);       // only below the impact
        }
    }
}
