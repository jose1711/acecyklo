package sk.acecyklo;

import android.app.AlarmManager;
import android.app.Application;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** On a crash during a ride writes the error to AceCyklo/crash.txt and restarts the app after 3 s. */
public class App extends Application {
    private static App app;

    /** Localized string (res/values = English, res/values-sk = Slovak). */
    static String s(int id, Object... args) {
        return args.length == 0 ? app.getString(id) : app.getString(id, args);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        app = this;
        // the alarm siren was left at max. volume (the process died) - restore the original
        android.content.SharedPreferences sp = getSharedPreferences("cfg", Context.MODE_PRIVATE);
        // A restored ride inherits ownership of the radio without toggling it off and on.
        if (!sp.getBoolean("rec", false) || !sp.getBoolean("wigle", false) || !Storage.ok()) {
            Wigle.restoreWifi(this);
        }
        int v = sp.getInt("alarmOldVol", -1);
        if (v >= 0) {
            ((android.media.AudioManager) getSystemService(AUDIO_SERVICE))
                .setStreamVolume(android.media.AudioManager.STREAM_ALARM, v, 0);
            sp.edit().remove("alarmOldVol").commit();
        }
        final Thread.UncaughtExceptionHandler def = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override public void uncaughtException(Thread th, Throwable ex) {
                try {
                    Tracker t = Tracker.peek();
                    if (t != null) { t.flushGpx(); t.saveStats(); }
                    log(ex);
                    boolean rec = getSharedPreferences("cfg", Context.MODE_PRIVATE).getBoolean("rec", false);
                    if (rec) {
                        Intent i = new Intent(App.this, MainActivity.class);
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                        i.putExtra("crashed", true);
                        PendingIntent pi = PendingIntent.getActivity(App.this, 1, i, PendingIntent.FLAG_ONE_SHOT);
                        ((AlarmManager) getSystemService(ALARM_SERVICE))
                            .set(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 3000, pi);
                        android.os.Process.killProcess(android.os.Process.myPid());
                        System.exit(10);
                    }
                } catch (Throwable ignore) { /* last resort: the system handler */ }
                if (def != null) def.uncaughtException(th, ex);
            }
        });
    }

    private static void log(Throwable ex) {
        if (!Storage.ok()) return;
        try {
            PrintWriter w = new PrintWriter(new FileOutputStream(new File(Storage.root(), "crash.txt"), true));
            w.println("=== " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()));
            ex.printStackTrace(w);
            w.close();
        } catch (Exception e) { /* ignore */ }
    }
}
