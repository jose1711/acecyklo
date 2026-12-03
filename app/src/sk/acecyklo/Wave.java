package sk.acecyklo;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.util.Log;

/**
 * Wave gesture over the proximity sensor (top edge of the phone): two short covers in a row
 * (each up to WAVE_MS, the second one within GAP_MS after the first) = action. A long cover
 * (pocket, bag, hand on the phone) is ignored and cancels the gesture.
 */
final class Wave implements SensorEventListener {
    static final long WAVE_MS = 700, GAP_MS = 1200;

    interface Action { void onWave(); }

    private final SensorManager sm;
    private final Sensor s;
    private final Action action;
    private boolean on, near;
    private long nearAt, firstWaveAt;
    private float far;
    /** debug: log every sensor change */
    static boolean log = false;

    Wave(Context c, Action a) {
        sm = (SensorManager) c.getSystemService(Context.SENSOR_SERVICE);
        s = sm.getDefaultSensor(Sensor.TYPE_PROXIMITY);
        action = a;
        far = s != null ? s.getMaximumRange() : 1;
    }

    boolean available() { return s != null; }

    void setOn(boolean want) {
        if (s == null || want == on) return;
        on = want;
        if (on) { near = false; firstWaveAt = 0; sm.registerListener(this, s, SensorManager.SENSOR_DELAY_NORMAL); }
        else sm.unregisterListener(this);
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        long now = System.currentTimeMillis();
        boolean n = e.values[0] < far;
        if (log) Log.d("AceCyklo", "prox " + e.values[0] + " max " + far + " near=" + n);
        if (n == near) return;
        near = n;
        if (n) { nearAt = now; return; }
        // released: was it a short wave?
        if (now - nearAt > WAVE_MS) { firstWaveAt = 0; return; }
        if (firstWaveAt > 0 && now - firstWaveAt <= GAP_MS + WAVE_MS) {
            firstWaveAt = 0;
            if (log) Log.d("AceCyklo", "prox WAVE");
            action.onWave();
        } else firstWaveAt = now;
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}
}
